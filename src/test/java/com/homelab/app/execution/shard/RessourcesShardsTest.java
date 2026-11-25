package com.homelab.app.execution.shard;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.BesoinRessource;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.RefRun;
import com.homelab.app.execution.ResultatReservation;
import com.homelab.app.execution.redis.MagasinRedis;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Ressources à N = 2 (bases 15 et 14 du Redis d'essai, VIDÉES avant chaque test) : les jetons vivent sur le coordinateur
 * (shard 0), le run et son attente sur son propre shard.
 */
@EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
class RessourcesShardsTest {

    private static final ShardRouter ROUTEUR = new ShardRouter(2);
    private static final Instant T0 = Instant.parse("2026-11-23T10:00:00Z");
    private static final Instant APRES_TTL = T0.plusSeconds(3601);
    private static final AtomicLong IDS = new AtomicLong(System.currentTimeMillis() % 1_000_000 * 100 + 90_000_000L);

    private static RedisClient client15;
    private static RedisClient client14;
    private static StatefulRedisConnection<String, String> cx15;
    private static StatefulRedisConnection<String, String> cx14;

    private MagasinRedis[] magasins;
    private MagasinShards m;

    private static String url(int base) {
        return System.getProperty("test.redis.url").replaceAll("/\\d+$", "/" + base);
    }

    @BeforeEach
    void init() {
        if (client15 == null) {
            client15 = RedisClient.create(url(15));
            client14 = RedisClient.create(url(14));
            cx15 = client15.connect();
            cx14 = client14.connect();
        }
        cx15.sync().flushdb();
        cx14.sync().flushdb();
        magasins = new MagasinRedis[]{new MagasinRedis(client15, 0, 100), new MagasinRedis(client14, 0, 100)};
        m = new MagasinShards(ROUTEUR, List.of(magasins), 0);
    }

    @AfterAll
    static void fermer() {
        if (client15 != null) {
            cx15.close();
            cx14.close();
            client15.shutdown();
            client14.shutdown();
            client15 = null;
        }
    }

    private static long idSur(int shard) {
        long id;
        do {
            id = IDS.incrementAndGet();
        } while (ROUTEUR.shardDe(id) != shard || ROUTEUR.shardDeChaine(id) != shard);
        return id;
    }

    /** Production sur {@code shard} avec {@code n} runs WAITING : {production, run1...}. */
    private long[] creer(int shard, int n) {
        long p = idSur(shard);
        List<EtatRun> runs = new ArrayList<>();
        long[] ids = new long[n + 1];
        ids[0] = p;
        for (int i = 0; i < n; i++) {
            long r = idSur(shard);
            ids[i + 1] = r;
            runs.add(new EtatRun(r, p, 10 + i, 20 + i, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null));
        }
        m.creerProduction(new EtatProduction(p, p, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1, null), runs);
        return ids;
    }

    private static long ressource() {
        return IDS.incrementAndGet();
    }

    private static BesoinRessource besoin(long id, int quantite, int capacite) {
        return new BesoinRessource(id, "res-" + id, quantite, capacite, 3600);
    }

    private ResultatReservation reserver(long[] ids, int i, BesoinRessource... besoins) {
        return m.reserverRessources(ids[0], ids[i], List.of(besoins), T0);
    }

    private io.lettuce.core.api.sync.RedisCommands<String, String> base(int shard) {
        return shard == 0 ? cx15.sync() : cx14.sync();
    }

    private static String cleRun(long p, long r) {
        return "app0000:{p" + p + "}:run:" + r;
    }

    @Test
    void mutexNeSePrendQuUneFoisDepuisDeuxShards() {
        long[] a = creer(0, 1);
        long[] b = creer(1, 1);
        long r = ressource();

        ResultatReservation ra = reserver(a, 1, besoin(r, 1, 1));
        ResultatReservation rb = reserver(b, 1, besoin(r, 1, 1));

        assertThat(ra.reservee()).isTrue();
        assertThat(rb.etat()).isEqualTo(ResultatReservation.Etat.REFUSEE);
        assertThat(rb.ressourceId()).isEqualTo(r);
        assertThat(m.ressourceUtilisee(r)).isEqualTo(1);
        // les compteurs ne sont que sur le coordinateur
        assertThat(base(1).hget("app0000:ressource:" + r, "u")).isNull();
        // le run refusé n'est pas marqué, le run réservé l'est sur SON shard
        assertThat(base(1).hget(cleRun(b[0], b[1]), "ressources")).isNull();
        assertThat(base(0).hget(cleRun(a[0], a[1]), "ressources")).isNotBlank();
    }

    @Test
    void reservationIdempotenteParTentative() {
        long[] a = creer(1, 1);
        long r = ressource();
        assertThat(reserver(a, 1, besoin(r, 2, 2)).reservee()).isTrue();
        assertThat(reserver(a, 1, besoin(r, 2, 2)).reservee()).as("rejeu : rien n'est repris").isTrue();
        assertThat(m.ressourceUtilisee(r)).isEqualTo(2);

        MagasinRedis coord = magasins[0];
        assertThat(coord.reserverJetons(a[0], a[1], 0, List.of(besoin(r, 2, 2)), T0).reservee()).isTrue();
        assertThat(m.ressourceUtilisee(r)).as("même tentative : idempotent").isEqualTo(2);
        assertThat(coord.reserverJetons(a[0], a[1], 1, List.of(besoin(r, 2, 2)), T0).reservee())
                .as("autre tentative : les jetons du reste sont rendus puis repris").isTrue();
        assertThat(m.ressourceUtilisee(r)).isEqualTo(2);
        assertThat(m.libererRessources(a[0], a[1])).isEqualTo(1);
        assertThat(m.ressourceUtilisee(r)).isZero();
        assertThat(m.libererRessources(a[0], a[1])).as("idempotent").isZero();
    }

    @Test
    void runTueEntreReservationEtMarquageRendSesJetons() {
        long[] a = creer(1, 1);
        long r = ressource();
        // interruption simulée : jetons pris sur le coordinateur, run jamais marqué
        assertThat(magasins[0].reserverJetons(a[0], a[1], 0, List.of(besoin(r, 1, 1)), T0).reservee()).isTrue();
        assertThat(m.ressourceUtilisee(r)).isEqualTo(1);
        assertThat(m.preparerReserve(a[0], a[1], 5L, T0)).as("sans marquage : jamais en file").isFalse();
        assertThat(m.enFile(JobType.SHELL)).doesNotContain(a[1]);

        assertThat(m.balayerRessources(T0.plusSeconds(10))).as("réservation récente : conservée").isZero();
        assertThat(m.balayerRessources(APRES_TTL)).isEqualTo(1);

        assertThat(m.ressourceUtilisee(r)).isZero();
        assertThat(m.run(a[0], a[1]).orElseThrow().statut()).isEqualTo(RunStatus.WAITING);
        assertThat(m.enFile(JobType.SHELL)).doesNotContain(a[1]);
        assertThat(reserver(a, 1, besoin(r, 1, 1)).reservee()).as("le run peut réserver de nouveau").isTrue();
    }

    @Test
    void runPendingPerimeNonPrisEstRepris() {
        long[] a = creer(1, 1);
        long r = ressource();
        assertThat(reserver(a, 1, besoin(r, 1, 1)).reservee()).isTrue();
        assertThat(m.preparerReserve(a[0], a[1], 5L, T0)).isTrue();
        assertThat(m.enFile(JobType.SHELL)).contains(a[1]);

        assertThat(m.balayerRessources(APRES_TTL)).isEqualTo(1);

        assertThat(m.ressourceUtilisee(r)).isZero();
        assertThat(m.enFile(JobType.SHELL)).as("plus en file sans jeton").doesNotContain(a[1]);
        assertThat(m.aReserver(10)).extracting(RefRun::runId).containsExactly(a[1]);
        EtatRun run = m.run(a[0], a[1]).orElseThrow();
        assertThat(run.statut()).isEqualTo(RunStatus.PENDING);
        assertThat(run.motif()).isNotBlank();
        assertThat(base(1).hget(cleRun(a[0], a[1]), "jetonsARendre")).as("marqueur effacé").isNull();
        assertThat(m.versionLiberations()).isPositive();
    }

    @Test
    void uneInterruptionApresLeMarqueurReprendALaLiberation() {
        long[] a = creer(1, 1);
        long r = ressource();
        assertThat(reserver(a, 1, besoin(r, 1, 1)).reservee()).isTrue();
        assertThat(m.preparerReserve(a[0], a[1], 5L, T0)).isTrue();
        // étape 1 faite (marqueur posé, run sorti de la file), puis arrêt avant la libération
        base(1).hset(cleRun(a[0], a[1]), "jetonsARendre", "1");
        base(1).zrem("app0000:pret:SHELL", a[0] + ":" + a[1]);

        assertThat(m.balayerRessources(T0.plusSeconds(1))).as("reprend à l'étape 2 grâce au marqueur").isEqualTo(1);

        assertThat(m.ressourceUtilisee(r)).isZero();
        assertThat(m.aReserver(10)).extracting(RefRun::runId).containsExactly(a[1]);
    }

    /** Interruption après la libération des jetons (étape 2) et avant la remise (étape 3) : le run revient quand même. */
    @Test
    void uneInterruptionApresLaLiberationRemetQuandMemeLeRun() {
        long[] a = creer(1, 1);
        long r = ressource();
        assertThat(reserver(a, 1, besoin(r, 1, 1)).reservee()).isTrue();
        assertThat(m.preparerReserve(a[0], a[1], 5L, T0)).isTrue();
        // étape 1 réelle (script de décision), étape 2 réelle, puis arrêt avant l'étape 3
        decider(a);
        magasins[0].libererJetons(a[1]);
        assertThat(m.ressourceUtilisee(r)).isZero();
        assertThat(base(0).exists("app0000:jetons:" + a[1])).isZero();
        assertThat(m.enFile(JobType.SHELL)).doesNotContain(a[1]);
        assertThat(m.aReserver(10)).isEmpty();

        assertThat(m.balayerRessources(T0.plusSeconds(1))).isEqualTo(1);

        assertThat(m.aReserver(10)).extracting(RefRun::runId).containsExactly(a[1]);
        assertThat(base(1).smembers("app0000:jetonsARendre")).isEmpty();
        assertThat(base(1).hget(cleRun(a[0], a[1]), "jetonsARendre")).isNull();
    }

    /** Même interruption mais avant la libération : l'index du coordinateur existe encore. */
    @Test
    void uneInterruptionAvantLaLiberationRemetEtRendLesJetons() {
        long[] a = creer(1, 1);
        long r = ressource();
        assertThat(reserver(a, 1, besoin(r, 1, 1)).reservee()).isTrue();
        assertThat(m.preparerReserve(a[0], a[1], 5L, T0)).isTrue();
        decider(a);
        assertThat(m.ressourceUtilisee(r)).isEqualTo(1);

        assertThat(m.balayerRessources(T0.plusSeconds(1))).isEqualTo(1);

        assertThat(m.ressourceUtilisee(r)).isZero();
        assertThat(m.aReserver(10)).extracting(RefRun::runId).containsExactly(a[1]);
    }

    /** Étape 1 seule : script de décision exécuté comme le balayage le fait (réservation périmée). */
    private void decider(long[] a) {
        var index = base(0).hgetall("app0000:jetons:" + a[1]);
        long code = (Long) (Object) (base(1).<Object>eval(lua(), io.lettuce.core.ScriptOutputType.INTEGER, new String[]{cleRun(a[0], a[1])},
                "decider", String.valueOf(a[0]), String.valueOf(a[1]), String.valueOf(APRES_TTL.toEpochMilli()),
                index.get("a"), index.get("ttl")));
        assertThat(code).isEqualTo(2);
    }

    private static String lua() {
        try {
            return java.nio.file.Files.readString(java.nio.file.Path.of("src/main/resources/redis/rendre-pris.lua"));
        } catch (java.io.IOException e) {
            throw new IllegalStateException(e);
        }
    }

    @Test
    void runPrisDansLIntervalleNEstJamaisRepris() {
        long[] a = creer(1, 1);
        long r = ressource();
        assertThat(reserver(a, 1, besoin(r, 1, 1)).reservee()).isTrue();
        assertThat(m.preparerReserve(a[0], a[1], 5L, T0)).isTrue();
        assertThat(m.prendre(JobType.SHELL, 1, 1, 0, "pod-a", T0)).hasSize(1);

        assertThat(m.balayerRessources(APRES_TTL)).isZero();

        assertThat(m.ressourceUtilisee(r)).as("le run pris garde son jeton").isEqualTo(1);
        assertThat(m.aReserver(10)).isEmpty();
    }

    @Test
    void balayageLibereUnRunTerminalOuAbsent() {
        long[] a = creer(0, 1);
        long r = ressource();
        assertThat(reserver(a, 1, besoin(r, 1, 1)).reservee()).isTrue();
        m.transition(a[0], a[1], RunStatus.WAITING, RunStatus.SKIPPED, java.util.Map.of());

        assertThat(m.balayerRessources(T0.plusSeconds(1))).isEqualTo(1);
        assertThat(m.ressourceUtilisee(r)).isZero();
    }

    @Test
    void lEnsembleDesRessourcesEnAttenteSuitLesAttentesEtSElague() {
        long[] a = creer(1, 2);
        long r1 = ressource();
        long r2 = ressource();
        assertThat(m.mettreEnAttente(a[0], a[1], r1, 1L, "attend")).isTrue();
        assertThat(m.mettreEnAttente(a[0], a[2], r2, 2L, "attend")).isTrue();
        assertThat(base(1).smembers("app0000:ressourcesEnAttente")).containsExactlyInAnyOrder(String.valueOf(r1), String.valueOf(r2));
        assertThat(m.pourShard(1).ressourcesEnAttente()).containsExactlyInAnyOrder(r1, r2);
        assertThat(m.pourShard(0).ressourcesEnAttente()).as("l'autre shard n'attend rien").isEmpty();

        m.retirerAttente(r1, new RefRun(a[0], a[1]));

        assertThat(m.pourShard(1).ressourcesEnAttente()).containsExactly(r2);
        assertThat(base(1).smembers("app0000:ressourcesEnAttente")).as("élagué quand la file est vide")
                .containsExactly(String.valueOf(r2));
    }

    @Test
    void leBalayageNeTraiteQueLesEntreesEchues() {
        long[] a = creer(1, 1);
        long r = ressource();
        assertThat(reserver(a, 1, besoin(r, 1, 1)).reservee()).isTrue();
        String file = "app0000:jetonsActifs:1";
        String membre = a[0] + ":" + a[1];
        assertThat(base(0).zscore(file, membre)).as("échue dès la réservation").isEqualTo((double) T0.toEpochMilli());
        assertThat(base(0).zcard("app0000:jetonsActifs:0")).as("une file par shard").isZero();

        assertThat(m.balayerRessources(T0.plusSeconds(10))).isZero();
        double prochain = base(0).zscore(file, membre);
        assertThat(prochain).as("examiné : reprogrammé").isGreaterThan(T0.plusSeconds(10).toEpochMilli());

        assertThat(m.balayerRessources(T0.plusSeconds(20))).isZero();
        assertThat(base(0).zscore(file, membre)).as("pas encore échue : non examinée").isEqualTo(prochain);
        assertThat(m.balayerRessources(Instant.ofEpochMilli((long) prochain))).isZero();
        assertThat(base(0).zscore(file, membre)).as("échue : examinée de nouveau").isGreaterThan(prochain);
    }

    @Test
    void leBalayageRespecteSonPlafondEtLeResteVientAuSuivant() {
        magasins[1].plafondBalayage(2);
        long r = ressource();
        for (int i = 0; i < 5; i++) {
            long[] a = creer(1, 1);
            assertThat(reserver(a, 1, besoin(r, 1, 5)).reservee()).isTrue();
            m.transition(a[0], a[1], RunStatus.WAITING, RunStatus.SKIPPED, java.util.Map.of());
        }
        assertThat(m.ressourceUtilisee(r)).isEqualTo(5);

        assertThat(m.balayerRessources(T0.plusSeconds(1))).isEqualTo(2);
        assertThat(m.ressourceUtilisee(r)).isEqualTo(3);
        assertThat(m.balayerRessources(T0.plusSeconds(1))).isEqualTo(2);
        assertThat(m.balayerRessources(T0.plusSeconds(1))).isEqualTo(1);
        assertThat(m.ressourceUtilisee(r)).isZero();
        assertThat(base(0).zcard("app0000:jetonsActifs:1")).isZero();
    }

    @Test
    void liberationReveilleLesDeuxShards() {
        long[] detenteur = creer(0, 1);
        long[] a = creer(0, 1);
        long[] b = creer(1, 1);
        long r = ressource();
        assertThat(reserver(detenteur, 1, besoin(r, 1, 1)).reservee()).isTrue();
        assertThat(m.mettreEnAttente(a[0], a[1], r, 10L, "attend")).isTrue();
        assertThat(m.mettreEnAttente(b[0], b[1], r, 20L, "attend")).isTrue();
        long avant = m.versionLiberations();

        m.libererRessources(detenteur[0], detenteur[1]);

        assertThat(m.versionLiberations()).isGreaterThan(avant);
        assertThat(m.pourShard(0).ressourcesEnAttente()).containsExactly(r);
        assertThat(m.pourShard(1).ressourcesEnAttente()).containsExactly(r);
        assertThat(m.enAttente(r, 10)).extracting(RefRun::runId).containsExactlyInAnyOrder(a[1], b[1]);
        // chaque shard ré-essaie ses attentes : le premier gagne, l'autre reste en attente
        assertThat(reserver(a, 1, besoin(r, 1, 1)).reservee()).isTrue();
        assertThat(reserver(b, 1, besoin(r, 1, 1)).reservee()).isFalse();
        // une libération sans jeton ne réveille personne
        long v = m.versionLiberations();
        m.libererRessources(detenteur[0], detenteur[1]);
        assertThat(m.versionLiberations()).isEqualTo(v);
    }

    @Test
    void ordreDEquiteRespecteDansUnShard() {
        long[] j = creer(1, 3);
        long r = ressource();
        long[] scores = {30, 10, 20};
        for (int i = 0; i < 3; i++) {
            assertThat(m.mettreEnAttente(j[0], j[i + 1], r, scores[i], "attend")).isTrue();
        }
        List<RefRun> ordre = m.enAttente(r, 10);
        assertThat(ordre).extracting(RefRun::runId).containsExactly(j[2], j[3], j[1]);
        for (RefRun ref : ordre) {
            assertThat(m.reserverRessources(ref.productionId(), ref.runId(), List.of(besoin(r, 1, 3)), T0).reservee()).isTrue();
            assertThat(m.preparerReserve(ref.productionId(), ref.runId(), null, T0)).isTrue();
        }
        assertThat(m.enFile(JobType.SHELL)).containsExactly(j[2], j[3], j[1]);
        assertThat(m.enAttente(r, 10)).isEmpty();
    }

    @Test
    void terminerLibereLesJetonsDuCoordinateur() {
        long[] a = creer(1, 1);
        long r = ressource();
        assertThat(reserver(a, 1, besoin(r, 1, 1)).reservee()).isTrue();
        assertThat(m.preparerReserve(a[0], a[1], 5L, T0)).isTrue();
        var prise = m.prendre(JobType.SHELL, 1, 1, 0, "pod-a", T0).get(0);
        m.demarrer(prise.productionId(), prise.runId(), prise.jeton(), T0);
        assertThat(m.ressourceUtilisee(r)).isEqualTo(1);

        m.terminer(a[0], a[1], 1, RunStatus.DONE_OK, 0, null, T0);

        assertThat(m.ressourceUtilisee(r)).isZero();
        assertThat(base(1).hget(cleRun(a[0], a[1]), "ressources")).isNull();
    }
}
