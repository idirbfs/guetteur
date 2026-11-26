package com.homelab.app.execution.redis;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.Attendant;
import com.homelab.app.execution.DemandeArchivage;
import com.homelab.app.execution.ProductionArchivable;
import com.homelab.app.execution.ActionProduction;
import com.homelab.app.execution.ActionRun;
import com.homelab.app.execution.ProductionArchivee;
import com.homelab.app.execution.ResultatAction;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.BesoinRessource;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.Topologie;
import com.homelab.app.execution.RefRun;
import com.homelab.app.execution.ResultatReservation;
import com.homelab.app.execution.Evenement;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.Prise;
import com.homelab.app.execution.ProductionLue;
import com.homelab.app.execution.ResultatDemarrage;
import com.homelab.app.execution.ResultatTransition;
import com.homelab.app.scheduler.SchedulerProperties;
import io.lettuce.core.ClientOptions;
import io.lettuce.core.Limit;
import io.lettuce.core.SocketOptions;
import io.lettuce.core.TimeoutOptions;
import io.lettuce.core.StreamMessage;
import jakarta.annotation.PreDestroy;
import java.time.Duration;
import io.lettuce.core.Range;
import io.lettuce.core.RedisClient;
import io.lettuce.core.RedisURI;
import io.lettuce.core.api.StatefulRedisConnection;
import io.lettuce.core.api.sync.RedisCommands;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;

/**
 * Magasin d'exécution sur Redis (Lettuce + scripts Lua). Toutes les clés d'une production portent le hash tag
 * {@code {p<id>}} ; seules l'unicité (SET NX) et le flux d'événements sont hors production. Aucun secret ni payload
 * n'est écrit. Le mot de passe (variable {@code SCHEDULER_MOTEUR_REDISMOTDEPASSE}) n'est jamais journalisé.
 */
@Component
@ConditionalOnExpression("'${scheduler.moteur.mode:postgres}'=='redis' and '${scheduler.moteur.magasin:redis}'=='redis'")
@org.springframework.context.annotation.Conditional(com.homelab.app.execution.shard.ConditionNombreDeShards.UnSeul.class)
public class MagasinRedis implements MagasinExecutions, com.homelab.app.execution.MagasinAgents {

    static final String PREFIXE = "app0000:";
    static final String FLUX = PREFIXE + "evenements";
    static final String ACTIVES = PREFIXE + "actives";
    /** Productions à évaluer (score = date prévue en ms, 0 si non anticipée) : inscrites à la création. */
    static final String A_EVALUER = PREFIXE + "aEvaluer";
    /** Runs K8S_JOB pris ou en cours (plafond global {@code scheduler.k8s.max-concurrent}). */
    static final String K8S_EN_COURS = PREFIXE + "k8s:enCours";
    /** Correspondance run -> production des runs RUNNING. */
    static final String RUN_PROD = PREFIXE + "runProd";
    /** Échéances datées (score = instant ms) : pour l'instant les retries, {@code retry:<production>:<run>}. */
    static final String ECHEANCES = PREFIXE + "echeances";
    /** Échéances de suivi des runs (score = instant ms, membre {@code timeout:<production>:<run>:<tentative>}) : zset distinct des retries. */
    static final String ECHEANCES_RUNS = PREFIXE + "echeances:runs";
    /** Vie d'une réplique : {@code app0000:instance:<nom>}, chaîne avec TTL (battement). */
    static final String INSTANCE = PREFIXE + "instance:";
    /** Répliques qui ont battu : évite un SCAN du keyspace entier pour retrouver les index {@code enCours:*} (1 M de clés : ~0,5 s de Redis par balayage). */
    static final String INSTANCES = PREFIXE + "instances";
    /** Runs RUNNING d'une instance : {@code app0000:enCours:<instance>}, ensemble de {@code <production>:<run>}. */
    static final String EN_COURS = PREFIXE + "enCours:";
    static final String VERROU = PREFIXE + "verrou:";
    /** Prises en attente de démarrage (score = instant de prise ms, membre {@code <production>:<run>}). */
    static final String PRISES = PREFIXE + "prises";
    /** Productions clôturées à archiver (consommé par l'archiveur, lot 9). */
    static final String ARCHIVE = PREFIXE + "archive";
    /** Retries échus de runs à ressources, à réserver avant d'entrer en file (lot 8). */
    static final String A_RESERVER = PREFIXE + "aReserver";
    /** Ressources dont des jetons ont été rendus : leurs attentes sont à réévaluer (lot 8). */
    static final String RESSOURCES_LIBEREES = PREFIXE + "ressourcesLiberees";
    /** Ressources dont des jetons sont détenus (à balayer). */
    static final String RESSOURCES_ACTIVES = PREFIXE + "ressourcesActives";
    /** Séquence des jetons de prise. */
    static final String SEQ_JETON = PREFIXE + "seq:jeton";

    /** Connexions dédiées au démarrage par défaut (constructeurs de test). */
    static final int DEFAUT_CONNEXIONS = 4;
    /** Délai de connexion TCP (ms) ; le délai de commande se déduit de {@code wait-ms} (voir {@link #MARGE_COMMANDE_MS}). */
    static final int DELAI_CONNEXION_MS = 5000;
    /** Marge (ms) ajoutée à {@code wait-ms} pour borner une commande : un WAIT complet doit pouvoir aboutir. */
    static final int MARGE_COMMANDE_MS = 2000;

    private final RedisClient client;
    /** Répliques qui doivent acquitter le démarrage (WAIT) et délai (ms) de ce WAIT. */
    private final int waitReplicas;
    private final int waitMs;
    /** Vrai si le magasin a créé le client (il le ferme alors à l'arrêt) ; faux pour un client prêté. */
    private final boolean possede;
    private final ScriptsLua scripts = new ScriptsLua();
    private final ArchiveRedis archive = new ArchiveRedis(this::redis, scripts);
    /** Connexions dédiées au démarrage (script + WAIT sur la même connexion) : au plus {@code wait-connexions} à la fois. */
    private final java.util.concurrent.Semaphore permisDediees;
    private final java.util.concurrent.ConcurrentLinkedQueue<StatefulRedisConnection<String, String>> dediees =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private volatile boolean fermee;
    private volatile StatefulRedisConnection<String, String> connexion;

    @Autowired
    public MagasinRedis(SchedulerProperties proprietes) {
        this(creerClient(proprietes.getMoteur()), true, proprietes.getMoteur().getWaitReplicas(),
                proprietes.getMoteur().getWaitMs(), proprietes.getMoteur().getWaitConnexions(),
                proprietes.getMoteur().getBalayageRessourcesPlafond(), proprietes.getMoteur().getReexamenJetonsMs());
    }

    /** Magasin d'un shard : {@code hote:port} et base propres à l'instance (le reste vient de la configuration du moteur). */
    public MagasinRedis(SchedulerProperties proprietes, String hote, int port, int base) {
        this(creerClient(proprietes.getMoteur(), uriHote(proprietes.getMoteur(), hote, port, base)), true,
                proprietes.getMoteur().getWaitReplicas(), proprietes.getMoteur().getWaitMs(),
                proprietes.getMoteur().getWaitConnexions(), proprietes.getMoteur().getBalayageRessourcesPlafond(),
                proprietes.getMoteur().getReexamenJetonsMs());
    }

    private static RedisClient creerClient(SchedulerProperties.Moteur m) {
        return creerClient(m, uri(m));
    }

    private static RedisClient creerClient(SchedulerProperties.Moteur m, RedisURI uri) {
        RedisClient c = RedisClient.create(uri);
        c.setOptions(ClientOptions.builder().autoReconnect(true)
                .socketOptions(SocketOptions.builder().connectTimeout(Duration.ofMillis(DELAI_CONNEXION_MS)).build())
                .timeoutOptions(TimeoutOptions.enabled(Duration.ofMillis((long) m.getWaitMs() + MARGE_COMMANDE_MS))).build());
        return c;
    }

    /** Client déjà configuré (tests), sans exigence de réplicas. */
    public MagasinRedis(RedisClient client) {
        this(client, false, 0, 0, DEFAUT_CONNEXIONS);
    }

    /** Client déjà configuré (tests), avec les réglages de WAIT. */
    public MagasinRedis(RedisClient client, int waitReplicas, int waitMs) {
        this(client, false, waitReplicas, waitMs, DEFAUT_CONNEXIONS);
    }

    /** Client déjà configuré (tests), avec les réglages de WAIT et le nombre de connexions dédiées au démarrage. */
    public MagasinRedis(RedisClient client, int waitReplicas, int waitMs, int connexionsDediees) {
        this(client, false, waitReplicas, waitMs, connexionsDediees);
    }

    private MagasinRedis(RedisClient client, boolean possede, int waitReplicas, int waitMs, int connexionsDediees) {
        this(client, possede, waitReplicas, waitMs, connexionsDediees, PLAFOND_BALAYAGE_DEFAUT, REEXAMEN_JETONS_DEFAUT_MS);
    }

    private MagasinRedis(RedisClient client, boolean possede, int waitReplicas, int waitMs, int connexionsDediees,
                         int plafondBalayage, long reexamenMs) {
        this.plafondBalayage = plafondBalayage;
        this.reexamenMs = reexamenMs;
        this.permisDediees = new java.util.concurrent.Semaphore(Math.max(1, connexionsDediees));
        this.client = client;
        this.possede = possede;
        this.waitReplicas = waitReplicas;
        this.waitMs = waitMs;
    }

    /** Ferme la connexion et, si le magasin possède le client, l'éteint. */
    @PreDestroy
    public void fermer() {
        fermee = true;
        StatefulRedisConnection<String, String> d;
        while ((d = dediees.poll()) != null) {
            d.close();
        }
        StatefulRedisConnection<String, String> c = connexion;
        connexion = null;
        if (c != null) {
            c.close();
        }
        if (possede) {
            client.shutdown();
        }
    }

    private static RedisURI uri(SchedulerProperties.Moteur m) {
        RedisURI.Builder b;
        if (!m.getRedisSentinelles().isBlank()) {
            if (m.getRedisMaitre().isBlank()) {
                throw new IllegalStateException("scheduler.moteur.redis-sentinelles exige scheduler.moteur.redis-maitre");
            }
            b = RedisURI.builder();
            for (String s : m.getRedisSentinelles().split(",")) {
                String[] hp = s.trim().split(":");
                b.withSentinel(hp[0], hp.length > 1 ? Integer.parseInt(hp[1]) : 26379);
            }
            b.withSentinelMasterId(m.getRedisMaitre());
        } else if (!m.getRedisHote().isBlank()) {
            b = RedisURI.builder().withHost(m.getRedisHote()).withPort(m.getRedisPort());
        } else if (m.shards() == 1 && !m.getRedisHotes().isBlank()) {
            // un seul shard décrit par redis-hotes (hote:port[/base]) : l'entrée est honorée comme redis-hote
            String unique = java.util.Arrays.stream(m.getRedisHotes().split(",")).filter(h -> !h.isBlank()).findFirst().orElseThrow();
            EntreeRedis e = EntreeRedis.lire(unique, m.getRedisBase());
            return uriHote(m, e.hote(), e.port(), e.base());
        } else {
            throw new IllegalStateException("scheduler.moteur.mode=redis exige scheduler.moteur.redis-hote, redis-hotes ou redis-sentinelles");
        }
        b.withDatabase(m.getRedisBase()).withTimeout(Duration.ofMillis((long) m.getWaitMs() + MARGE_COMMANDE_MS));
        if (!m.getRedisMotDePasse().isEmpty()) {
            b.withPassword(m.getRedisMotDePasse().toCharArray());
        }
        return b.build();
    }

    private static RedisURI uriHote(SchedulerProperties.Moteur m, String hote, int port, int base) {
        RedisURI.Builder b = RedisURI.builder().withHost(hote).withPort(port).withDatabase(base)
                .withTimeout(Duration.ofMillis((long) m.getWaitMs() + MARGE_COMMANDE_MS));
        if (!m.getRedisMotDePasse().isEmpty()) {
            b.withPassword(m.getRedisMotDePasse().toCharArray());
        }
        return b.build();
    }

    /** Le Redis porte une garde de sharding différente de la configuration (refus de démarrer, jamais une panne de connexion). */
    public static class ShardsIncoherents extends IllegalStateException {
        public ShardsIncoherents(String message) {
            super(message);
        }
    }

    /** Clé de la garde de sharding de ce Redis (position, nombre de shards, coordinateur, version du hachage). */
    static final String CLE_SHARDS = PREFIXE + "shards";

    /** Version de la fonction de répartition des chaînes ({@code ShardRouter}, splitmix64) : à changer avec elle. */
    public static final String VERSION_HACHAGE = "splitmix64-v1";

    /** Garde pour un seul shard (position 0, coordinateur 0). */
    public void verifierShards(int attendu) {
        verifierShards(0, attendu, 0);
    }

    /**
     * Garde de sharding : écrit {@code shard=<position>/<N>;coord=<coordinateur>;hash=<version>} si la clé est absente
     * (SETNX), sinon refuse si une de ces valeurs diffère de la configuration. Réordonner {@code redis-hotes}, changer N, le
     * coordinateur ou la fonction de répartition déplace les chaînes ou les compteurs d'un shard à l'autre : il faut vider
     * Redis avant. Une ancienne valeur (seulement N) égale à N est acceptée et complétée.
     */
    public void verifierShards(int position, int attendu, int coordinateur) {
        RedisCommands<String, String> r = redis();
        String voulu = "shard=" + position + "/" + attendu + ";coord=" + coordinateur + ";hash=" + VERSION_HACHAGE;
        r.setnx(CLE_SHARDS, voulu);
        String stocke = r.get(CLE_SHARDS);
        if (voulu.equals(stocke)) {
            return;
        }
        if (stocke != null && stocke.equals(Integer.toString(attendu))) { // ancienne garde (N seul) : N concorde
            r.set(CLE_SHARDS, voulu);
            return;
        }
        throw new ShardsIncoherents("Ce Redis a été utilisé avec la garde de sharding « " + stocke + " » et la configuration en demande « "
                + voulu + " » (différence : " + difference(stocke, voulu) + ") : modifier le nombre de shards, l'ordre de redis-hotes, "
                + "le coordinateur ou la répartition déplace les chaînes, il faut vider Redis (ou revenir à la configuration précédente).");
    }

    private static String difference(String stocke, String voulu) {
        if (stocke == null) {
            return "garde absente";
        }
        String[] a = stocke.split(";");
        String[] b = voulu.split(";");
        if (a.length != b.length) {
            return "nombre de shards (" + stocke + ")";
        }
        StringBuilder res = new StringBuilder();
        for (int i = 0; i < a.length; i++) {
            if (!a[i].equals(b[i])) {
                res.append(res.length() == 0 ? "" : ", ").append(a[i]).append(" au lieu de ").append(b[i]);
            }
        }
        return res.toString();
    }

    /** Joint l'instance (PING) ; échoue si elle est injoignable. */
    public void ping() {
        redis().ping();
    }

    private RedisCommands<String, String> redis() {
        StatefulRedisConnection<String, String> c = connexion;
        if (c == null || !c.isOpen()) {
            synchronized (this) {
                c = connexion;
                if (c == null || !c.isOpen()) {
                    c = client.connect();
                    connexion = c;
                }
            }
        }
        return c.sync();
    }

    static String clePro(long p) {
        return PREFIXE + "{p" + p + "}:prod";
    }

    static String cleRuns(long p) {
        return PREFIXE + "{p" + p + "}:runs";
    }

    static String cleRun(long p, long r) {
        return PREFIXE + "{p" + p + "}:run:" + r;
    }

    static String cleDerniere(long chaine, LocalDate date) {
        return PREFIXE + "derniere:" + chaine + ":" + date;
    }

    static String cleActives(long chaine) {
        return PREFIXE + "chaine:" + chaine + ":actives";
    }

    private static String joindre(List<Long> ids) {
        return ids.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
    }

    private static String texte(Object o) {
        return o == null ? "" : o.toString();
    }

    @Override
    public long creerProduction(EtatProduction p, List<EtatRun> runs) {
        return creerProduction(p, runs, Map.of());
    }

    @Override
    public long creerProduction(EtatProduction p, List<EtatRun> runs, Map<Long, Topologie> topologie) {
        MagasinExecutions.verifierDetails(runs);
        RedisCommands<String, String> r = redis();
        String unique = PREFIXE + "unique:" + p.chaineId() + ":" + p.date() + ":" + p.occurrence();
        {
            List<String> cles = new ArrayList<>(List.of(unique, clePro(p.id()), cleRuns(p.id()), ACTIVES,
                    cleDerniere(p.chaineId(), p.date()), cleActives(p.chaineId()), A_EVALUER));
            List<String> args = new ArrayList<>();
            args.add(p.prevueLe() == null ? "0" : String.valueOf(p.prevueLe().toEpochMilli()));
            args.add(String.valueOf(p.id()));
            args.add(String.valueOf(p.occurrence()));
            Map<String, String> champs = new LinkedHashMap<>();
            champs.put("chaine", String.valueOf(p.chaineId()));
            champs.put("date", p.date().toString());
            champs.put("occurrence", String.valueOf(p.occurrence()));
            champs.put("statut", p.statut().name());
            champs.put("prevueLe", texte(p.prevueLe()));
            champs.put("versionChaine", String.valueOf(p.versionChaine()));
            if (p.parentRunId() != null) {
                champs.put("parentRun", String.valueOf(p.parentRunId()));
                champs.put("parentProd", texte(p.parentProductionId()));
                champs.put("parentEtape", texte(p.parentEtapeId()));
            }
            args.add(String.valueOf(champs.size()));
            champs.forEach((k, v) -> {
                args.add(k);
                args.add(v);
            });
            for (EtatRun e : runs) {
                cles.add(cleRun(p.id(), e.id()));
                Map<String, String> c = new LinkedHashMap<>();
                c.put("etape", String.valueOf(e.etapeId()));
                c.put("job", String.valueOf(e.jobId()));
                c.put("type", e.type().name());
                c.put("statut", e.statut().name());
                c.put("tentative", String.valueOf(e.tentative()));
                c.put("debut", texte(e.debut()));
                c.put("fin", texte(e.fin()));
                c.put("instance", texte(e.instance()));
                c.put("code", texte(e.code()));
                c.put("motif", texte(e.motif()));
                c.put("saute", e.sauteParOperateur() ? "1" : "0");
                c.put("details", texte(e.details()));
                Topologie t = topologie.get(e.id());
                if (t != null) { // lus par terminer.lua : voir la réinscription conditionnelle de la production
                    c.put("pre", joindre(t.precedents()));
                    c.put("suc", joindre(t.suivants()));
                }
                args.add(String.valueOf(e.id()));
                args.add(String.valueOf(c.size()));
                c.forEach((k, v) -> {
                    args.add(k);
                    args.add(v);
                });
            }
            // l'unicité (SET NX) est posée par le script lui-même, atomiquement avec la création ;
            // le script renvoie l'id créé, ou celui de la production qui détient déjà la clé
            archive.indexer(p.chaineId(), p.id()); // avant le script : jamais de production non indexée (suppression d'application)
            long idCree = scripts.executer(r, "creer-production", cles.toArray(String[]::new), args.toArray(String[]::new));
            if (idCree != p.id()) {
                archive.desindexer(p.chaineId(), p.id());
            }
            return idCree;
        }
    }

    @Override
    public OptionalInt derniereOccurrence(long chaineId, LocalDate date) {
        String v = redis().get(cleDerniere(chaineId, date));
        return v == null ? OptionalInt.empty() : OptionalInt.of(Integer.parseInt(v));
    }

    @Override
    public OptionalLong idProduction(long chaineId, LocalDate date, int occurrence) {
        String v = redis().get(PREFIXE + "unique:" + chaineId + ":" + date + ":" + occurrence);
        return v == null ? OptionalLong.empty() : OptionalLong.of(Long.parseLong(v));
    }

    @Override
    public boolean chaineActive(long chaineId) {
        return redis().scard(cleActives(chaineId)) > 0;
    }

    @Override
    public long nombreProductionsActives(long chaineId) {
        return redis().scard(cleActives(chaineId));
    }

    @Override
    public Optional<EtatProduction> production(long productionId) {
        return etatProduction(productionId, redis().hgetall(clePro(productionId)));
    }

    private static Optional<EtatProduction> etatProduction(long productionId, Map<String, String> h) {
        if (h.isEmpty()) {
            return Optional.empty();
        }
        return Optional.of(new EtatProduction(productionId, Long.parseLong(h.get("chaine")), LocalDate.parse(h.get("date")),
                Integer.parseInt(h.get("occurrence")), ProductionStatus.valueOf(h.get("statut")),
                Integer.parseInt(h.get("versionChaine")), instant(h.get("prevueLe")), entier(h.get("parentRun")),
                entier(h.get("parentProd")), entier(h.get("parentEtape"))));
    }

    /** Un HGETALL par clé en un seul script (lots de 500) : le moteur lisait chaque run démarré par un aller-retour. */
    private List<Map<String, String>> lireHashes(List<String> cles) {
        List<Map<String, String>> res = new ArrayList<>(cles.size());
        for (int i = 0; i < cles.size(); i += 500) {
            List<String> part = cles.subList(i, Math.min(cles.size(), i + 500));
            for (Object o : scripts.executerBrut(redis(), "lire-hashes", part.toArray(String[]::new), new String[0])) {
                res.add(paires((List<?>) o));
            }
        }
        return res;
    }

    @Override
    public List<Optional<EtatRun>> runsDe(List<RefRun> refs) {
        List<Map<String, String>> lus = lireHashes(refs.stream().map(r -> cleRun(r.productionId(), r.runId())).toList());
        List<Optional<EtatRun>> res = new ArrayList<>(refs.size());
        for (int i = 0; i < refs.size(); i++) {
            Map<String, String> h = lus.get(i);
            res.add(h.isEmpty() ? Optional.empty() : Optional.of(lire(refs.get(i).productionId(), refs.get(i).runId(), h)));
        }
        return res;
    }

    @Override
    public List<Optional<EtatProduction>> productionsDe(List<Long> ids) {
        List<Map<String, String>> lus = lireHashes(ids.stream().map(MagasinRedis::clePro).toList());
        List<Optional<EtatProduction>> res = new ArrayList<>(ids.size());
        for (int i = 0; i < ids.size(); i++) {
            res.add(etatProduction(ids.get(i), lus.get(i)));
        }
        return res;
    }

    @Override
    public Optional<EtatRun> run(long productionId, long runId) {
        Map<String, String> h = redis().hgetall(cleRun(productionId, runId));
        return h.isEmpty() ? Optional.empty() : Optional.of(lire(productionId, runId, h));
    }

    @Override
    public List<EtatRun> runs(long productionId) {
        // un seul EVALSHA (lire-productions, une production, sans filtre) : l'ancienne lecture envoyait un SMEMBERS puis un HGETALL
        // par run (~50 commandes et deux allers-retours par évaluation, 57 % des commandes de Redis)
        List<Object> res = scripts.executerBrut(redis(), "lire-productions", new String[0], new String[]{"0", String.valueOf(productionId)});
        if (res.isEmpty()) {
            return List.of();
        }
        List<EtatRun> runs = new ArrayList<>();
        for (Object rb : (List<?>) ((List<?>) res.get(0)).get(2)) {
            List<?> run = (List<?>) rb;
            Map<String, String> h = paires((List<?>) run.get(1));
            if (!h.isEmpty()) {
                runs.add(lire(productionId, Long.parseLong(String.valueOf(run.get(0))), h));
            }
        }
        runs.sort(java.util.Comparator.comparingLong(EtatRun::id));
        return runs;
    }

    @Override
    public List<EtatRun> runsPourEvaluation(long productionId) {
        List<Object> res = scripts.executerBrut(redis(), "lire-runs-evaluation", new String[0], new String[]{String.valueOf(productionId)});
        List<EtatRun> runs = new ArrayList<>(res.size());
        for (Object o : res) {
            List<?> l = (List<?>) o; // {id, etape, job, type, statut, tentative, saute}
            if (l.get(1) == null || l.get(4) == null) {
                continue; // run disparu entre la liste et la lecture
            }
            runs.add(new EtatRun(Long.parseLong(String.valueOf(l.get(0))), productionId, Long.parseLong(String.valueOf(l.get(1))),
                    Long.parseLong(String.valueOf(l.get(2))), JobType.valueOf(String.valueOf(l.get(3))),
                    RunStatus.valueOf(String.valueOf(l.get(4))), Integer.parseInt(String.valueOf(l.get(5))),
                    null, null, null, null, null, "1".equals(String.valueOf(l.get(6))), null));
        }
        runs.sort(java.util.Comparator.comparingLong(EtatRun::id));
        return runs;
    }

    private StatefulRedisConnection<String, String> connexionOuverte() {
        redis(); // (re)connecte au besoin
        return connexion;
    }

    private static EtatRun lire(long productionId, long runId, Map<String, String> h) {
        return new EtatRun(runId, productionId, Long.parseLong(h.get("etape")), Long.parseLong(h.get("job")),
                JobType.valueOf(h.get("type")), RunStatus.valueOf(h.get("statut")), Integer.parseInt(h.get("tentative")),
                instant(h.get("debut")), instant(h.get("fin")), vide(h.get("instance")),
                vide(h.get("code")) == null ? null : Integer.valueOf(h.get("code")), vide(h.get("motif")),
                "1".equals(h.get("saute")), vide(h.get("details")));
    }

    private static Long entier(String s) {
        return s == null || s.isEmpty() ? null : Long.valueOf(s);
    }

    private static Instant instant(String s) {
        return s == null || s.isEmpty() ? null : Instant.parse(s);
    }

    private static String vide(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    @Override
    public ResultatTransition transition(long productionId, long runId, RunStatus attendu, RunStatus cible,
                                         Map<String, String> champs) {
        MagasinExecutions.verifierChamps(champs);
        List<String> args = new ArrayList<>(List.of(attendu.name(), cible.name(), String.valueOf(productionId),
                String.valueOf(runId)));
        champs.forEach((k, v) -> {
            args.add(k);
            args.add(v);
        });
        long res = scripts.executer(redis(), "transition-run",
                new String[]{cleRun(productionId, runId), FLUX}, args.toArray(String[]::new));
        return res < 0 ? ResultatTransition.ABSENTE : res == 0 ? ResultatTransition.PERDUE : ResultatTransition.FAITE;
    }

    @Override
    public boolean preparer(long productionId, long runId, long score, Instant maintenant) {
        return scripts.executer(redis(), "preparer", new String[]{cleRun(productionId, runId), FLUX},
                new String[]{String.valueOf(score), String.valueOf(maintenant.toEpochMilli()), String.valueOf(productionId),
                        String.valueOf(runId)}) == 1;
    }

    @Override
    public List<Long> aEvaluer(Instant maintenant, int n) {
        return redis().zrangebyscore(A_EVALUER, Range.create(0, maintenant.toEpochMilli()), Limit.from(n))
                .stream().map(Long::parseLong).toList();
    }

    @Override
    public void evaluee(long productionId) {
        redis().zrem(A_EVALUER, String.valueOf(productionId));
    }

    @Override
    public void reinscrire(long productionId, Instant a) {
        // LT : ne repousse jamais une évaluation déjà plus proche (une fin concurrente l'a inscrite à 0)
        redis().zadd(A_EVALUER, io.lettuce.core.ZAddArgs.Builder.lt(), a.toEpochMilli(), String.valueOf(productionId));
    }

    @Override
    public List<Long> reinscrireAbsentes(java.util.Collection<Long> productionIds, Instant a) {
        if (productionIds.isEmpty()) {
            return List.of();
        }
        String[] args = new String[productionIds.size() + 1];
        args[0] = String.valueOf(a.toEpochMilli());
        int i = 1;
        for (Long id : productionIds) {
            args[i++] = String.valueOf(id);
        }
        return scripts.executerListe(redis(), "reinscrire-absentes", new String[]{ACTIVES, A_EVALUER}, args).stream()
                .map(Long::parseLong).toList();
    }

    @Override
    public List<Long> retirerFantomes(java.util.Collection<Long> productionIds) {
        if (productionIds.isEmpty()) {
            return List.of();
        }
        String[] args = productionIds.stream().map(String::valueOf).toArray(String[]::new);
        List<Long> retirees = scripts.executerListe(redis(), "retirer-fantomes", new String[]{ACTIVES, A_EVALUER}, args).stream()
                .map(Long::parseLong).toList();
        if (!retirees.isEmpty()) {
            // la chaîne d'une production sans hash est inconnue : retrait dans chaque ensemble d'actives de chaîne (rare)
            String[] retirer = retirees.stream().map(String::valueOf).toArray(String[]::new);
            io.lettuce.core.KeyScanCursor<String> page = null;
            io.lettuce.core.ScanArgs motif = io.lettuce.core.ScanArgs.Builder.matches(PREFIXE + "chaine:*:actives").limit(500);
            do {
                page = page == null ? redis().scan(motif) : redis().scan(page, motif);
                for (String cle : page.getKeys()) {
                    redis().srem(cle, retirer);
                }
            } while (!page.isFinished());
        }
        return retirees;
    }

    @Override
    public List<Long> enFile(JobType type) {
        return redis().zrange(cleFile(type), 0, -1).stream().map(m -> Long.parseLong(m.substring(m.indexOf(':') + 1))).toList();
    }

    @Override
    public List<Prise> prendre(JobType type, int max, int placesLibres, int limiteGlobale, String instance, Instant maintenant) {
        int n = Math.min(max, placesLibres);
        if (n <= 0) {
            return List.of();
        }
        boolean k8s = type == JobType.K8S_JOB;
        List<String> res = scripts.executerListe(redis(), "prendre", new String[]{cleFile(type), K8S_EN_COURS, SEQ_JETON, PRISES},
                new String[]{String.valueOf(n), k8s ? "1" : "0", String.valueOf(k8s ? limiteGlobale : 0), instance,
                        String.valueOf(maintenant.toEpochMilli())});
        List<Prise> prises = new ArrayList<>();
        for (int i = 0; i + 2 < res.size(); i += 3) {
            prises.add(new Prise(Long.parseLong(res.get(i)), Long.parseLong(res.get(i + 1)), res.get(i + 2)));
        }
        return prises;
    }

    @Override
    public List<ResultatDemarrage> demarrerLot(List<Prise> prises, Instant maintenant) {
        if (prises.isEmpty()) {
            return List.of();
        }
        // WAIT ne couvre que les écritures de SA connexion : le script et le WAIT partent de la même connexion dédiée, qui
        // n'est jamais la connexion partagée (le WAIT la bloquerait pour tous les autres appels)
        List<ResultatDemarrage> res = new ArrayList<>(prises.size());
        List<Prise> demarres = new ArrayList<>();
        StatefulRedisConnection<String, String> c = emprunterDediee();
        boolean sain = false;
        try {
            RedisCommands<String, String> cmd = c.sync();
            for (Prise p : prises) {
                List<String> r = scripts.executerListe(cmd, "demarrer",
                        new String[]{cleRun(p.productionId(), p.runId()), FLUX, RUN_PROD, PRISES},
                        new String[]{p.jeton(), String.valueOf(maintenant.toEpochMilli()), maintenant.toString(),
                                String.valueOf(p.productionId()), String.valueOf(p.runId())});
                if ("1".equals(r.get(0))) {
                    demarres.add(p);
                    res.add(new ResultatDemarrage(ResultatDemarrage.Issue.DEMARRE, Long.parseLong(r.get(1))));
                } else {
                    res.add(new ResultatDemarrage(ResultatDemarrage.Issue.PERDU, 0));
                }
            }
            // le démarrage n'est valable que si assez de répliques l'ont reçu : sinon rien n'est lancé
            boolean acquitte = demarres.isEmpty() || waitReplicas <= 0
                    || cmd.waitForReplication(waitReplicas, waitMs) >= waitReplicas;
            sain = true;
            if (!acquitte) {
                remettreLesDemarres(demarres, maintenant);
                for (int i = 0; i < res.size(); i++) {
                    if (res.get(i).issue() == ResultatDemarrage.Issue.DEMARRE) {
                        res.set(i, new ResultatDemarrage(ResultatDemarrage.Issue.NON_ACQUITTE, 0));
                    }
                }
            }
            return res;
        } catch (RuntimeException e) {
            // erreur au milieu du lot : les runs déjà démarrés ne seront pas lancés, ils reviennent en file si possible
            try {
                // toutes les prises du lot, pas seulement celles dont la réponse a été lue : un script dont la réponse est
                // perdue a pu démarrer son run (remettre.lua ne touche qu'un run RUNNING de cette instance)
                remettreLesDemarres(prises, maintenant);
            } catch (RuntimeException ignore) {
                // la reprise des runs RUNNING sans exécution traitera le reste
            }
            throw e;
        } finally {
            rendreDediee(c, sain);
        }
    }

    private void remettreLesDemarres(List<Prise> demarres, Instant maintenant) {
        for (Prise p : demarres) {
            remettreEnFile(p.productionId(), p.runId(), p.jeton().substring(0, p.jeton().lastIndexOf(':')), maintenant);
        }
    }

    /** Emprunte une connexion dédiée au démarrage ; au plus {@code wait-connexions} à la fois, les autres attendent. */
    private StatefulRedisConnection<String, String> emprunterDediee() {
        try {
            permisDediees.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Interrompu pendant l'attente d'une connexion Redis de démarrage", e);
        }
        try {
            StatefulRedisConnection<String, String> c = dediees.poll();
            while (c != null && !c.isOpen()) {
                c = dediees.poll();
            }
            return c != null ? c : client.connect();
        } catch (RuntimeException e) {
            permisDediees.release();
            throw e;
        }
    }

    /** Rend la connexion si elle est saine ; sinon (erreur, connexion fermée) elle est fermée et non réutilisée. */
    private void rendreDediee(StatefulRedisConnection<String, String> c, boolean sain) {
        try {
            if (sain && c.isOpen() && !fermee) {
                dediees.offer(c);
            } else {
                c.close();
            }
        } finally {
            permisDediees.release();
        }
    }

    @Override
    public boolean remettreEnFile(long productionId, long runId, String instance, Instant maintenant) {
        return scripts.executer(redis(), "remettre", new String[]{cleRun(productionId, runId), FLUX, K8S_EN_COURS, RUN_PROD},
                new String[]{instance, String.valueOf(productionId), String.valueOf(runId)}) == 1;
    }

    @Override
    public ResultatTransition terminer(long productionId, long runId, Integer tentative, RunStatus cible, Integer code,
                                       String details, Instant maintenant) {
        if (cible != RunStatus.DONE_OK && cible != RunStatus.DONE_KO) {
            throw new IllegalArgumentException("Statut de fin attendu (DONE_OK ou DONE_KO) : " + cible);
        }
        return finir(productionId, runId, tentative, cible, code, details, maintenant, "");
    }

    @Override
    public ResultatTransition planifierRetry(long productionId, long runId, int tentative, Integer code, String details,
                                             Instant maintenant, Instant prochainEssai) {
        return finir(productionId, runId, tentative, RunStatus.PENDING, code, details, maintenant,
                String.valueOf(prochainEssai.toEpochMilli()));
    }

    private ResultatTransition finir(long productionId, long runId, Integer tentative, RunStatus cible, Integer code,
                                     String details, Instant maintenant, String prochainEssai) {
        if (details != null && details.length() > EtatRun.DETAILS_MAX) {
            throw new IllegalArgumentException("details dépasse " + EtatRun.DETAILS_MAX + " caractères");
        }
        long res = scripts.executer(redis(), "terminer",
                new String[]{cleRun(productionId, runId), FLUX, K8S_EN_COURS, RUN_PROD, A_EVALUER, ECHEANCES, ECHEANCES_RUNS},
                new String[]{tentative == null ? "" : String.valueOf(tentative), cible.name(), texte(code), texte(details),
                        maintenant.toString(), String.valueOf(productionId), String.valueOf(runId), prochainEssai});
        if (res == 2) {
            // le run détient des jetons : rendus juste après la fin ; un crash entre les deux est rattrapé par le balayage
            libererRessources(productionId, runId);
        }
        return res < 0 ? ResultatTransition.ABSENTE : res == 0 ? ResultatTransition.PERDUE : ResultatTransition.FAITE;
    }

    @Override
    public int relancerRetries(Instant maintenant, int n) {
        return (int) scripts.executer(redis(), "relancer", new String[]{ECHEANCES},
                new String[]{String.valueOf(maintenant.toEpochMilli()), String.valueOf(n)});
    }

    @Override
    public OptionalLong productionDuRun(long runId) {
        String v = redis().hget(RUN_PROD, String.valueOf(runId));
        return v == null ? OptionalLong.empty() : OptionalLong.of(Long.parseLong(v));
    }

    @Override
    public boolean referencerSiRunning(long productionId, long runId, String sortie) {
        return scripts.executer(redis(), "referencer", new String[]{cleRun(productionId, runId)}, new String[]{sortie}) == 1;
    }

    @Override
    public int reprendrePrisesPerimees(Instant maintenant, long delaiMs, int n) {
        return (int) scripts.executer(redis(), "reprendre", new String[]{PRISES, K8S_EN_COURS},
                new String[]{String.valueOf(maintenant.toEpochMilli() - delaiMs), String.valueOf(n)});
    }

    @Override
    public boolean cloturer(long productionId, ProductionStatus cible, Instant maintenant) {
        if (cible != ProductionStatus.DONE_OK && cible != ProductionStatus.DONE_KO && cible != ProductionStatus.SKIPPED) {
            throw new IllegalArgumentException("Statut de clôture attendu (DONE_OK, DONE_KO ou SKIPPED) : " + cible);
        }
        return scripts.executer(redis(), "cloturer", new String[]{clePro(productionId), cleRuns(productionId), ACTIVES, A_EVALUER, ARCHIVE,
                        cleAttendants(productionId), A_CONCLURE},
                new String[]{cible.name(), maintenant.toString(), String.valueOf(productionId), String.valueOf(nombreDeShards)}) == 1;
    }

    @Override
    public boolean marquerEnErreur(long productionId, String message) {
        if (message != null && message.length() > MESSAGE_ERREUR_MAX) {
            throw new IllegalArgumentException("message dépasse " + MESSAGE_ERREUR_MAX + " caractères");
        }
        return scripts.executer(redis(), "erreur-production", new String[]{clePro(productionId)},
                new String[]{texte(message)}) == 1;
    }

    @Override
    public boolean enErreur(long productionId) {
        return "1".equals(redis().hget(clePro(productionId), "enErreur"));
    }

    @Override
    public Optional<String> messageErreur(long productionId) {
        return Optional.ofNullable(vide(redis().hget(clePro(productionId), "messageErreur")));
    }

    @Override
    public List<Long> aArchiver() {
        return redis().xrange(ARCHIVE, Range.create("-", "+")).stream()
                .map(m -> Long.parseLong(m.getBody().get("production"))).toList();
    }

    /** Filles closes qui ont encore des attendants (filet de conclusion des sous-chaînes). */
    static final String A_CONCLURE = PREFIXE + "aConclure";

    static String cleAttendants(long filleId) {
        return PREFIXE + "{p" + filleId + "}:attendants";
    }

    @Override
    public boolean attendreFille(long filleId, Attendant attendant) {
        return scripts.executer(redis(), "attendre-fille", new String[]{cleAttendants(filleId), clePro(filleId), A_CONCLURE},
                new String[]{attendant.code(), String.valueOf(filleId)}) == 1;
    }

    @Override
    public List<Attendant> attendants(long filleId) {
        return redis().smembers(cleAttendants(filleId)).stream().map(Attendant::depuis).toList();
    }

    @Override
    public void retirerAttendant(long filleId, Attendant attendant) {
        scripts.executer(redis(), "retirer-attendant", new String[]{cleAttendants(filleId), A_CONCLURE},
                new String[]{attendant.code(), String.valueOf(filleId)});
    }

    @Override
    public List<Long> fillesAConclure(int n) {
        return redis().smembers(A_CONCLURE).stream().map(Long::valueOf).sorted().limit(n).toList();
    }

    @Override
    public boolean reouvrirProduction(long productionId, Instant maintenant) {
        return scripts.executer(redis(), "reouvrir",
                new String[]{clePro(productionId), cleRuns(productionId), ACTIVES, A_EVALUER, cleActives(chaineDe(productionId))},
                new String[]{String.valueOf(productionId)}) == 1;
    }

    private long chaineDe(long productionId) {
        String c = redis().hget(clePro(productionId), "chaine");
        return c == null ? 0 : Long.parseLong(c);
    }

    static String cleDependantes(long chaineId, LocalDate date) {
        return PREFIXE + "dependantes:" + chaineId + ":" + date;
    }

    @Override
    public void inscrireDependante(long productionId, long chaineSourceId, LocalDate date) {
        redis().sadd(cleDependantes(chaineSourceId, date), String.valueOf(productionId));
    }

    @Override
    public void retirerDependante(long productionId, long chaineSourceId, LocalDate date) {
        redis().srem(cleDependantes(chaineSourceId, date), String.valueOf(productionId));
    }

    static final String A_NOTIFIER = PREFIXE + "aNotifier";

    /** Productions dépendantes d'un autre shard à notifier (relais sortant, spec 5.5) : au plus {@code n}, sans les retirer. */
    public List<Long> notificationsASortir(int n) {
        return new ArrayList<>(notificationsAvecCompteur(n).keySet());
    }

    /**
     * Notifications à sortir avec leur compteur (incrémenté par chaque clôture qui notifie la même dépendante) : le relais le
     * rend à {@link #acquitterNotification(long, long)}, qui ne supprime que si aucune clôture n'est survenue depuis.
     */
    public Map<Long, Long> notificationsAvecCompteur(int n) {
        int voulu = Math.max(1, n);
        Map<Long, Long> res = new LinkedHashMap<>();
        io.lettuce.core.ScanCursor curseur = io.lettuce.core.ScanCursor.INITIAL;
        io.lettuce.core.ScanArgs args = io.lettuce.core.ScanArgs.Builder.limit(voulu);
        do {
            io.lettuce.core.MapScanCursor<String, String> page = redis().hscan(A_NOTIFIER, curseur, args);
            for (Map.Entry<String, String> e : page.getMap().entrySet()) {
                if (res.size() < voulu) {
                    res.put(Long.valueOf(e.getKey()), Long.valueOf(e.getValue()));
                }
            }
            curseur = page;
        } while (!curseur.isFinished() && res.size() < voulu);
        return res;
    }

    /** Acquitte une notification quel que soit son compteur (idempotent). */
    public void acquitterNotification(long productionId) {
        redis().hdel(A_NOTIFIER, String.valueOf(productionId));
    }

    /** Acquitte une notification seulement si son compteur est encore {@code compteurLu} ; vrai si elle a été supprimée. */
    public boolean acquitterNotification(long productionId, long compteurLu) {
        return scripts.executer(redis(), "acquitter-notification", new String[]{A_NOTIFIER},
                new String[]{String.valueOf(productionId), String.valueOf(compteurLu)}) == 1;
    }

    @Override
    public Set<Long> dependantes(long chaineSourceId, LocalDate date) {
        return redis().smembers(cleDependantes(chaineSourceId, date)).stream().map(Long::valueOf)
                .collect(java.util.stream.Collectors.toSet());
    }

    @Override
    public Optional<String> sortie(long productionId, long runId) {
        return Optional.ofNullable(vide(redis().hget(cleRun(productionId, runId), "sortie")));
    }

    @Override
    public int k8sEnCours() {
        String v = redis().get(K8S_EN_COURS);
        return v == null ? 0 : Integer.parseInt(v);
    }

    /** Productions lues par appel du script de lecture en bloc. */
    static final int PAQUET_LECTURE = 100;

    @Override
    public List<ProductionLue> lireProductions(Set<Long> chaines) {
        RedisCommands<String, String> r = redis();
        List<String> ids = r.zrange(ACTIVES, 0, -1);
        List<ProductionLue> lues = new ArrayList<>();
        for (int i = 0; i < ids.size(); i += PAQUET_LECTURE) {
            List<String> args = new ArrayList<>();
            args.add(String.valueOf(chaines.size()));
            chaines.forEach(c -> args.add(String.valueOf(c)));
            args.addAll(ids.subList(i, Math.min(ids.size(), i + PAQUET_LECTURE)));
            for (Object brut : scripts.executerBrut(r, "lire-productions", new String[0], args.toArray(String[]::new))) {
                lues.add(production(brut));
            }
        }
        lues.sort(java.util.Comparator.comparingLong(ProductionLue::id));
        return lues;
    }

    @Override
    public Optional<ProductionLue> lireProduction(long productionId) {
        List<Object> res = scripts.executerBrut(redis(), "lire-productions", new String[0],
                new String[]{"0", String.valueOf(productionId)});
        return res.isEmpty() ? Optional.empty() : Optional.of(production(res.get(0)));
    }

    private static ProductionLue production(Object brut) {
        List<?> p = (List<?>) brut;
        List<ProductionLue.RunLu> runs = new ArrayList<>();
        for (Object rb : (List<?>) p.get(2)) {
            List<?> run = (List<?>) rb;
            runs.add(new ProductionLue.RunLu(Long.parseLong(String.valueOf(run.get(0))), paires((List<?>) run.get(1))));
        }
        runs.sort(java.util.Comparator.comparingLong(ProductionLue.RunLu::id));
        return new ProductionLue(Long.parseLong(String.valueOf(p.get(0))), paires((List<?>) p.get(1)), runs);
    }

    private static Map<String, String> paires(List<?> plat) {
        Map<String, String> m = new LinkedHashMap<>();
        for (int i = 0; i + 1 < plat.size(); i += 2) {
            m.put(String.valueOf(plat.get(i)), String.valueOf(plat.get(i + 1)));
        }
        return m;
    }

    static String cleFile(JobType type) {
        return PREFIXE + "pret:" + type.name();
    }

    @Override
    public void programmerEcheances(Map<String, Instant> echeances) {
        if (echeances.isEmpty()) {
            return;
        }
        io.lettuce.core.ScoredValue<String>[] valeurs = echeances.entrySet().stream()
                .map(e -> io.lettuce.core.ScoredValue.just((double) e.getValue().toEpochMilli(), e.getKey()))
                .toArray(io.lettuce.core.ScoredValue[]::new);
        redis().zadd(ECHEANCES_RUNS, valeurs);
    }

    @Override
    public List<String> retirerEcheancesDues(Instant maintenant, int n) {
        return scripts.executerListe(redis(), "echeances-dues", new String[]{ECHEANCES_RUNS},
                new String[]{String.valueOf(maintenant.toEpochMilli()), String.valueOf(n)});
    }

    @Override
    public List<String> echeancesProgrammees() {
        return redis().zrange(ECHEANCES_RUNS, 0, -1);
    }

    @Override
    public void battreInstance(String instance, int ttlS, Instant maintenant) {
        redis().setex(INSTANCE + instance, ttlS, "1");
        redis().sadd(INSTANCES, instance);
    }

    @Override
    public boolean instanceVivante(String instance, Instant maintenant) {
        return redis().exists(INSTANCE + instance) > 0;
    }

    @Override
    public List<String> instancesAvecRunsEnCours() {
        List<String> res = new ArrayList<>();
        for (String i : redis().smembers(INSTANCES)) {
            if (redis().scard(EN_COURS + i) > 0) {
                res.add(i);
            } else if (redis().exists(INSTANCE + i) == 0) {
                redis().srem(INSTANCES, i); // réplique morte sans run en cours : plus rien à réconcilier
            }
        }
        return res;
    }

    @Override
    public java.util.Map<JobType, Long> enFile() {
        java.util.Map<JobType, Long> res = new java.util.EnumMap<>(JobType.class);
        for (JobType t : JobType.values()) {
            if (t != JobType.AGENT) {
                res.put(t, redis().zcard(cleFile(t)));
            }
        }
        return res;
    }

    @Override
    public long enCoursTotal() {
        long total = 0;
        for (String instance : instancesAvecRunsEnCours()) {
            total += redis().scard(EN_COURS + instance);
        }
        return total;
    }

    @Override
    public long productionsActives() {
        return redis().zcard(ACTIVES);
    }

    /** ZSCAN : un identifiant peut revenir sur deux pages et d'autres disparaître pendant le parcours (l'appelant tolère les deux). */
    @Override
    public com.homelab.app.execution.PageProductions productionsActives(String curseur, int n) {
        io.lettuce.core.ScoredValueScanCursor<String> page = redis().zscan(ACTIVES,
                io.lettuce.core.ScanCursor.of(curseur), io.lettuce.core.ScanArgs.Builder.limit(Math.max(1, n)));
        List<Long> ids = new ArrayList<>();
        page.getValues().forEach(v -> ids.add(Long.parseLong(v.getValue())));
        return new com.homelab.app.execution.PageProductions(ids, page.getCursor());
    }

    @Override
    public List<RefRun> runsEnCours(String instance) {
        List<RefRun> res = new ArrayList<>();
        for (String m : redis().smembers(EN_COURS + instance)) {
            int sep = m.indexOf(':');
            res.add(new RefRun(Long.parseLong(m.substring(0, sep)), Long.parseLong(m.substring(sep + 1))));
        }
        return res;
    }

    @Override
    public void retirerDeLIndex(String instance, RefRun ref) {
        redis().srem(EN_COURS + instance, ref.productionId() + ":" + ref.runId());
    }

    @Override
    public boolean prendreVerrou(String nom, String detenteur, long ttlMs) {
        return scripts.executer(redis(), "verrou", new String[]{VERROU + nom}, new String[]{detenteur, String.valueOf(ttlMs)}) == 1;
    }

    @Override
    public void rendreVerrou(String nom, String detenteur) {
        scripts.executer(redis(), "rendre-verrou", new String[]{VERROU + nom}, new String[]{detenteur});
    }

    @Override
    public List<Evenement> evenements(String apres, int n) {
        List<Evenement> lus = new ArrayList<>();
        for (StreamMessage<String, String> m : redis().xrange(FLUX,
                Range.from(Range.Boundary.excluding(apres), Range.Boundary.unbounded()), Limit.from(n))) {
            try {
                Map<String, String> c = m.getBody();
                lus.add(new Evenement(m.getId(), Long.parseLong(c.get("production")),
                        Long.parseLong(c.getOrDefault("run", "0")), RunStatus.valueOf(c.get("statut")),
                        Long.parseLong(c.getOrDefault("chaine", "0")), c.get("env")));
            } catch (RuntimeException e) {
                // entrée illisible (champ absent, statut inconnu) : ignorée, elle ne doit pas bloquer les suivantes
            }
        }
        return lus;
    }

    @Override
    public String finDuFlux() {
        List<StreamMessage<String, String>> dernier = redis().xrevrange(FLUX, Range.unbounded(), Limit.from(1));
        return dernier.isEmpty() ? "0-0" : dernier.get(0).getId();
    }

    @Override
    public ResultatReservation reserverRessources(long productionId, long runId, List<BesoinRessource> besoins, Instant maintenant) {
        List<String> args = new ArrayList<>(List.of(String.valueOf(productionId), String.valueOf(runId),
                String.valueOf(maintenant.toEpochMilli())));
        for (BesoinRessource b : besoins) {
            args.add(String.valueOf(b.ressourceId()));
            args.add(String.valueOf(b.quantite()));
            args.add(String.valueOf(b.capacite()));
            args.add(String.valueOf(b.ttlSecondes() * 1000));
        }
        List<String> res = scripts.executerListe(redis(), "reserver-ressources", new String[]{cleRun(productionId, runId)},
                args.toArray(String[]::new));
        return switch (Integer.parseInt(res.get(0))) {
            case 1 -> ResultatReservation.RESERVEE;
            case 0 -> new ResultatReservation(ResultatReservation.Etat.REFUSEE, Long.parseLong(res.get(1)),
                    Integer.parseInt(res.get(2)), Integer.parseInt(res.get(3)));
            default -> ResultatReservation.NON_ELIGIBLE;
        };
    }

    @Override
    public int libererRessources(long productionId, long runId) {
        MagasinRedis coord = coordinateur;
        if (coord != null) {
            // plusieurs shards : les jetons vivent sur le coordinateur ; le marquage du run (sur ce shard) est effacé APRÈS leur
            // libération (une interruption entre les deux laisse un marquage sans jeton, sans effet : la réservation repasse
            // toujours par le coordinateur avant de marquer)
            int rendus = coord.libererJetons(runId);
            redis().hdel(cleRun(productionId, runId), "ressources");
            return rendus;
        }
        return (int) scripts.executer(redis(), "liberer-ressources", new String[]{cleRun(productionId, runId)},
                new String[]{String.valueOf(productionId), String.valueOf(runId)});
    }

    @Override
    public int ressourceUtilisee(long ressourceId) {
        String v = redis().hget(cleRessource(ressourceId), "u");
        return v == null ? 0 : Integer.parseInt(v);
    }

    static String cleRessource(long id) {
        return PREFIXE + "ressource:" + id;
    }

    @Override
    public int balayerRessources(Instant maintenant) {
        if (coordinateur != null) {
            return balayerJetonsDesRunsLocaux(maintenant);
        }
        RedisCommands<String, String> r = redis();
        int rendus = 0;
        for (String id : r.smembers(RESSOURCES_ACTIVES)) {
            rendus += (int) scripts.executer(r, "balayer-ressource", new String[]{cleRessource(Long.parseLong(id))},
                    new String[]{String.valueOf(maintenant.toEpochMilli()), id});
        }
        return rendus;
    }


    // ---- ressources réparties entre shards : compteurs sur le coordinateur, run sur son shard (spec 5.4) --------------------

    /** Index des jetons d'un run (coordinateur) : propriétaire, tentative, instant, TTL, liste {@code ressource:quantité}. */
    static final String JETONS = PREFIXE + "jetons:";
    /**
     * Runs qui détiennent des jetons (coordinateur) : un ensemble trié PAR SHARD du run ({@code jetonsActifs:<shard>}), membre
     * {@code production:run}, score = instant du prochain examen. Un balayage ne lit que les entrées échues, au plus
     * {@code plafondBalayage} : coût borné, chaque shard ne voit que ses runs.
     */
    static final String JETONS_ACTIFS = PREFIXE + "jetonsActifs";
    /** Compteur monotone incrémenté à chaque libération de jetons (coordinateur) : réveil des attentes des shards. */
    static final String VERSION_LIBERATIONS = PREFIXE + "versionLiberations";

    /** Coordinateur des jetons (nul avec une seule instance : chemin à un seul script) et test « production de ce shard ». */
    private volatile MagasinRedis coordinateur;
    private volatile java.util.function.LongPredicate productionLocale = id -> true;
    private volatile java.util.function.LongToIntFunction shardDeProduction = id -> 0;
    private volatile int monShard;
    /** Nombre de shards (1 sans sharding) : transmis à la clôture pour router les dépendantes d'un autre shard vers le relais. */
    private volatile int nombreDeShards = 1;
    /** Plafond d'entrées examinées par balayage et par shard (le reste est repris au balayage suivant). */
    private volatile int plafondBalayage;
    /** Valeurs par défaut (celles de {@code scheduler.moteur.*}) pour les magasins construits sans propriétés (tests). */
    private static final int PLAFOND_BALAYAGE_DEFAUT = 500;
    private static final long REEXAMEN_JETONS_DEFAUT_MS = 60_000;
    /** Délai maximal avant le prochain examen d'un run qui garde ses jetons (ms). */
    private final long reexamenMs;

    /** Appelé par la façade des shards : ce magasin, le shard {@code monShard}, délègue ses jetons au coordinateur. */
    public void relierCoordinateur(MagasinRedis coordinateur, int monShard, java.util.function.LongToIntFunction shardDeProduction) {
        this.coordinateur = coordinateur;
        this.monShard = monShard;
        this.shardDeProduction = shardDeProduction;
        this.productionLocale = prod -> shardDeProduction.applyAsInt(prod) == monShard;
    }

    /** Appelé par la façade : nombre de shards, pour que la clôture notifie les dépendantes des autres shards. */
    public void nombreDeShards(int n) {
        this.nombreDeShards = Math.max(1, n);
    }

    /** Plafond d'entrées examinées par balayage (essais et réglage fin). */
    public void plafondBalayage(int plafond) {
        this.plafondBalayage = plafond;
    }

    /**
     * COORDINATEUR : prend les jetons du run (tout ou rien, id croissant), idempotent par {@code (run, tentative)}. Écrit
     * l'index {@code jetons:<run>} ; ne lit aucun état de run.
     */
    public ResultatReservation reserverJetons(long productionId, long runId, int tentative, List<BesoinRessource> besoins,
                                              Instant maintenant) {
        List<String> args = new ArrayList<>(List.of(String.valueOf(productionId), String.valueOf(runId),
                String.valueOf(tentative), String.valueOf(maintenant.toEpochMilli()),
                String.valueOf(shardDeProduction.applyAsInt(productionId))));
        besoins.stream().sorted(java.util.Comparator.comparingLong(BesoinRessource::ressourceId)).forEach(b -> {
            args.add(String.valueOf(b.ressourceId()));
            args.add(String.valueOf(b.quantite()));
            args.add(String.valueOf(b.capacite()));
            args.add(String.valueOf(b.ttlSecondes() * 1000));
        });
        List<String> res = scripts.executerListe(redis(), "reserver-jetons", new String[]{JETONS + runId},
                args.toArray(String[]::new));
        return Integer.parseInt(res.get(0)) == 1 ? ResultatReservation.RESERVEE
                : new ResultatReservation(ResultatReservation.Etat.REFUSEE, Long.parseLong(res.get(1)),
                Integer.parseInt(res.get(2)), Integer.parseInt(res.get(3)));
    }

    /** SHARD du run : marque le run « ressources réservées » s'il est {@code WAITING} ou en attente (idempotent). */
    public boolean marquerReserve(long productionId, long runId) {
        return scripts.executer(redis(), "marquer-reserve", new String[]{cleRun(productionId, runId)}, new String[0]) == 1;
    }

    /**
     * COORDINATEUR : rend les jetons du run d'après son index (idempotent) ; signale la libération. La libération est PAR RUN,
     * pas par tentative : la fin tardive d'une tentative périmée libérerait les jetons de la suivante, comme avec un seul shard
     * (les fins périmées sont déjà écartées en amont par {@code markTerminalTentative}). {@code ressourcesLiberees} reste alimenté
     * sur le coordinateur mais n'est plus consommé par le moteur avec plusieurs shards (borné par le nombre d'ids de ressources).
     */
    public int libererJetons(long runId) {
        return (int) scripts.executer(redis(), "liberer-jetons", new String[]{JETONS + runId},
                new String[]{String.valueOf(runId)});
    }

    /** COORDINATEUR : version de libération (croît à chaque libération) ; un shard qui la voit changer ré-essaie ses attentes. */
    @Override
    public long versionLiberations() {
        String v = redis().get(VERSION_LIBERATIONS);
        return v == null ? 0 : Long.parseLong(v);
    }

    /** COORDINATEUR : force le réveil des attentes de tous les shards (signal manuel). */
    public void signalerLiberation() {
        redis().incr(VERSION_LIBERATIONS);
    }

    /** Ressources dont des runs de CE shard attendent un jeton : ensemble tenu par {@code attendre-ressource.lua}, élagué ici. */
    @Override
    public List<Long> ressourcesEnAttente() {
        List<Long> ids = new ArrayList<>();
        for (String id : redis().smembers(RESSOURCES_EN_ATTENTE)) {
            if (scripts.executer(redis(), "elaguer-attente", new String[]{cleAttente(Long.parseLong(id))}, new String[]{id}) == 0) {
                ids.add(Long.parseLong(id));
            }
        }
        return ids;
    }

    static final String RESSOURCES_EN_ATTENTE = PREFIXE + "ressourcesEnAttente";
    /** Version de libération PAR ressource (coordinateur) : un shard ne ré-essaie que les ressources dont elle a changé. */
    static final String VERSIONS_RESSOURCES = PREFIXE + "versionsRessources";

    @Override
    public List<Long> versionsLiberations(List<Long> ressources) {
        if (ressources.isEmpty()) {
            return List.of();
        }
        return redis().hmget(VERSIONS_RESSOURCES, ressources.stream().map(String::valueOf).toArray(String[]::new)).stream()
                .map(v -> v.hasValue() ? Long.parseLong(v.getValue()) : 0L).toList();
    }

    /** Runs de ce shard marqués « jetons à rendre » (étape 1 faite) : membre {@code production:run}. */
    static final String JETONS_A_RENDRE = PREFIXE + "jetonsARendre";

    /**
     * Reprend les runs marqués « jetons à rendre » : libération sur le coordinateur (sans effet si l'index a déjà disparu),
     * puis remise en attente de réservation. Parcourt l'ensemble du SHARD, pas l'index du coordinateur : une interruption après
     * la libération ne laisse donc aucun run marqué hors de portée.
     */
    private int reprendreMarques(MagasinRedis coord, Instant maintenant) {
        int rendus = 0;
        for (String membre : redis().smembers(JETONS_A_RENDRE)) {
            String[] pr = membre.split(":");
            coord.libererJetons(Long.parseLong(pr[1]));
            if (scripts.executer(redis(), "rendre-pris", new String[]{cleRun(Long.parseLong(pr[0]), Long.parseLong(pr[1]))},
                    new String[]{"remettre", pr[0], pr[1], String.valueOf(maintenant.toEpochMilli())}) == 1) {
                rendus++;
            }
        }
        return rendus;
    }

    /**
     * SHARD : balayage des runs de ce shard qui détiennent des jetons (liste lue sur le coordinateur). Mêmes règles que
     * {@code balayer-ressource.lua}, dans l'ordre de la spec 5.4 bis : décision conditionnelle sur le shard (pose le marqueur et
     * retire le run de la file de prêts), libération sur le coordinateur, remise en attente de réservation sur le shard.
     */
    private int balayerJetonsDesRunsLocaux(Instant maintenant) {
        MagasinRedis coord = coordinateur;
        RedisCommands<String, String> c = coord.redis();
        int rendus = reprendreMarques(coord, maintenant);
        String cle = JETONS_ACTIFS + ":" + monShard;
        List<String> dus = c.zrangebyscore(cle, Range.create(Double.NEGATIVE_INFINITY, (double) maintenant.toEpochMilli()),
                Limit.create(0, plafondBalayage));
        for (String membre : dus) {
            String[] pr = membre.split(":");
            long prod = Long.parseLong(pr[0]);
            long run = Long.parseLong(pr[1]);
            Map<String, String> index = c.hgetall(JETONS + run);
            if (index.isEmpty()) {
                c.zrem(cle, membre); // index déjà libéré
                continue;
            }
            long acquis = Long.parseLong(index.get("a"));
            long code = scripts.executer(redis(), "rendre-pris", new String[]{cleRun(prod, run)},
                    new String[]{"decider", pr[0], pr[1], String.valueOf(maintenant.toEpochMilli()), index.get("a"),
                            index.get("ttl")});
            if (code == 0) {
                // garde ses jetons : prochain examen au plus tard à l'expiration de sa réservation, sinon dans reexamenMs
                long prochain = maintenant.toEpochMilli() + reexamenMs;
                long expiration = acquis + Long.parseLong(index.get("ttl")) + 1;
                if (expiration > maintenant.toEpochMilli()) {
                    prochain = Math.min(prochain, expiration);
                }
                c.zadd(cle, io.lettuce.core.ZAddArgs.Builder.xx(), (double) prochain, membre);
                continue;
            }
            coord.libererJetons(run);
            if (code == 2) {
                scripts.executer(redis(), "rendre-pris", new String[]{cleRun(prod, run)},
                        new String[]{"remettre", pr[0], pr[1], String.valueOf(maintenant.toEpochMilli())});
            }
            rendus++;
        }
        return rendus;
    }

    @Override
    public void reinscrireAReserver(RefRun run) {
        redis().zadd(A_RESERVER, 0, run.productionId() + ":" + run.runId());
    }

    @Override
    public void signalerRessource(long ressourceId) {
        redis().sadd(RESSOURCES_LIBEREES, String.valueOf(ressourceId));
    }

    static String cleAttente(long ressourceId) {
        return PREFIXE + "attenteRessource:" + ressourceId;
    }

    @Override
    public boolean mettreEnAttente(long productionId, long runId, long ressourceId, Long score, String motif) {
        return scripts.executer(redis(), "attendre-ressource", new String[]{cleRun(productionId, runId), FLUX},
                new String[]{String.valueOf(ressourceId), score == null ? "" : String.valueOf(score), texte(motif),
                        String.valueOf(productionId), String.valueOf(runId)}) == 1;
    }

    @Override
    public boolean preparerReserve(long productionId, long runId, Long score, Instant maintenant) {
        return scripts.executer(redis(), "preparer-reserve", new String[]{cleRun(productionId, runId), FLUX},
                new String[]{score == null ? "" : String.valueOf(score), String.valueOf(maintenant.toEpochMilli()),
                        String.valueOf(productionId), String.valueOf(runId)}) == 1;
    }

    @Override
    public List<RefRun> enAttente(long ressourceId, int n) {
        return redis().zrange(cleAttente(ressourceId), 0, Math.max(0, n) - 1).stream().map(MagasinRedis::ref).toList();
    }

    @Override
    public void retirerAttente(long ressourceId, RefRun run) {
        redis().zrem(cleAttente(ressourceId), run.productionId() + ":" + run.runId());
    }

    @Override
    public List<RefRun> aReserver(int n) {
        return redis().zpopmin(A_RESERVER, n).stream().map(v -> ref(v.getValue())).toList();
    }

    @Override
    public List<Long> ressourcesLiberees(int n) {
        return redis().spop(RESSOURCES_LIBEREES, n).stream().map(Long::parseLong).toList();
    }

    // ---- archive (lot 9) : voir ArchiveRedis ----------------------------------------------------------------------

    @Override
    public void demanderArchivage(long productionId) {
        archive.demander(productionId);
    }

    @Override
    public List<DemandeArchivage> aArchiver(String consommateur, int n, long reclamerApresMs) {
        return archive.aArchiver(consommateur, n, reclamerApresMs);
    }

    @Override
    public Optional<ProductionArchivable> lireArchivable(long productionId) {
        return archive.lire(productionId, production(productionId), this::runs);
    }

    @Override
    public boolean purger(long productionId, long gardeUniciteS) {
        return archive.purger(productionId, gardeUniciteS, false);
    }

    @Override
    public void acquitterArchivage(String entreeId) {
        archive.acquitter(entreeId);
    }

    @Override
    public void acquitterArchivages(java.util.Collection<String> entreeIds) {
        archive.acquitter(entreeIds);
    }

    @Override
    public long archivesEnAttente() {
        return archive.enAttente();
    }

    @Override
    public List<EtatProduction> productionsDeLaChaine(long chaineId) {
        return archive.idsDeLaChaine(chaineId).stream().map(id -> production(id.longValue())).flatMap(Optional::stream).toList();
    }

    @Override
    public int supprimerProductionsDeLaChaine(long chaineId) {
        int nbRuns = 0;
        for (long id : archive.idsDeLaChaine(chaineId)) {
            nbRuns += redis().scard(cleRuns(id)).intValue();
            archive.purger(id, 0, true);
        }
        archive.viderIndex(chaineId);
        redis().del(cleActives(chaineId));
        return nbRuns;
    }

    // ---- Actions opérateur (lot 12) ----

    private String[] clesOperateur(long productionId) {
        return new String[]{clePro(productionId), cleRuns(productionId), FLUX, K8S_EN_COURS, RUN_PROD, A_EVALUER, ECHEANCES,
                PRISES, ACTIVES, ARCHIVE};
    }

    private static ResultatAction resultat(List<String> r) {
        return new ResultatAction(ResultatAction.Code.valueOf(r.get(0)),
                r.get(1).isEmpty() ? null : RunStatus.valueOf(r.get(1)),
                r.get(2).isEmpty() ? null : ProductionStatus.valueOf(r.get(2)), Integer.parseInt(r.get(3)));
    }

    @Override
    public ResultatAction agirSurRun(long productionId, long runId, ActionRun action, RunStatus cible, String trace,
                                     Instant maintenant) {
        if (action == ActionRun.DEFINIR && cible != RunStatus.DONE_OK && cible != RunStatus.DONE_KO
                && cible != RunStatus.RUNNING && cible != RunStatus.WAITING) {
            throw new IllegalArgumentException("Statut non modifiable : " + cible);
        }
        return resultat(scripts.executerListe(redis(), "operateur", clesOperateur(productionId),
                new String[]{"RUN", action.name(), cible == null ? "" : cible.name(), texte(trace), maintenant.toString(),
                        String.valueOf(maintenant.toEpochMilli()), String.valueOf(productionId), String.valueOf(runId)}));
    }

    @Override
    public ResultatAction agirSurProduction(long productionId, ActionProduction action, String trace, Instant maintenant,
                                            int versionChaine, List<EtatRun> nouveauxRuns) {
        List<String> args = new ArrayList<>(List.of("PRODUCTION", action.name(), "", texte(trace), maintenant.toString(),
                String.valueOf(maintenant.toEpochMilli()), String.valueOf(productionId), String.valueOf(versionChaine),
                String.valueOf(nouveauxRuns.size())));
        for (EtatRun n : nouveauxRuns) {
            args.addAll(List.of(String.valueOf(n.id()), String.valueOf(n.etapeId()), String.valueOf(n.jobId()), n.type().name()));
        }
        return resultat(scripts.executerListe(redis(), "operateur", clesOperateur(productionId), args.toArray(String[]::new)));
    }

    @Override
    public OptionalLong localiserRun(long runId) {
        long p = scripts.executer(redis(), "localiser-run", new String[]{RUN_PROD, ACTIVES, ARCHIVE},
                new String[]{String.valueOf(runId)});
        return p == 0 ? OptionalLong.empty() : OptionalLong.of(p);
    }

    @Override
    public boolean recharger(ProductionArchivee a) {
        EtatProduction p = a.production();
        List<String> cles = new ArrayList<>(List.of(PREFIXE + "unique:" + p.chaineId() + ":" + p.date() + ":" + p.occurrence(),
                clePro(p.id()), cleRuns(p.id()), cleDerniere(p.chaineId(), p.date())));
        List<String> args = new ArrayList<>(List.of(String.valueOf(p.id()), String.valueOf(p.occurrence())));
        Map<String, String> champs = new LinkedHashMap<>();
        champs.put("chaine", String.valueOf(p.chaineId()));
        champs.put("date", p.date().toString());
        champs.put("occurrence", String.valueOf(p.occurrence()));
        champs.put("statut", p.statut().name());
        champs.put("prevueLe", texte(p.prevueLe()));
        champs.put("versionChaine", String.valueOf(p.versionChaine()));
        champs.put("epoch", "1");
        if (a.enErreur()) {
            champs.put("enErreur", "1");
            champs.put("messageErreur", texte(a.messageErreur()));
        }
        args.add(String.valueOf(champs.size()));
        champs.forEach((k, v) -> {
            args.add(k);
            args.add(v);
        });
        for (EtatRun e : a.runs()) {
            cles.add(cleRun(p.id(), e.id()));
            Map<String, String> c = new LinkedHashMap<>();
            c.put("etape", String.valueOf(e.etapeId()));
            c.put("job", String.valueOf(e.jobId()));
            c.put("type", e.type().name());
            c.put("statut", e.statut().name());
            c.put("tentative", String.valueOf(e.tentative()));
            c.put("debut", texte(e.debut()));
            c.put("fin", texte(e.fin()));
            c.put("instance", texte(e.instance()));
            c.put("code", texte(e.code()));
            c.put("motif", texte(e.motif()));
            c.put("saute", e.sauteParOperateur() ? "1" : "0");
            c.put("details", texte(e.details()));
            if (a.forces().contains(e.id())) {
                c.put("force", "1");
            }
            args.add(String.valueOf(e.id()));
            args.add(String.valueOf(c.size()));
            c.forEach((k, v) -> {
                args.add(k);
                args.add(v);
            });
        }
        return scripts.executer(redis(), "recharger", cles.toArray(String[]::new), args.toArray(String[]::new)) == 1;
    }

    @Override
    public boolean retirerRechargee(long productionId) {
        return scripts.executer(redis(), "retirer-rechargee", new String[]{clePro(productionId), cleRuns(productionId)},
                new String[]{String.valueOf(productionId)}) == 1;
    }

    @Override
    public boolean estForce(long productionId, long runId) {
        return "1".equals(redis().hget(cleRun(productionId, runId), "force"));
    }

    @Override
    public int epoch(long productionId) {
        String v = redis().hget(clePro(productionId), "epoch");
        return v == null ? 0 : Integer.parseInt(v);
    }

    // ------------------------------------------------------------------ agents (lot 13)

    static String cleFileAgent(long agentId) {
        return cleFile(JobType.AGENT) + ":" + agentId;
    }

    static String cleEnCoursAgent(long agentId) {
        return PREFIXE + "agent:" + agentId + ":enCours";
    }

    static String cleLancement(String lancementId) {
        return PREFIXE + "lancement:" + lancementId;
    }

    private static RefRun ref(String membre) {
        int i = membre.indexOf(':');
        return new RefRun(Long.parseLong(membre.substring(0, i)), Long.parseLong(membre.substring(i + 1)));
    }

    @Override
    public boolean preparerPourAgent(long productionId, long runId, long score, long agentId, Instant maintenant) {
        return scripts.executer(redis(), "preparer-agent",
                new String[]{cleRun(productionId, runId), FLUX, cleFileAgent(agentId)},
                new String[]{String.valueOf(score), String.valueOf(maintenant.toEpochMilli()), String.valueOf(productionId),
                        String.valueOf(runId), String.valueOf(agentId)}) == 1;
    }

    @Override
    public List<RefRun> pretsPourAgent(long agentId, int n) {
        return scripts.executerListe(redis(), "prets-agent", new String[]{cleFile(JobType.AGENT), cleFileAgent(agentId)},
                new String[]{String.valueOf(n), String.valueOf(agentId)}).stream().map(MagasinRedis::ref).toList();
    }

    @Override
    public List<RefRun> remettreAgentLot(long agentId, int runsMax, List<Remise> demandes, Instant maintenant) {
        if (demandes.isEmpty()) {
            return List.of();
        }
        // même principe que demarrerLot : script et WAIT sur la même connexion dédiée ; non acquitté = rien n'est remis
        StatefulRedisConnection<String, String> c = emprunterDediee();
        boolean sain = false;
        try {
            RedisCommands<String, String> cmd = c.sync();
            List<String> args = new ArrayList<>(List.of(String.valueOf(agentId), String.valueOf(runsMax),
                    String.valueOf(maintenant.toEpochMilli()), maintenant.toString(), String.valueOf(LANCEMENT_TTL_SECONDES)));
            for (Remise d : demandes) {
                args.add(String.valueOf(d.productionId()));
                args.add(String.valueOf(d.runId()));
                args.add(d.lancementId());
            }
            List<String> pris;
            try {
                pris = scripts.executerListe(cmd, "remettre-agent",
                        new String[]{cleFile(JobType.AGENT), cleFileAgent(agentId), cleEnCoursAgent(agentId), FLUX, RUN_PROD},
                        args.toArray(String[]::new));
                boolean acquitte = pris.isEmpty() || waitReplicas <= 0 || cmd.waitForReplication(waitReplicas, waitMs) >= waitReplicas;
                sain = true;
                if (acquitte) {
                    return pris.stream().map(MagasinRedis::ref).toList();
                }
            } catch (RuntimeException e) {
                // réponse perdue : le script a pu remettre des runs qui ne seront pas envoyés, on les annule
                annulerRemises(agentId, demandes);
                throw e;
            }
            annulerRemises(agentId, demandes);
            return List.of();
        } finally {
            rendreDediee(c, sain);
        }
    }

    private void annulerRemises(long agentId, List<Remise> demandes) {
        List<String> args = new ArrayList<>(List.of(String.valueOf(agentId)));
        for (Remise d : demandes) {
            args.add(String.valueOf(d.productionId()));
            args.add(String.valueOf(d.runId()));
            args.add(d.lancementId());
        }
        scripts.executer(redis(), "annuler-remise-agent",
                new String[]{FLUX, cleFileAgent(agentId), cleEnCoursAgent(agentId), RUN_PROD}, args.toArray(String[]::new));
    }

    @Override
    public int enCoursDeLAgent(long agentId) {
        return (int) scripts.executer(redis(), "en-cours-agent", new String[]{cleEnCoursAgent(agentId)},
                new String[]{String.valueOf(agentId)});
    }

    @Override
    public int enAttenteDeLAgent(long agentId) {
        return redis().zcard(cleFileAgent(agentId)).intValue();
    }

    @Override
    public Optional<Lancement> lancement(long productionId, long runId) {
        Map<String, String> h = redis().hgetall(cleRun(productionId, runId));
        String id = vide(h.get("lancementId"));
        if (id == null) {
            return Optional.empty();
        }
        String recu = vide(h.get("recuLe"));
        return Optional.of(new Lancement(id, Long.parseLong(h.get("agent")),
                Instant.ofEpochMilli(Long.parseLong(h.get("remisLe"))), recu == null ? null : Instant.ofEpochMilli(Long.parseLong(recu))));
    }

    @Override
    public Optional<RefRun> runDuLancement(String lancementId) {
        String v = lancementId == null ? null : redis().get(cleLancement(lancementId));
        return v == null ? Optional.empty() : Optional.of(ref(v));
    }

    @Override
    public List<RefRun> remisSansRecu(long agentId, Instant avant) {
        return scripts.executerListe(redis(), "sans-recu-agent", new String[]{cleEnCoursAgent(agentId)},
                new String[]{String.valueOf(agentId), String.valueOf(avant.toEpochMilli())}).stream().map(MagasinRedis::ref)
                .sorted(java.util.Comparator.comparingLong(RefRun::runId)).toList();
    }

    private boolean accuse(String lancementId, String... args) {
        if (lancementId == null) {
            return false;
        }
        String[] tous = new String[args.length + 1];
        System.arraycopy(args, 0, tous, 0, args.length);
        tous[args.length] = lancementId;
        return scripts.executer(redis(), "accuse-agent", new String[]{cleLancement(lancementId)}, tous) == 1;
    }

    @Override
    public boolean marquerRecu(long agentId, String lancementId, Instant maintenant) {
        return accuse(lancementId, "recu", String.valueOf(agentId), String.valueOf(maintenant.toEpochMilli()), "");
    }

    @Override
    public boolean marquerRenvoi(String lancementId, Instant avant, Instant maintenant) {
        return accuse(lancementId, "renvoi", String.valueOf(avant.toEpochMilli()), String.valueOf(maintenant.toEpochMilli()), "");
    }

    @Override
    public boolean demarrageAgent(String lancementId, Instant debut, String sortie) {
        return accuse(lancementId, "demarrage", debut.toString(), sortie == null ? "0" : "1", sortie == null ? "" : sortie);
    }
}
