package com.homelab.app.execution;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.redis.MagasinRedis;
import io.lettuce.core.RedisClient;
import io.lettuce.core.api.StatefulRedisConnection;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Contrat sur un vrai Redis, ignoré sans {@code -Dtest.redis.url=redis://hote:6379/15} (la base visée est VIDÉE). */
@EnabledIfSystemProperty(named = "test.redis.url", matches = ".+")
class MagasinRedisTest extends ContratMagasinExecutions {

    private static RedisClient client;
    private static StatefulRedisConnection<String, String> connexionTest;
    private static MagasinRedis dernier;

    @Override
    protected MagasinExecutions magasin() {
        if (client == null) {
            client = RedisClient.create(System.getProperty("test.redis.url"));
            connexionTest = client.connect();
        }
        connexionTest.sync().flushdb(); // chaque test part d'une base vide : les files de prêts sont globales
        if (dernier != null) {
            dernier.fermer();
        }
        dernier = new MagasinRedis(client, 0, 100);
        return dernier;
    }

    /** Champs facultatifs du flux (chaine, env) et événement de production (run absent) lus par le magasin. */
    @Test
    void evenementAvecContexteEtEvenementDeProductionSontLus() {
        MagasinExecutions m = magasin();
        connexionTest.sync().xadd("app0000:evenements", Map.of("production", "7", "run", "9", "statut", "RUNNING",
                "chaine", "42", "env", "PROD"));
        connexionTest.sync().xadd("app0000:evenements", Map.of("production", "7", "statut", "DONE_OK", "chaine", "42"));
        List<Evenement> lus = m.evenements("0", 10);
        assertThat(lus).hasSize(2);
        assertThat(lus.get(0)).extracting(Evenement::runId, Evenement::statut, Evenement::chaineId, Evenement::environnement)
                .containsExactly(9L, RunStatus.RUNNING, 42L, "PROD");
        assertThat(lus.get(1)).extracting(Evenement::runId, Evenement::statut, Evenement::chaineId, Evenement::environnement)
                .containsExactly(0L, RunStatus.DONE_OK, 42L, null);
        assertThat(m.finDuFlux()).isEqualTo(lus.get(1).id());
    }

    /** Une entrée illisible du flux est ignorée sans bloquer les suivantes. */
    @Test
    void entreeIllisibleDuFluxIgnoree() {
        MagasinExecutions m = magasin();
        connexionTest.sync().xadd("app0000:evenements", Map.of("production", "7", "statut", "INCONNU"));
        connexionTest.sync().xadd("app0000:evenements", Map.of("statut", "RUNNING"));
        connexionTest.sync().xadd("app0000:evenements", Map.of("production", "7", "run", "9", "statut", "RUNNING"));
        assertThat(m.evenements("0", 10)).extracting(Evenement::runId).containsExactly(9L);
    }

    @Override
    protected void poserChamps(MagasinExecutions m, long productionId, Map<String, String> production,
                               Map<Long, Map<String, String>> runs) {
        if (!production.isEmpty()) {
            connexionTest.sync().hset("app0000:{p" + productionId + "}:prod", production);
        }
        runs.forEach((id, champs) -> connexionTest.sync().hset("app0000:{p" + productionId + "}:run:" + id, champs));
    }

    /** Après la purge : aucune clé de la production, unique et dernière occurrence avec une expiration, sans fuite d'index. */
    @Test
    void purgeLaisseSeulementLesClesAExpiration() {
        MagasinExecutions m = magasin();
        long chaine = 9_100_000_000L + System.nanoTime() % 1_000_000;
        long p = chaine + 1;
        LocalDate jour = LocalDate.of(2026, 11, 23);
        m.creerProduction(new EtatProduction(p, chaine, jour, 0, ProductionStatus.DONE_OK, 1, null),
                List.of(new EtatRun(p + 1, p, 1, 1, JobType.SHELL, RunStatus.DONE_OK, 1, null, null, null, null, null, false, null)));
        assertThat(m.purger(p, 3600)).isTrue();
        var r = connexionTest.sync();
        assertThat(r.keys("app0000:{p" + p + "}:*")).isEmpty();
        assertThat(r.ttl("app0000:unique:" + chaine + ":" + jour + ":0")).isBetween(1L, 3600L);
        assertThat(r.ttl("app0000:derniere:" + chaine + ":" + jour)).isBetween(1L, 3600L);
        assertThat(r.zscore("app0000:actives", String.valueOf(p))).isNull();
        assertThat(r.smembers("app0000:chaine:" + chaine + ":productions")).isEmpty();
        assertThat(r.smembers("app0000:chaine:" + chaine + ":actives")).isEmpty();
        assertThat(r.zscore("app0000:aEvaluer", String.valueOf(p))).isNull();
    }

    /** Aucune réplique n'acquitte (Redis d'essai seul) : WAIT 1 échoue, le run revient PENDING dans sa file. */
    @Test
    void waitSansReplicaEstNonAcquitte() {
        magasin();
        verifierNonAcquittement(new MagasinRedis(client, 1, 100));
    }

    /** Aucune réplique n'acquitte : un seul WAIT pour le lot, et tout le lot revient en file. */
    @Test
    void waitDUnLotSansReplicaRemetToutLeLot() {
        magasin();
        verifierNonAcquittementDeLot(new MagasinRedis(client, 1, 100));
    }

    /** Le WAIT d'un démarrage ne bloque pas la connexion partagée : une lecture concurrente répond sans l'attendre. */
    @Test
    void waitNeBloquePasLaConnexionPartagee() throws Exception {
        MagasinExecutions m = magasin();
        long p = productionPrete(m, JobType.SHELL, 1, null);
        m.preparer(p, m.runs(p).get(0).id(), 1, T0);
        MagasinRedis attente = new MagasinRedis(client, 1, 1500);
        Prise x = attente.prendre(JobType.SHELL, 1, 1, 0, "pod-a").get(0);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(2);
        try {
            java.util.concurrent.Future<ResultatDemarrage> demarrage = pool.submit(
                    () -> attente.demarrer(x.productionId(), x.runId(), x.jeton(), T0));
            Thread.sleep(300); // le WAIT (1,5 s sans réplica) est en cours sur sa connexion dédiée
            long debut = System.nanoTime();
            attente.production(p);
            long ms = (System.nanoTime() - debut) / 1_000_000;
            assertThat(ms).isLessThan(500);
            assertThat(demarrage.get().issue()).isEqualTo(ResultatDemarrage.Issue.NON_ACQUITTE);
        } finally {
            pool.shutdownNow();
            attente.fermer();
        }
    }

    /** Plus de lots simultanés que de connexions dédiées : tous aboutissent (les connexions sont rendues). */
    @Test
    void demarragesConcurrentsSurPeuDeConnexionsAboutissent() throws Exception {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 16);
        MagasinRedis moteur = new MagasinRedis(client, 0, 100, 2);
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        try {
            List<java.util.concurrent.Future<List<ResultatDemarrage>>> fs = new java.util.ArrayList<>();
            for (int i = 0; i < 8; i++) {
                List<Prise> deux = moteur.prendre(JobType.SHELL, 2, 2, 0, "pod-" + i);
                fs.add(pool.submit(() -> moteur.demarrerLot(deux, T0)));
            }
            int demarres = 0;
            for (java.util.concurrent.Future<List<ResultatDemarrage>> f : fs) {
                demarres += (int) f.get(10, java.util.concurrent.TimeUnit.SECONDS).stream()
                        .filter(r -> r.issue() == ResultatDemarrage.Issue.DEMARRE).count();
            }
            assertThat(demarres).isEqualTo(16);
        } finally {
            pool.shutdownNow();
            moteur.fermer();
        }
    }

    /** Sans exigence de réplicas, le démarrage est acquitté. */
    @Test
    void waitSansExigenceEstAcquitte() {
        MagasinExecutions m = magasin();
        prets(m, JobType.SHELL, 1);
        Prise x = m.prendre(JobType.SHELL, 1, 1, 0, "pod-a").get(0);
        assertThat(m.demarrer(x.productionId(), x.runId(), x.jeton(), T0).issue()).isEqualTo(ResultatDemarrage.Issue.DEMARRE);
    }

    /** Après SCRIPT FLUSH, l'EVALSHA échoue en NOSCRIPT : le magasin recharge le script et réussit. */
    @Test
    void scriptsRechargesApresScriptFlush() {
        MagasinExecutions m = magasin();
        long id = 9_000_000_000L + System.nanoTime() % 1_000_000;
        m.creerProduction(new EtatProduction(id, id, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1,
                Instant.parse("2026-11-23T10:00:00Z")),
                List.of(new EtatRun(id + 1, id, 1, 1, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null)));
        assertThat(m.transition(id, id + 1, RunStatus.WAITING, RunStatus.PENDING, Map.of())).isEqualTo(ResultatTransition.FAITE);
        connexionTest.sync().scriptFlush();
        assertThat(m.transition(id, id + 1, RunStatus.PENDING, RunStatus.RUNNING, Map.of())).isEqualTo(ResultatTransition.FAITE);
        long id2 = id + 10;
        connexionTest.sync().scriptFlush();
        assertThat(m.creerProduction(new EtatProduction(id2, id2, LocalDate.of(2026, 11, 23), 0, ProductionStatus.PENDING, 1,
                Instant.parse("2026-11-23T10:00:00Z")), List.of())).isEqualTo(id2);
    }

    @AfterAll
    static void fermer() {
        if (dernier != null) {
            dernier.fermer();
            dernier = null;
        }
        if (connexionTest != null) {
            connexionTest.close();
            connexionTest = null;
        }
        if (client != null) {
            client.shutdown();
            client = null;
        }
    }

    // ---- Réinscription conditionnelle de la production, échéance de suivi retirée à la fin, lecture légère

    private static final Instant T = Instant.parse("2026-11-25T10:00:00Z");

    /** A et B (racines) -> C -> D, avec la topologie ; tous WAITING sauf ceux passés RUNNING par le test. */
    private long losange(MagasinExecutions m, boolean avecTopologie, long a, long b, long c, long d) {
        long p = a - 1;
        List<EtatRun> runs = List.of(run(p, a, 1), run(p, b, 2), run(p, c, 3), run(p, d, 4));
        Map<Long, Topologie> topo = Map.of(
                a, new Topologie(List.of(), List.of(c)), b, new Topologie(List.of(), List.of(c)),
                c, new Topologie(List.of(a, b), List.of(d)), d, new Topologie(List.of(c), List.of()));
        EtatProduction production = new EtatProduction(p, p, LocalDate.of(2026, 11, 25), 0, ProductionStatus.PENDING, 1, null);
        if (avecTopologie) {
            m.creerProduction(production, runs, topo);
        } else {
            m.creerProduction(production, runs);
        }
        m.evaluee(p);
        return p;
    }

    private static EtatRun run(long p, long id, long etape) {
        return new EtatRun(id, p, etape, 100 + etape, JobType.SHELL, RunStatus.WAITING, 0, null, null, null, null, null, false, null);
    }

    private void passerRunning(long p, long... ids) {
        for (long id : ids) {
            connexionTest.sync().hset("app0000:{p" + p + "}:run:" + id, Map.of("statut", "RUNNING", "tentative", "1", "instance", "i"));
        }
    }

    @Test
    void finDunRunNeReinscritLaProductionQuSiUnSuccesseurDevientPret() {
        MagasinExecutions m = magasin();
        long p = losange(m, true, 1001, 1002, 1003, 1004);
        passerRunning(p, 1001, 1002);
        m.terminer(p, 1001, null, RunStatus.DONE_OK, 0, null, T);
        assertThat(m.aEvaluer(T, 100)).as("C attend encore B : rien à évaluer").doesNotContain(p);
        m.terminer(p, 1002, null, RunStatus.DONE_OK, 0, null, T);
        assertThat(m.aEvaluer(T, 100)).as("C est prêt").contains(p);
    }

    @Test
    void finDuDernierRunReinscritLaProductionPourLaCloture() {
        MagasinExecutions m = magasin();
        long p = losange(m, true, 1011, 1012, 1013, 1014);
        for (long id : new long[]{1011, 1012, 1013}) {
            connexionTest.sync().hset("app0000:{p" + p + "}:run:" + id, "statut", "DONE_OK");
        }
        passerRunning(p, 1014);
        m.terminer(p, 1014, null, RunStatus.DONE_OK, 0, null, T);
        assertThat(m.aEvaluer(T, 100)).contains(p);
    }

    @Test
    void finDuneFeuilleNeReinscritPasLaProductionTantQuUnRunNEstPasTermine() {
        MagasinExecutions m = magasin();
        long p = losange(m, true, 1015, 1016, 1017, 1018);
        connexionTest.sync().hset("app0000:{p" + p + "}:run:1015", "statut", "DONE_OK");
        connexionTest.sync().hset("app0000:{p" + p + "}:run:1016", "statut", "DONE_OK");
        passerRunning(p, 1017, 1018); // D (feuille) se termine pendant que C tourne encore : la clôture n'est pas possible
        m.terminer(p, 1018, null, RunStatus.DONE_OK, 0, null, T);
        assertThat(m.aEvaluer(T, 100)).doesNotContain(p);
    }

    @Test
    void finDuneBrancheDontLeSuccesseurEstSauteReinscritLaProductionSeulementPourLaCloture() {
        MagasinExecutions m = magasin();
        long p = losange(m, true, 1021, 1022, 1023, 1024);
        // C et D ont été sautés par l'opérateur ; B est déjà terminé : la fin de A (seul run restant) clôt la production
        connexionTest.sync().hset("app0000:{p" + p + "}:run:1023", "statut", "SKIPPED");
        connexionTest.sync().hset("app0000:{p" + p + "}:run:1024", "statut", "SKIPPED");
        connexionTest.sync().hset("app0000:{p" + p + "}:run:1022", "statut", "DONE_OK");
        passerRunning(p, 1021);
        m.terminer(p, 1021, null, RunStatus.DONE_OK, 0, null, T);
        assertThat(m.aEvaluer(T, 100)).contains(p);
    }

    @Test
    void sansTopologieChaqueFinReinscritLaProduction() {
        MagasinExecutions m = magasin();
        long p = losange(m, false, 1031, 1032, 1033, 1034);
        passerRunning(p, 1031, 1032);
        m.terminer(p, 1031, null, RunStatus.DONE_OK, 0, null, T);
        assertThat(m.aEvaluer(T, 100)).contains(p);
    }

    @Test
    void unPrerequisSauteOuEnEchecNEmpecheQueLeSuccesseurSoitPret() {
        MagasinExecutions m = magasin();
        long p = losange(m, true, 1041, 1042, 1043, 1044);
        connexionTest.sync().hset("app0000:{p" + p + "}:run:1042", "statut", "SKIPPED");
        passerRunning(p, 1041);
        m.terminer(p, 1041, null, RunStatus.DONE_KO, 1, "échec", T);
        assertThat(m.aEvaluer(T, 100)).contains(p);
    }

    @Test
    void finRetireLEcheanceDeSuiviDeLaTentative() {
        MagasinExecutions m = magasin();
        long p = losange(m, true, 1051, 1052, 1053, 1054);
        passerRunning(p, 1051, 1052);
        m.programmerEcheances(Map.of(Echeance.timeout(p, 1051, 1), T.plusSeconds(900), Echeance.timeout(p, 1052, 1), T.plusSeconds(900)));
        m.terminer(p, 1051, null, RunStatus.DONE_OK, 0, null, T);
        assertThat(m.echeancesProgrammees()).containsExactly(Echeance.timeout(p, 1052, 1));
    }

    @Test
    void runsPourEvaluationRendLesChampsUtilesSeulement() {
        MagasinExecutions m = magasin();
        long p = losange(m, true, 1061, 1062, 1063, 1064);
        passerRunning(p, 1061);
        List<EtatRun> lus = m.runsPourEvaluation(p);
        assertThat(lus).extracting(EtatRun::id).containsExactly(1061L, 1062L, 1063L, 1064L);
        assertThat(lus).extracting(EtatRun::statut).containsExactly(RunStatus.RUNNING, RunStatus.WAITING, RunStatus.WAITING, RunStatus.WAITING);
        assertThat(lus).extracting(EtatRun::etapeId).containsExactly(1L, 2L, 3L, 4L);
        assertThat(lus).extracting(EtatRun::jobId).containsExactly(101L, 102L, 103L, 104L);
        assertThat(lus.get(0).type()).isEqualTo(JobType.SHELL);
        assertThat(lus.get(0).tentative()).isEqualTo(1);
        assertThat(lus.get(0).details()).isNull();
    }

    /** Hash de production perdu (flush partiel) : l'entrée disparaît de toutes les actives, sans toucher les productions saines. */
    @Test
    void retirerFantomesNeRetireQueLesProductionsSansHash() {
        MagasinExecutions m = magasin();
        long fantome = productionPrete(m, JobType.SHELL, 1, null);
        long saine = productionPrete(m, JobType.SHELL, 1, null);
        connexionTest.sync().del("app0000:{p" + fantome + "}:prod");
        assertThat(m.retirerFantomes(List.of(fantome, saine))).containsExactly(fantome);
        assertThat(m.nombreProductionsActives(fantome)).isZero();
        assertThat(m.nombreProductionsActives(saine)).isEqualTo(1);
        assertThat(m.productionsActives("0", 100).ids()).containsExactly(saine);
        assertThat(m.aEvaluer(Instant.parse("2100-01-01T00:00:00Z"), 100)).doesNotContain(fantome);
        assertThat(m.retirerFantomes(List.of(fantome, saine))).isEmpty();
        assertThat(m.retirerFantomes(List.of())).isEmpty();
    }
}
