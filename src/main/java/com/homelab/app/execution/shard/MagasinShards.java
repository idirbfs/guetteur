package com.homelab.app.execution.shard;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.ActionProduction;
import com.homelab.app.execution.ActionRun;
import com.homelab.app.execution.Attendant;
import com.homelab.app.execution.BesoinRessource;
import com.homelab.app.execution.DemandeArchivage;
import com.homelab.app.execution.Echeance;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.Evenement;
import com.homelab.app.execution.MagasinAgents;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.Prise;
import com.homelab.app.execution.ProductionArchivable;
import com.homelab.app.execution.ProductionArchivee;
import com.homelab.app.execution.ProductionLue;
import com.homelab.app.execution.RefRun;
import com.homelab.app.execution.ResultatAction;
import com.homelab.app.execution.ResultatDemarrage;
import com.homelab.app.execution.ResultatReservation;
import com.homelab.app.execution.ResultatTransition;
import com.homelab.app.execution.Topologie;
import com.homelab.app.execution.redis.MagasinRedis;
import jakarta.annotation.PreDestroy;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiFunction;

/**
 * Façade du moteur Redis sur plusieurs instances (shards). Chaque méthode est de l'une de ces classes :
 * <ul>
 *   <li>par identifiant de production (les identifiants de runs et de productions portent leur shard : {@code shardDe}) ;
 *   quand une méthode reçoit une production et un run, le routage suit la production ;</li>
 *   <li>par chaîne ({@code shardDeChaine}) ;</li>
 *   <li>balayage de tous les shards en tourniquet (le shard par lequel on commence change à chaque appel : aucun shard
 *   n'est privé de service quand la limite est atteinte avant la fin du tour) ;</li>
 *   <li>sur tous les shards (agrégation).</li>
 * </ul>
 * Les jetons de ressources vivent sur le coordinateur, le run et son attente sur son shard. Les dépendantes (barrière des liens)
 * sont inscrites sur le shard de la chaîne source et notifiées entre shards par le relais {@link RelaisBarriere} ; le flux
 * d'événements a un curseur par shard.
 * Agents ({@link MagasinAgents}, spec §5.7) : ce qui vise un run ou une production suit le shard de la production ; ce qui
 * vise un AGENT (sa file, son ensemble « en cours ») est un balayage de tous les shards, car un agent reçoit les runs de tous
 * les shards ; un {@code lancementId} est cherché shard par shard (l'index n'existe que sur le shard du run).
 * Avec un seul shard le moteur n'utilise pas cette façade (le {@link MagasinRedis} unique est le bean).
 */
public class MagasinShards implements MagasinExecutions, MagasinAgents {

    private static final String CURSEURS = "curseurs par shard";

    private final ShardRouter router;
    private final List<MagasinRedis> magasins;
    private final int coordinateur;
    private final AtomicInteger rotation = new AtomicInteger();

    public MagasinShards(ShardRouter router, List<MagasinRedis> magasins, int coordinateur) {
        if (magasins.size() != router.shards()) {
            throw new IllegalArgumentException("Le routeur compte " + router.shards() + " shard(s) pour " + magasins.size()
                    + " instance(s) Redis.");
        }
        if (coordinateur < 0 || coordinateur >= magasins.size()) {
            throw new IllegalArgumentException("Coordinateur hors de la liste des instances : " + coordinateur);
        }
        this.router = router;
        this.magasins = List.copyOf(magasins);
        this.coordinateur = coordinateur;
        if (magasins.size() > 1) {
            for (int i = 0; i < magasins.size(); i++) {
                int shard = i;
                this.magasins.get(i).nombreDeShards(magasins.size());
                this.magasins.get(i).relierCoordinateur(this.magasins.get(coordinateur), shard, router::shardDe);
            }
        }
    }

    @Override
    public int nombreDeShards() {
        return magasins.size();
    }

    @Override
    public MagasinExecutions pourShard(int shard) {
        return magasins.get(shard);
    }

    /** Ferme toutes les instances. */
    @PreDestroy
    public void fermer() {
        magasins.forEach(MagasinRedis::fermer);
    }

    // ---- routage

    private MagasinRedis deId(long id) {
        return magasins.get(router.shardDe(id));
    }

    private MagasinRedis deChaine(long chaineId) {
        return magasins.get(router.shardDeChaine(chaineId));
    }

    /** Ordre de visite des shards pour un balayage équitable : départ tournant. */
    private int depart() {
        return Math.floorMod(rotation.getAndIncrement(), magasins.size());
    }

    /** Balayage équitable : au plus {@code max} éléments, chaque shard recevant le reliquat de la limite. */
    private <T> List<T> balayer(int max, BiFunction<MagasinRedis, Integer, List<T>> lecture) {
        List<T> res = new ArrayList<>();
        int depart = depart();
        for (int k = 0; k < magasins.size() && res.size() < max; k++) {
            res.addAll(lecture.apply(magasins.get((depart + k) % magasins.size()), max - res.size()));
        }
        return res;
    }

    private int balayerCompte(int max, BiFunction<MagasinRedis, Integer, Integer> action) {
        int total = 0;
        int depart = depart();
        for (int k = 0; k < magasins.size() && total < max; k++) {
            total += action.apply(magasins.get((depart + k) % magasins.size()), max - total);
        }
        return total;
    }

    private long somme(java.util.function.ToLongFunction<MagasinRedis> f) {
        long t = 0;
        for (MagasinRedis m : magasins) {
            t += f.applyAsLong(m);
        }
        return t;
    }

    // ---- par chaîne

    @Override
    public long creerProduction(EtatProduction production, List<EtatRun> runs) {
        verifierCoherence(production, runs);
        return deChaine(production.chaineId()).creerProduction(production, runs);
    }

    @Override
    public long creerProduction(EtatProduction production, List<EtatRun> runs, Map<Long, Topologie> topologie) {
        verifierCoherence(production, runs);
        return deChaine(production.chaineId()).creerProduction(production, runs, topologie);
    }

    /**
     * Invariant des identifiants porteurs du shard : la production s'écrit sur le shard de sa chaîne et se relit par son
     * identifiant ; les runs suivent la production. Une violation écrirait sur un shard et lirait sur l'autre.
     */
    private void verifierCoherence(EtatProduction production, List<EtatRun> runs) {
        int shard = router.shardDeChaine(production.chaineId());
        if (router.shardDe(production.id()) != shard) {
            throw new IllegalArgumentException("Production " + production.id() + " : son identifiant désigne le shard "
                    + router.shardDe(production.id()) + " mais sa chaîne " + production.chaineId() + " est sur le shard " + shard);
        }
        for (EtatRun r : runs) {
            if (router.shardDe(r.id()) != shard) {
                throw new IllegalArgumentException("Run " + r.id() + " : son identifiant désigne le shard " + router.shardDe(r.id())
                        + " mais sa production " + production.id() + " est sur le shard " + shard);
            }
        }
    }

    @Override
    public OptionalInt derniereOccurrence(long chaineId, LocalDate date) {
        return deChaine(chaineId).derniereOccurrence(chaineId, date);
    }

    @Override
    public OptionalLong idProduction(long chaineId, LocalDate date, int occurrence) {
        return deChaine(chaineId).idProduction(chaineId, date, occurrence);
    }

    @Override
    public boolean chaineActive(long chaineId) {
        return deChaine(chaineId).chaineActive(chaineId);
    }

    @Override
    public long nombreProductionsActives(long chaineId) {
        return deChaine(chaineId).nombreProductionsActives(chaineId);
    }

    @Override
    public List<EtatProduction> productionsDeLaChaine(long chaineId) {
        return deChaine(chaineId).productionsDeLaChaine(chaineId);
    }

    @Override
    public int supprimerProductionsDeLaChaine(long chaineId) {
        return deChaine(chaineId).supprimerProductionsDeLaChaine(chaineId);
    }

    @Override
    public List<ProductionLue> lireProductions(Set<Long> chaines) {
        if (chaines.isEmpty()) { // ensemble vide = toutes les chaînes : tous les shards
            List<ProductionLue> toutes = new ArrayList<>();
            magasins.forEach(m -> toutes.addAll(m.lireProductions(chaines)));
            toutes.sort(java.util.Comparator.comparingLong(ProductionLue::id));
            return toutes;
        }
        Map<Integer, Set<Long>> parShard = new TreeMap<>();
        for (long c : chaines) {
            parShard.computeIfAbsent(router.shardDeChaine(c), k -> new LinkedHashSet<>()).add(c);
        }
        List<ProductionLue> res = new ArrayList<>();
        parShard.forEach((shard, cs) -> res.addAll(magasins.get(shard).lireProductions(cs)));
        res.sort(java.util.Comparator.comparingLong(ProductionLue::id)); // ordre stable : par identifiant de production
        return res;
    }

    // ---- par identifiant

    @Override
    public Optional<EtatProduction> production(long productionId) {
        return deId(productionId).production(productionId);
    }

    @Override
    public Optional<EtatRun> run(long productionId, long runId) {
        return deId(productionId).run(productionId, runId);
    }

    @Override
    public List<Optional<EtatRun>> runsDe(List<RefRun> refs) {
        List<Optional<EtatRun>> res = new ArrayList<>(java.util.Collections.nCopies(refs.size(), Optional.empty()));
        Map<Integer, List<Integer>> parShard = new TreeMap<>();
        for (int i = 0; i < refs.size(); i++) {
            parShard.computeIfAbsent(router.shardDe(refs.get(i).productionId()), k -> new ArrayList<>()).add(i);
        }
        parShard.forEach((shard, indices) -> {
            List<Optional<EtatRun>> lus = magasins.get(shard).runsDe(indices.stream().map(refs::get).toList());
            for (int j = 0; j < indices.size(); j++) {
                res.set(indices.get(j), lus.get(j));
            }
        });
        return res;
    }

    @Override
    public List<Optional<EtatProduction>> productionsDe(List<Long> ids) {
        List<Optional<EtatProduction>> res = new ArrayList<>(java.util.Collections.nCopies(ids.size(), Optional.empty()));
        Map<Integer, List<Integer>> parShard = new TreeMap<>();
        for (int i = 0; i < ids.size(); i++) {
            parShard.computeIfAbsent(router.shardDe(ids.get(i)), k -> new ArrayList<>()).add(i);
        }
        parShard.forEach((shard, indices) -> {
            List<Optional<EtatProduction>> lus = magasins.get(shard).productionsDe(indices.stream().map(ids::get).toList());
            for (int j = 0; j < indices.size(); j++) {
                res.set(indices.get(j), lus.get(j));
            }
        });
        return res;
    }

    @Override
    public List<EtatRun> runs(long productionId) {
        return deId(productionId).runs(productionId);
    }

    @Override
    public List<EtatRun> runsPourEvaluation(long productionId) {
        return deId(productionId).runsPourEvaluation(productionId);
    }

    @Override
    public ResultatTransition transition(long productionId, long runId, RunStatus attendu, RunStatus cible,
                                         Map<String, String> champs) {
        return deId(productionId).transition(productionId, runId, attendu, cible, champs);
    }

    @Override
    public boolean preparer(long productionId, long runId, long score, Instant maintenant) {
        return deId(productionId).preparer(productionId, runId, score, maintenant);
    }

    @Override
    public void evaluee(long productionId) {
        deId(productionId).evaluee(productionId);
    }

    @Override
    public void reinscrire(long productionId, Instant a) {
        deId(productionId).reinscrire(productionId, a);
    }

    @Override
    public boolean cloturer(long productionId, ProductionStatus cible, Instant maintenant) {
        return deId(productionId).cloturer(productionId, cible, maintenant);
    }

    @Override
    public boolean marquerEnErreur(long productionId, String message) {
        return deId(productionId).marquerEnErreur(productionId, message);
    }

    @Override
    public boolean enErreur(long productionId) {
        return deId(productionId).enErreur(productionId);
    }

    @Override
    public Optional<String> messageErreur(long productionId) {
        return deId(productionId).messageErreur(productionId);
    }

    @Override
    public List<ResultatDemarrage> demarrerLot(List<Prise> prises, Instant maintenant) {
        ResultatDemarrage[] res = new ResultatDemarrage[prises.size()];
        Map<Integer, List<Integer>> parShard = new TreeMap<>();
        for (int i = 0; i < prises.size(); i++) {
            parShard.computeIfAbsent(router.shardDe(prises.get(i).productionId()), k -> new ArrayList<>()).add(i);
        }
        parShard.forEach((shard, indices) -> {
            List<ResultatDemarrage> r = magasins.get(shard).demarrerLot(indices.stream().map(prises::get).toList(), maintenant);
            for (int j = 0; j < indices.size(); j++) {
                res[indices.get(j)] = r.get(j);
            }
        });
        return List.of(res);
    }

    @Override
    public boolean remettreEnFile(long productionId, long runId, String instance, Instant maintenant) {
        return deId(productionId).remettreEnFile(productionId, runId, instance, maintenant);
    }

    @Override
    public ResultatTransition terminer(long productionId, long runId, Integer tentative, RunStatus cible, Integer code,
                                       String details, Instant maintenant) {
        return deId(productionId).terminer(productionId, runId, tentative, cible, code, details, maintenant);
    }

    @Override
    public ResultatTransition planifierRetry(long productionId, long runId, int tentative, Integer code, String details,
                                             Instant maintenant, Instant prochainEssai) {
        return deId(productionId).planifierRetry(productionId, runId, tentative, code, details, maintenant, prochainEssai);
    }

    /** Le shard du run se déduit de son identifiant : un seul shard est interrogé. */
    @Override
    public OptionalLong productionDuRun(long runId) {
        return deId(runId).productionDuRun(runId);
    }

    @Override
    public OptionalLong localiserRun(long runId) {
        return deId(runId).localiserRun(runId);
    }

    @Override
    public boolean referencerSiRunning(long productionId, long runId, String sortie) {
        return deId(productionId).referencerSiRunning(productionId, runId, sortie);
    }

    @Override
    public Optional<String> sortie(long productionId, long runId) {
        return deId(productionId).sortie(productionId, runId);
    }

    @Override
    public boolean reouvrirProduction(long productionId, Instant maintenant) {
        return deId(productionId).reouvrirProduction(productionId, maintenant);
    }

    @Override
    public Optional<ProductionLue> lireProduction(long productionId) {
        return deId(productionId).lireProduction(productionId);
    }

    @Override
    public ResultatAction agirSurRun(long productionId, long runId, ActionRun action, RunStatus cible, String trace,
                                     Instant maintenant) {
        return deId(productionId).agirSurRun(productionId, runId, action, cible, trace, maintenant);
    }

    @Override
    public ResultatAction agirSurProduction(long productionId, ActionProduction action, String trace, Instant maintenant,
                                            int versionChaine, List<EtatRun> nouveauxRuns) {
        return deId(productionId).agirSurProduction(productionId, action, trace, maintenant, versionChaine, nouveauxRuns);
    }

    @Override
    public boolean estForce(long productionId, long runId) {
        return deId(productionId).estForce(productionId, runId);
    }

    @Override
    public int epoch(long productionId) {
        return deId(productionId).epoch(productionId);
    }

    // ---- sous-chaînes : le shard de la FILLE (le parent est conclu par GardeRedis avec ses propres identifiants)

    @Override
    public boolean attendreFille(long filleId, Attendant attendant) {
        return deId(filleId).attendreFille(filleId, attendant);
    }

    @Override
    public List<Attendant> attendants(long filleId) {
        return deId(filleId).attendants(filleId);
    }

    @Override
    public void retirerAttendant(long filleId, Attendant attendant) {
        deId(filleId).retirerAttendant(filleId, attendant);
    }

    @Override
    public List<Long> fillesAConclure(int n) {
        return balayer(n, (m, reste) -> m.fillesAConclure(reste));
    }

    // ---- archivage

    @Override
    public void demanderArchivage(long productionId) {
        deId(productionId).demanderArchivage(productionId);
    }

    @Override
    public Optional<ProductionArchivable> lireArchivable(long productionId) {
        return deId(productionId).lireArchivable(productionId);
    }

    @Override
    public boolean purger(long productionId, long gardeUniciteS) {
        return deId(productionId).purger(productionId, gardeUniciteS);
    }

    @Override
    public boolean recharger(ProductionArchivee archivee) {
        return deId(archivee.production().id()).recharger(archivee);
    }

    @Override
    public boolean retirerRechargee(long productionId) {
        return deId(productionId).retirerRechargee(productionId);
    }

    @Override
    public List<Long> aArchiver() {
        List<Long> res = new ArrayList<>();
        magasins.forEach(m -> res.addAll(m.aArchiver()));
        return res;
    }

    /**
     * Les identifiants d'entrée du flux d'archive sont propres à chaque shard (deux shards peuvent produire le même) :
     * la façade les rend préfixés par le shard (« shard:id ») pour que l'acquittement retrouve son propriétaire. Les
     * consommateurs par shard ({@link #pourShard}) gardent les identifiants bruts.
     */
    @Override
    public List<DemandeArchivage> aArchiver(String consommateur, int n, long reclamerApresMs) {
        List<DemandeArchivage> res = new ArrayList<>();
        int depart = depart();
        for (int k = 0; k < magasins.size() && res.size() < n; k++) {
            int shard = (depart + k) % magasins.size();
            for (DemandeArchivage d : magasins.get(shard).aArchiver(consommateur, n - res.size(), reclamerApresMs)) {
                res.add(new DemandeArchivage(shard + ":" + d.id(), d.productionId()));
            }
        }
        return res;
    }

    @Override
    public void acquitterArchivage(String entreeId) {
        int deuxPoints = entreeId == null ? -1 : entreeId.indexOf(':');
        int shard;
        try {
            shard = Integer.parseInt(entreeId.substring(0, deuxPoints));
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("Identifiant d'entrée d'archive sans shard (« shard:id » attendu) : " + entreeId);
        }
        if (shard < 0 || shard >= magasins.size()) {
            throw new IllegalArgumentException("Identifiant d'entrée d'archive d'un shard inexistant : " + entreeId);
        }
        magasins.get(shard).acquitterArchivage(entreeId.substring(deuxPoints + 1));
    }

    @Override
    public void acquitterArchivages(java.util.Collection<String> entreeIds) {
        java.util.Map<Integer, List<String>> parShard = new java.util.HashMap<>();
        for (String id : entreeIds) {
            int deuxPoints = id == null ? -1 : id.indexOf(':');
            int shard;
            try {
                shard = Integer.parseInt(id.substring(0, deuxPoints));
            } catch (RuntimeException e) {
                throw new IllegalArgumentException("Identifiant d'entrée d'archive sans shard (« shard:id » attendu) : " + id);
            }
            if (shard < 0 || shard >= magasins.size()) {
                throw new IllegalArgumentException("Identifiant d'entrée d'archive d'un shard inexistant : " + id);
            }
            parShard.computeIfAbsent(shard, k -> new java.util.ArrayList<>()).add(id.substring(deuxPoints + 1));
        }
        parShard.forEach((shard, ids) -> magasins.get(shard).acquitterArchivages(ids));
    }

    @Override
    public long archivesEnAttente() {
        return somme(MagasinRedis::archivesEnAttente);
    }

    // ---- balayage de tous les shards

    @Override
    public List<Long> aEvaluer(Instant maintenant, int n) {
        return balayer(n, (m, reste) -> m.aEvaluer(maintenant, reste));
    }

    @Override
    public List<Long> enFile(JobType type) {
        List<Long> res = new ArrayList<>();
        magasins.forEach(m -> res.addAll(m.enFile(type)));
        return res;
    }

    @Override
    public Map<JobType, Long> enFile() {
        Map<JobType, Long> res = new HashMap<>();
        magasins.forEach(m -> m.enFile().forEach((t, v) -> res.merge(t, v, Long::sum)));
        return res;
    }

    /**
     * Prend sur chaque shard à tour de rôle jusqu'à {@code max} runs. Le plafond global (quota K8S) est réparti à parts
     * égales : chaque shard reçoit {@code ceil(limiteGlobale / N)}, de sorte que le total reste borné par la limite
     * arrondie au multiple de N supérieur.
     */
    @Override
    public List<Prise> prendre(JobType type, int max, int placesLibres, int limiteGlobale, String instance, Instant maintenant) {
        int n = Math.min(max, placesLibres);
        List<Prise> res = new ArrayList<>();
        if (n <= 0) {
            return res;
        }
        int parShard = limiteGlobale > 0 ? (limiteGlobale + magasins.size() - 1) / magasins.size() : limiteGlobale;
        int depart = depart();
        for (int k = 0; k < magasins.size() && res.size() < n; k++) {
            int reste = n - res.size();
            res.addAll(magasins.get((depart + k) % magasins.size()).prendre(type, reste, reste, parShard, instance, maintenant));
        }
        return res;
    }

    @Override
    public int reprendrePrisesPerimees(Instant maintenant, long delaiMs, int n) {
        return balayerCompte(n, (m, reste) -> m.reprendrePrisesPerimees(maintenant, delaiMs, reste));
    }

    @Override
    public int relancerRetries(Instant maintenant, int n) {
        return balayerCompte(n, (m, reste) -> m.relancerRetries(maintenant, reste));
    }

    @Override
    public int k8sEnCours() {
        int t = 0;
        for (MagasinRedis m : magasins) {
            t += m.k8sEnCours();
        }
        return t;
    }

    @Override
    public long enCoursTotal() {
        return somme(MagasinRedis::enCoursTotal);
    }

    @Override
    public List<Long> reinscrireAbsentes(java.util.Collection<Long> productionIds, Instant a) {
        throw new UnsupportedOperationException("Réinscription des productions absentes : par shard (pourShard)");
    }

    @Override
    public List<Long> retirerFantomes(java.util.Collection<Long> productionIds) {
        throw new UnsupportedOperationException("Retrait des productions fantômes : par shard (pourShard)");
    }

    @Override
    public long productionsActives() {
        return somme(MagasinRedis::productionsActives);
    }

    @Override
    public com.homelab.app.execution.PageProductions productionsActives(String curseur, int n) {
        throw new UnsupportedOperationException("Parcours des productions actives : par shard (pourShard)");
    }

    /** Une échéance suit la production qu'elle désigne ; un membre illisible va au coordinateur. */
    @Override
    public void programmerEcheances(Map<String, Instant> echeances) {
        Map<Integer, Map<String, Instant>> parShard = new TreeMap<>();
        echeances.forEach((membre, quand) -> {
            Echeance e = Echeance.lire(membre);
            int shard = e == null ? coordinateur : router.shardDe(e.production());
            parShard.computeIfAbsent(shard, k -> new HashMap<>()).put(membre, quand);
        });
        parShard.forEach((shard, lot) -> magasins.get(shard).programmerEcheances(lot));
    }

    @Override
    public List<String> retirerEcheancesDues(Instant maintenant, int n) {
        return balayer(n, (m, reste) -> m.retirerEcheancesDues(maintenant, reste));
    }

    @Override
    public List<String> echeancesProgrammees() {
        List<String> res = new ArrayList<>();
        magasins.forEach(m -> res.addAll(m.echeancesProgrammees()));
        return res;
    }

    // ---- sur tous les shards

    // échec partiel possible (un shard injoignable) : le battement est rejoué au cycle suivant, TTL court
    @Override
    public void battreInstance(String instance, int ttlS, Instant maintenant) {
        RuntimeException premiere = null;
        for (MagasinRedis m : magasins) { // un shard en panne n'empêche jamais le battement des autres (clé de vie jamais expirée à tort)
            try {
                m.battreInstance(instance, ttlS, maintenant);
            } catch (RuntimeException e) {
                if (premiere == null) {
                    premiere = e;
                } else {
                    premiere.addSuppressed(e);
                }
            }
        }
        if (premiere != null) {
            throw premiere;
        }
    }

    @Override
    public boolean instanceVivante(String instance, Instant maintenant) {
        for (MagasinRedis m : magasins) {
            if (m.instanceVivante(instance, maintenant)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public List<String> instancesAvecRunsEnCours() {
        Set<String> res = new LinkedHashSet<>();
        magasins.forEach(m -> res.addAll(m.instancesAvecRunsEnCours()));
        return new ArrayList<>(res);
    }

    @Override
    public List<RefRun> runsEnCours(String instance) {
        List<RefRun> res = new ArrayList<>();
        magasins.forEach(m -> res.addAll(m.runsEnCours(instance)));
        return res;
    }

    @Override
    public void retirerDeLIndex(String instance, RefRun ref) {
        deId(ref.productionId()).retirerDeLIndex(instance, ref);
    }

    @Override
    public boolean prendreVerrou(String nom, String detenteur, long ttlMs) {
        return magasins.get(coordinateur).prendreVerrou(nom, detenteur, ttlMs);
    }

    @Override
    public void rendreVerrou(String nom, String detenteur) {
        magasins.get(coordinateur).rendreVerrou(nom, detenteur);
    }

    // ---- flux d'événements : un curseur par shard

    @Override
    public List<Evenement> evenements(String apres, int n) {
        throw new UnsupportedOperationException(CURSEURS);
    }

    @Override
    public String finDuFlux() {
        throw new UnsupportedOperationException(CURSEURS);
    }

    // ---- ressources : compteurs sur le coordinateur, run sur son shard (spec 5.4 et 5.4 bis)

    private MagasinRedis coordinateur() {
        return magasins.get(coordinateur);
    }

    /**
     * Réservation en deux étapes : (1) jetons sur le coordinateur (tout ou rien, idempotent par run et tentative), (2) marquage
     * du run sur son shard. Marquage refusé (run arrêté entre les deux) : jetons rendus. Un run tué entre les deux étapes laisse
     * des jetons que le balayage rend ; il n'entre jamais en file de prêts sans marquage (preparer-reserve l'exige).
     */
    @Override
    public ResultatReservation reserverRessources(long productionId, long runId, List<BesoinRessource> besoins, Instant maintenant) {
        MagasinRedis shard = deId(productionId);
        Optional<EtatRun> run = shard.run(productionId, runId);
        if (run.isEmpty() || (run.get().statut() != RunStatus.WAITING && run.get().statut() != RunStatus.PENDING)) {
            return ResultatReservation.NON_ELIGIBLE;
        }
        // la tentative est relue ici (l'interface de réservation ne la porte pas) : une fenêtre courte où une relance la change
        // est sans conséquence, reserverJetons rend alors les jetons de l'ancienne tentative avant de reprendre
        ResultatReservation res = coordinateur().reserverJetons(productionId, runId, run.get().tentative(), besoins, maintenant);
        if (!res.reservee()) {
            return res;
        }
        if (!shard.marquerReserve(productionId, runId)) {
            coordinateur().libererJetons(runId);
            return ResultatReservation.NON_ELIGIBLE;
        }
        return ResultatReservation.RESERVEE;
    }

    @Override
    public int libererRessources(long productionId, long runId) {
        return deId(productionId).libererRessources(productionId, runId); // jetons du coordinateur, marquage sur le shard
    }

    @Override
    public boolean mettreEnAttente(long productionId, long runId, long ressourceId, Long score, String motif) {
        return deId(productionId).mettreEnAttente(productionId, runId, ressourceId, score, motif);
    }

    @Override
    public boolean preparerReserve(long productionId, long runId, Long score, Instant maintenant) {
        return deId(productionId).preparerReserve(productionId, runId, score, maintenant);
    }

    /** Pas de file d'attente sur le coordinateur : l'attente d'une ressource est sur le shard de chaque run (agrégée ici). */
    @Override
    public List<RefRun> enAttente(long ressourceId, int n) {
        return balayer(n, (m, k) -> m.enAttente(ressourceId, k));
    }

    @Override
    public void retirerAttente(long ressourceId, RefRun run) {
        deId(run.productionId()).retirerAttente(ressourceId, run);
    }

    @Override
    public List<RefRun> aReserver(int n) {
        return balayer(n, MagasinRedis::aReserver);
    }

    @Override
    public List<Long> ressourcesLiberees(int n) {
        return coordinateur().ressourcesLiberees(n);
    }

    @Override
    public long versionLiberations() {
        return coordinateur().versionLiberations();
    }

    @Override
    public List<Long> versionsLiberations(List<Long> ressources) {
        return coordinateur().versionsLiberations(ressources);
    }

    /** Balayage de chaque shard : ses propres runs, les propriétaires étant lus dans {@code jetons:<run>} du coordinateur. */
    @Override
    public int balayerRessources(Instant maintenant) {
        int rendus = 0;
        for (MagasinRedis m : magasins) {
            rendus += m.balayerRessources(maintenant);
        }
        return rendus;
    }

    @Override
    public void reinscrireAReserver(RefRun run) {
        deId(run.productionId()).reinscrireAReserver(run);
    }

    @Override
    public void signalerRessource(long ressourceId) {
        coordinateur().signalerRessource(ressourceId);
        coordinateur().signalerLiberation(); // tous les shards ré-essaient leurs attentes
    }

    @Override
    public int ressourceUtilisee(long ressourceId) {
        return coordinateur().ressourceUtilisee(ressourceId);
    }

    // ---- dépendantes (index sur le shard de la chaîne source ; notification entre shards par RelaisBarriere)

    @Override
    public void inscrireDependante(long productionId, long chaineSourceId, LocalDate date) {
        deChaine(chaineSourceId).inscrireDependante(productionId, chaineSourceId, date);
    }

    @Override
    public void retirerDependante(long productionId, long chaineSourceId, LocalDate date) {
        deChaine(chaineSourceId).retirerDependante(productionId, chaineSourceId, date);
    }

    @Override
    public Set<Long> dependantes(long chaineSourceId, LocalDate date) {
        return deChaine(chaineSourceId).dependantes(chaineSourceId, date);
    }

    // ---- agents (spec §5.7)

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(MagasinShards.class);

    /** Par production : file de l'agent sur le shard du run. */
    @Override
    public boolean preparerPourAgent(long productionId, long runId, long score, long agentId, Instant maintenant) {
        return deId(productionId).preparerPourAgent(productionId, runId, score, agentId, maintenant);
    }

    /**
     * Balayage : file de l'agent de chaque shard, entrelacée en tourniquet (au plus {@code n}). L'ordre de priorité est celui
     * de chaque shard ; entre shards les rangs se suivent à tour de rôle (le départ tourne, aucun shard n'est privilégié).
     */
    @Override
    public List<RefRun> pretsPourAgent(long agentId, int n) {
        int depart = depart();
        List<List<RefRun>> parShard = new ArrayList<>();
        for (int k = 0; k < magasins.size(); k++) {
            parShard.add(magasins.get((depart + k) % magasins.size()).pretsPourAgent(agentId, n));
        }
        List<RefRun> res = new ArrayList<>();
        for (int rang = 0; res.size() < n; rang++) {
            boolean pris = false;
            for (List<RefRun> l : parShard) {
                if (rang < l.size() && res.size() < n) {
                    res.add(l.get(rang));
                    pris = true;
                }
            }
            if (!pris) {
                break;
            }
        }
        return res;
    }

    /**
     * Les demandes sont groupées par shard de production (ordre conservé) ; chaque shard remet son lot dans UN script
     * atomique. {@code runsMax} reste global : la place restante est calculée sur tous les shards (les runs déjà en cours
     * ailleurs sont déduits), puis chaque lot reçoit {@code enCoursLocal + placeRestante}. Le verrou de ligne de l'agent
     * (postgres) sérialise les remises d'un même agent : pas de dépassement concurrent. Un shard dont le lot n'est pas
     * acquitté (ou en erreur : il annule alors son propre lot) ne remet rien et n'empêche pas les autres ; un lot déjà
     * acquitté est rendu même si un autre shard échoue (un LANCER sans RECU serait de toute façon renvoyé).
     */
    @Override
    public List<RefRun> remettreAgentLot(long agentId, int runsMax, List<Remise> demandes, Instant maintenant) {
        if (demandes.isEmpty()) {
            return List.of();
        }
        Map<Integer, List<Remise>> parShard = new TreeMap<>();
        for (Remise d : demandes) {
            parShard.computeIfAbsent(router.shardDe(d.productionId()), x -> new ArrayList<>()).add(d);
        }
        int[] enCours = new int[magasins.size()];
        int total = 0;
        for (int i = 0; i < magasins.size(); i++) {
            enCours[i] = magasins.get(i).enCoursDeLAgent(agentId);
            total += enCours[i];
        }
        int reste = runsMax - total;
        Set<RefRun> remis = new LinkedHashSet<>();
        RuntimeException echec = null;
        for (Map.Entry<Integer, List<Remise>> e : parShard.entrySet()) {
            if (reste <= 0) {
                break;
            }
            int shard = e.getKey();
            try {
                List<RefRun> pris = magasins.get(shard).remettreAgentLot(agentId, enCours[shard] + reste, e.getValue(), maintenant);
                remis.addAll(pris);
                reste -= pris.size();
            } catch (RuntimeException ex) {
                LOG.warn("Remise à l'agent {} : échec sur le shard {} ({})", agentId, shard, ex.getClass().getSimpleName());
                echec = ex;
            }
        }
        if (echec != null && remis.isEmpty()) {
            throw echec;
        }
        List<RefRun> res = new ArrayList<>();
        for (Remise d : demandes) {
            RefRun ref = new RefRun(d.productionId(), d.runId());
            if (remis.contains(ref)) {
                res.add(ref);
            }
        }
        return res;
    }

    /** Somme sur les shards (l'ensemble « en cours » de l'agent existe sur chacun). */
    @Override
    public int enCoursDeLAgent(long agentId) {
        int total = 0;
        for (MagasinRedis m : magasins) {
            total += m.enCoursDeLAgent(agentId);
        }
        return total;
    }

    /** Somme sur les shards. */
    @Override
    public int enAttenteDeLAgent(long agentId) {
        int total = 0;
        for (MagasinRedis m : magasins) {
            total += m.enAttenteDeLAgent(agentId);
        }
        return total;
    }

    @Override
    public Optional<Lancement> lancement(long productionId, long runId) {
        return deId(productionId).lancement(productionId, runId);
    }

    /** Un {@code lancementId} ne porte pas son shard : tous les shards sont interrogés, la première réponse non vide gagne. */
    @Override
    public Optional<RefRun> runDuLancement(String lancementId) {
        for (MagasinRedis m : magasins) {
            Optional<RefRun> r = m.runDuLancement(lancementId);
            if (r.isPresent()) {
                return r;
            }
        }
        return Optional.empty();
    }

    /** Union des shards, triée par run comme sur un shard seul. */
    @Override
    public List<RefRun> remisSansRecu(long agentId, Instant avant) {
        List<RefRun> res = new ArrayList<>();
        for (MagasinRedis m : magasins) {
            res.addAll(m.remisSansRecu(agentId, avant));
        }
        res.sort(java.util.Comparator.comparingLong(RefRun::runId));
        return res;
    }

    /**
     * Accusés par {@code lancementId} : l'index n'existe que sur le shard du run, les autres répondent faux sans rien toucher ;
     * le premier vrai arrête la recherche (un seul appelant gagne, comme sur un shard seul).
     */
    @Override
    public boolean marquerRecu(long agentId, String lancementId, Instant maintenant) {
        for (MagasinRedis m : magasins) {
            if (m.marquerRecu(agentId, lancementId, maintenant)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean marquerRenvoi(String lancementId, Instant avant, Instant maintenant) {
        for (MagasinRedis m : magasins) {
            if (m.marquerRenvoi(lancementId, avant, maintenant)) {
                return true;
            }
        }
        return false;
    }

    @Override
    public boolean demarrageAgent(String lancementId, Instant debut, String sortie) {
        for (MagasinRedis m : magasins) {
            if (m.demarrageAgent(lancementId, debut, sortie)) {
                return true;
            }
        }
        return false;
    }
}
