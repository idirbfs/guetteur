package com.homelab.guetteur.execution;

import com.homelab.guetteur.livestatus.Donnees;
import java.time.Instant;
import java.time.LocalDateTime;
import com.homelab.guetteur.config.ErreurConfiguration;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Supplier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.DelayQueue;
import java.util.concurrent.Delayed;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Predicate;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lance chaque contrôle à son heure, sur place ou par les workers de sa zone. shortcut: file en mémoire d'une
 * seule JVM ; à partager quand plusieurs instances devront ordonnancer ensemble.
 */
public class Ordonnanceur implements Planificateur, AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(Ordonnanceur.class);

    /** Activité depuis le bilan précédent. Retard : écart entre l'heure prévue et le lancement. */
    public record Bilan(long executes, long creneauxSautes, long sansReponse, int enVol, long retardP50Ms, long retardP99Ms,
            long dureeMoyenneMs) {
    }

    private record Tache(Donnees.Surveille cible, long prevu, boolean forcee) implements Delayed {
        @Override
        public long getDelay(TimeUnit unite) {
            return unite.convert(prevu - System.currentTimeMillis(), TimeUnit.MILLISECONDS);
        }

        @Override
        public int compareTo(Delayed autre) {
            return Long.compare(prevu, ((Tache) autre).prevu);
        }
    }

    private final Donnees donnees;
    private final Executant executant;
    private final Traitement traitement;
    /** La tâche valable de chaque objet ; une tâche remplacée reste dans la file et sera ignorée. */
    private final Map<Donnees.Surveille, Tache> attendues = new ConcurrentHashMap<>();
    private final Map<Donnees.Surveille, Tache> demandees = new ConcurrentHashMap<>();
    /** Les objets que cet ordonnanceur contrôle : un hôte parti vers un autre réplica n'y est plus, ses tâches s'éteignent. */
    private final java.util.Set<Donnees.Surveille> actifs = ConcurrentHashMap.newKeySet();
    private final int paralleles;
    private final int parallelesReseau;
    /** Processus en même temps : chacun coûte un fork et des fils de lecture. */
    private final Semaphore processus;
    /** Contrôles réseau en même temps (NRPE interne) : une socket et un fil virtuel, sans processus. */
    private final Semaphore reseau;
    /** Un fil virtuel par contrôle : l'attente d'une socket ou d'un processus ne retient aucun fil de plateforme. */
    private final ExecutorService controles =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("controle-", 0).factory());
    private final DelayQueue<Tache> file = new DelayQueue<>();
    private final List<Thread> fils = new ArrayList<>();
    private final AtomicInteger enVol = new AtomicInteger();
    /** Contrôles lancés et pas terminés : annulés à l'arrêt, ce qui tue leurs processus. */
    private final java.util.Set<java.util.concurrent.CompletableFuture<ResultatControle>> enCours =
            ConcurrentHashMap.newKeySet();
    private final LongAdder sautes = new LongAdder();
    private final LongAdder perdus = new LongAdder();
    /** Sous le nombre de connexions à la base : chaque retour peut en demander une. */
    static final int RETOURS_PARALLELES = 8;
    public static final int PARALLELES_RESEAU = 5000;
    private final ExecutorService retours;
    private volatile Distant distant;
    private final ConcurrentLinkedQueue<long[]> mesures = new ConcurrentLinkedQueue<>();

    public Ordonnanceur(Donnees donnees, Executant executant, int paralleles) {
        this(donnees, executant, new Traitement(() -> Instant.now().getEpochSecond(), List.of()), paralleles);
    }

    public Ordonnanceur(Donnees donnees, Executant executant, Traitement traitement, int paralleles) {
        this(donnees, executant, traitement, paralleles, PARALLELES_RESEAU);
    }

    /** @param paralleles processus lancés en même temps ; @param parallelesReseau contrôles réseau en même temps */
    public Ordonnanceur(Donnees donnees, Executant executant, Traitement traitement, int paralleles,
            int parallelesReseau) {
        this(donnees, executant, traitement, paralleles, parallelesReseau, RETOURS_PARALLELES);
    }

    /**
     * @param retoursParalleles retours de contrôle traités en même temps (suite : base, journal) ; sous le nombre de
     *        connexions à la base, car chaque retour peut en demander une
     */
    public Ordonnanceur(Donnees donnees, Executant executant, Traitement traitement, int paralleles,
            int parallelesReseau, int retoursParalleles) {
        this.retours = Executors.newFixedThreadPool(retoursParalleles,
                Thread.ofPlatform().daemon().name("retour-", 0).factory());
        this.traitement = traitement;
        this.donnees = donnees;
        this.executant = executant;
        this.paralleles = paralleles;
        this.parallelesReseau = parallelesReseau;
        // files d'attente équitables : les contrôles passent dans l'ordre de leur échéance
        this.processus = new Semaphore(paralleles, true);
        this.reseau = new Semaphore(parallelesReseau, true);
    }

    private volatile Predicate<Donnees.Surveille> suspendu = cible -> false;

    /** Dépendances : un contrôle actif suspendu est reporté, pas exécuté. */
    public void suspendreSi(Predicate<Donnees.Surveille> condition) {
        this.suspendu = condition;
    }

    /** Les contrôles d'une zone ({@code poller_tag}) vont aux workers de cette zone. */
    public void deporter(Distant distant) {
        this.distant = distant;
    }

    public void demarrer() {
        ajouter(donnees.surveilles());
        // un seul fil prend les échéances ; chaque contrôle s'exécute dans son fil virtuel
        fils.add(Thread.ofPlatform().daemon().name("ordonnanceur").start(this::boucle));
        LOG.info("{} contrôles planifiés, {} processus et {} contrôles réseau en parallèle au plus",
                donnees.surveilles().size(), paralleles, parallelesReseau);
    }

    /** Ajoute des objets au fil de l'eau (répartition dynamique) : premier contrôle étalé sur leur intervalle. */
    public void ajouter(java.util.Collection<Donnees.Surveille> objets) {
        if (distant == null) {
            objets.stream().map(s -> s.definition().options().zone()).filter(z -> !z.isEmpty())
                    .findFirst().ifPresent(zone -> {
                        throw new ErreurConfiguration("poller_tag " + zone
                                + " : aucun serveur de workers (guetteur.workers.port)");
                    });
        }
        long maintenant = System.currentTimeMillis();
        for (var cible : objets) {
            var d = cible.definition();
            // premier lancement étalé sur l'intervalle
            long decalage = Math.floorMod((d.hote() + "/" + d.service()).hashCode(), d.intervalle().toMillis());
            actifs.add(cible);
            planifier(new Tache(cible, maintenant + decalage, false));
        }
    }

    /**
     * Retire des objets : leurs tâches en attente sont oubliées, et le résultat d'un contrôle déjà lancé est jeté, pour
     * que le réplica qui les reprend ne reçoive pas de notification en double.
     */
    public synchronized void retirer(java.util.Collection<Donnees.Surveille> objets) {
        for (var cible : objets) {
            actifs.remove(cible);
            attendues.remove(cible);
            demandees.remove(cible);
        }
    }

    private synchronized void planifier(Tache tache) {
        if (!actifs.contains(tache.cible())) {
            return;
        }
        var demande = demandees.remove(tache.cible());
        var retenue = demande != null && demande.prevu() < tache.prevu() ? demande : tache;
        attendues.put(retenue.cible(), retenue);
        file.add(retenue);
    }

    @Override
    public synchronized void relancer(Donnees.Surveille cible, long quandSecondes, boolean force) {
        if (!actifs.contains(cible)) {
            return;
        }
        var tache = new Tache(cible, Math.max(System.currentTimeMillis(), quandSecondes * 1000), force);
        if (attendues.containsKey(cible)) {
            attendues.put(cible, tache);
            file.add(tache);
            cible.ligne().maj(Map.of("next_check", tache.prevu() / 1000));
        } else {
            // en cours d'exécution : repris à la fin
            demandees.put(cible, tache);
        }
    }

    private void boucle() {
        try {
            while (!Thread.currentThread().isInterrupted()) {
                Tache tache = file.take();
                if (attendues.remove(tache.cible(), tache)) {
                    controles.execute(() -> traiter(tache));
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private void traiter(Tache tache) {
        if (!actifs.contains(tache.cible())) {
            return;
        }
        var definition = tache.cible().definition();
        long retard = Math.max(0, System.currentTimeMillis() - tache.prevu());
        if (!tache.forcee() && controleSuspendu(tache.cible())) {
            planifier(new Tache(tache.cible(), System.currentTimeMillis() + definition.intervalle().toMillis(), false));
            return;
        }
        enVol.incrementAndGet();
        String zone = definition.options().zone();
        if (zone.isEmpty()) {
            lancerLocalement(tache, definition.arguments());
        } else {
            lancerDansLaZone(tache, zone, retard);
        }
    }

    /** Contrôles actifs coupés (objet ou général), hors période, ou suspendus par une dépendance. */
    private boolean controleSuspendu(Donnees.Surveille cible) {
        var definition = cible.definition();
        String general = definition.service() == null ? "execute_host_checks" : "execute_service_checks";
        return Integer.valueOf(0).equals(cible.ligne().get("active_checks_enabled"))
                || Integer.valueOf(0).equals(donnees.statut().get(general))
                || !donnees.dansLaPeriode(definition.options().periodeControle(), LocalDateTime.now())
                || suspendu.test(cible);
    }

    private void lancerLocalement(Tache tache, List<String> arguments) {
        var limite = executant.sansProcessus(arguments) ? reseau : processus;
        try {
            limite.acquire();
        } catch (InterruptedException e) {
            enVol.decrementAndGet();
            Thread.currentThread().interrupt();
            return;
        }
        // le retard compte l'attente d'une place
        long retardReel = Math.max(0, System.currentTimeMillis() - tache.prevu());
        var futur = executant.executerAsync(arguments);
        enCours.add(futur);
        // la place revient à la fin du contrôle, pas à celle d'un fil : rien n'attend pendant l'exécution
        futur.whenCompleteAsync((resultat, erreur) -> {
            enCours.remove(futur);
            try {
                conclure(tache, retardReel, () -> {
                    if (erreur != null && !(erreur instanceof java.util.concurrent.CancellationException)) {
                        throw new IllegalStateException(erreur);
                    }
                    return resultat;
                });
            } finally {
                limite.release();
            }
        }, controles);
    }

    private void lancerDansLaZone(Tache tache, String zone, long retard) {
        // sans bloquer le fil : un worker lent ne doit pas retarder les contrôles locaux
        distant.soumettre(zone, tache.cible().definition().arguments()).whenCompleteAsync((resultat, erreur) -> {
            // le contrôle a pu attendre une place chez un worker : le retard se mesure au retour
            long reel = resultat == null ? retard
                    : Math.max(0, System.currentTimeMillis() - tache.prevu() - resultat.dureeMs());
            conclure(tache, reel, () -> resultat);
        }, retours);
    }

    /** {@code execution} rend {@code null} quand aucun résultat n'est arrivé : l'état ne change pas. */
    private void conclure(Tache tache, long retard, Supplier<ResultatControle> execution) {
        var definition = tache.cible().definition();
        var ligne = tache.cible().ligne();
        long intervalle = definition.intervalle().toMillis();
        try {
            var resultat = execution.get();
            if (!actifs.contains(tache.cible())) {
                return;
            }
            if (resultat == null) {
                perdus.increment();
                planifier(new Tache(tache.cible(), System.currentTimeMillis() + definition.reessai().toMillis(), false));
                return;
            }
            var changements = traitement.appliquer(tache.cible(), resultat);
            if (changements.get("state_type").equals(0)) {
                intervalle = definition.reessai().toMillis();
            }
            long suivant = tache.prevu() + intervalle;
            long maintenant = System.currentTimeMillis();
            if (suivant <= maintenant) {
                long manques = (maintenant - suivant) / intervalle + 1;
                sautes.add(manques);
                suivant += manques * intervalle;
            }
            ligne.maj(Map.of("latency", retard / 1000.0, "next_check", suivant / 1000));
            mesures.add(new long[] {retard, resultat.dureeMs()});
            planifier(new Tache(tache.cible(), suivant, false));
        } catch (RuntimeException e) {
            // le contrôle ne doit jamais disparaître de la file
            LOG.error("Contrôle en échec : {} / {}", definition.hote(), definition.service(), e);
            planifier(new Tache(tache.cible(), System.currentTimeMillis() + intervalle, false));
        } finally {
            enVol.decrementAndGet();
        }
    }

    public Bilan bilan() {
        var retards = new ArrayList<Long>();
        long durees = 0;
        for (long[] m = mesures.poll(); m != null; m = mesures.poll()) {
            retards.add(m[0]);
            durees += m[1];
        }
        long[] tries = retards.stream().mapToLong(Long::longValue).toArray();
        Arrays.sort(tries);
        int n = tries.length;
        return new Bilan(n, sautes.sumThenReset(), perdus.sumThenReset(), enVol.get(), n == 0 ? 0 : tries[n / 2],
                n == 0 ? 0 : tries[(int) (n * 0.99)], n == 0 ? 0 : durees / n);
    }

    @Override
    public void close() throws InterruptedException {
        retours.shutdown();
        fils.forEach(Thread::interrupt);
        for (Thread fil : fils) {
            fil.join(2000);
        }
        enCours.forEach(f -> f.cancel(true));
        controles.shutdownNow();
        controles.awaitTermination(2, TimeUnit.SECONDS);
    }
}
