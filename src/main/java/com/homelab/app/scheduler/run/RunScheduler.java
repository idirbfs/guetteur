package com.homelab.app.scheduler.run;

import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainLink;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainLinkRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ErreurApplication;
import com.homelab.app.scheduler.PorteLogique;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.Optional;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Machine à états des runs pour les productions actives :
 * WAITING (dépendances) -> PENDING (prêt) -> RUNNING -> DONE_OK / DONE_KO / SKIPPED.
 */
@Service
public class RunScheduler {

    private static final Logger log = LoggerFactory.getLogger(RunScheduler.class);

    private final ProductionRepository productionRepository;
    private final RunRepository runRepository;
    private final ChainDependencyRepository dependencyRepository;

    /** Graphe des dépendances en cache (#158) ; absent (moteur construit à la main dans les tests) = lecture directe. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.scheduler.run.GrapheDesChaines graphe;
    private final Map<JobType, RunExecutor> executors;

    public RunScheduler(ProductionRepository productionRepository, RunRepository runRepository,
                        ChainDependencyRepository dependencyRepository, List<RunExecutor> executorList,
                        com.homelab.app.scheduler.SchedulerMetrics metrics,
                        com.homelab.app.scheduler.AlertService alerts,
                        com.homelab.app.scheduler.run.RunStateService runState,
                        com.homelab.app.scheduler.ClockService clock,
                        com.homelab.app.scheduler.SchedulerProperties properties) {
        this.productionRepository = productionRepository;
        this.runRepository = runRepository;
        this.dependencyRepository = dependencyRepository;
        this.runState = runState;
        this.clock = clock;
        this.properties = properties;
        this.metrics = metrics;
        this.alerts = alerts;
        this.executors = executorList.stream()
                .collect(Collectors.toMap(RunExecutor::type, Function.identity()));
    }

    /** Variables des runs ERREUR_APPLICATION (injection par champ : les constructeurs de test n'en ont pas besoin). */
    @org.springframework.beans.factory.annotation.Autowired
    private com.homelab.app.scheduler.VariableService variableService;

    /**
     * [LIENS ENTRE APPLICATIONS] Injection par champ (et non par constructeur) pour ne pas changer la signature : absent
     * (tests qui construisent le moteur à la main) = aucun lien, aucune barrière.
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ChainLinkRepository linkRepository;

    /** Fencing du lease moteur (absent dans les tests qui construisent le moteur à la main : aucune vérification). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.scheduler.LeaseService leaseService;

    /** Jetons de ressources (mutex / quotas) : absent = aucun contrôle (tests qui construisent le moteur à la main). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RessourceService ressourceService;

    /** [LIENS] Productions PENDING retenues par la barrière pendant la passe : rejouées à la passe suivante si le reste a bougé. */
    private Set<Long> bloqueesParLiens = new java.util.HashSet<>();

    // ---- Avancement ciblé (#148, spec 2026-11-22-avancement-cible-design.md) ----

    /** Productions signalées par un événement (fin de run, créneau, relance différée) : avancées avant le reste. */
    private final Set<Long> cibleesEnAttente = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Productions PENDING retenues par la barrière des liens (production -> sa chaîne) : réveillées par la fin d'une source. */
    private final Map<Long, Long> retenuesParLiens = new java.util.concurrent.ConcurrentHashMap<>();
    /** Chaînes dont une production s'est terminée depuis le dernier réveil des dépendants. */
    private final Set<Long> chainesTerminees = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Runs parents (étape SUB_CHAIN) de productions filles terminées : leur production est réveillée. */
    private final Set<Long> parentsDeFillesTerminees = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** Réveil du moteur (posé par ReveilMoteur) : appelé par les minuteurs des relances différées. */
    private volatile Runnable reveilCible;
    /** Relances différées programmées : production -> instant du réveil. */
    private final Map<Long, Instant> reveilsProgrammes = new java.util.concurrent.ConcurrentHashMap<>();
    private final java.util.concurrent.ScheduledThreadPoolExecutor minuteursDeRelance =
            new java.util.concurrent.ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, "moteur-relances");
                t.setDaemon(true);
                return t;
            });

    {
        minuteursDeRelance.setRemoveOnCancelPolicy(true);
    }

    /**
     * Voies d'avancement (#148, {@code scheduler.avancement-voies}) : K instances, chacune avec son propre état de passe, avancées
     * en parallèle par {@code Engine.avancerCiblees} sous le même verrou du moteur. Une production appartient à UNE voie
     * ({@code id mod K}) : jamais avancée par deux passes à la fois. Par défaut une seule voie (cette instance).
     */
    private volatile List<RunScheduler> voies = List.of(this);
    private volatile int numeroDeVoie;

    /** Installe les voies (appelé sur la première, qui les diffuse) ; la première est cette instance (son proxy). */
    public void definirVoies(List<RunScheduler> toutes) {
        List<RunScheduler> v = List.copyOf(toutes);
        Runnable reveil = reveilCible;
        for (int i = 0; i < v.size(); i++) {
            v.get(i).rejoindreLesVoies(v, i, reveil);
        }
    }

    /** Une voie reçoit la liste commune, son numéro et le réveil du moteur. */
    public void rejoindreLesVoies(List<RunScheduler> toutes, int numero, Runnable reveil) {
        this.voies = toutes;
        this.numeroDeVoie = numero;
        if (reveil != null) {
            this.reveilCible = reveil;
        }
    }

    /** Les voies d'avancement (une seule par défaut). */
    public List<RunScheduler> voies() {
        return voies;
    }

    private int numeroDeVoie(Long productionId) {
        int k = voies.size();
        return k == 1 ? 0 : (int) Math.floorMod(productionId, (long) k);
    }

    /** Signale des productions à avancer en priorité (après commit des transitions qui les concernent), chacune dans sa voie. */
    public void cibler(java.util.Collection<Long> productionIds) {
        List<RunScheduler> v = voies;
        if (v.size() == 1) {
            ciblerDansLaVoie(productionIds);
            return;
        }
        Map<Integer, List<Long>> parVoie = new java.util.HashMap<>();
        for (Long id : productionIds) {
            if (id != null) {
                parVoie.computeIfAbsent(numeroDeVoie(id), k -> new java.util.ArrayList<>()).add(id);
            }
        }
        parVoie.forEach((i, ids) -> v.get(i).ciblerDansLaVoie(ids));
    }

    /** Signale des productions de CETTE voie. */
    public void ciblerDansLaVoie(java.util.Collection<Long> productionIds) {
        long maintenant = System.currentTimeMillis();
        for (Long id : productionIds) {
            if (id != null) {
                cibleesEnAttente.add(id);
                DIAG_SIGNAL.put(id, maintenant);
            }
        }
        borner();
    }

    /**
     * Diagnostic des démarrages en retard (#148, temporaire) : dernier signalement et dernière entrée en passe (voie et instant)
     * de chaque production, lus par {@code MetriquesSla} quand un démarrage dépasse 2 s. Bornés (vidés au-delà de 50 000).
     */
    private static final Map<Long, Long> DIAG_SIGNAL = new java.util.concurrent.ConcurrentHashMap<>();
    private static final Map<Long, String> DIAG_ENTREE = new java.util.concurrent.ConcurrentHashMap<>();

    private static void borner() {
        if (DIAG_SIGNAL.size() > 50_000) {
            DIAG_SIGNAL.clear();
        }
        if (DIAG_ENTREE.size() > 50_000) {
            DIAG_ENTREE.clear();
        }
    }

    private static void noterEntree(java.util.Collection<Long> ids, String voie) {
        String valeur = voie + "@" + Instant.now();
        for (Long id : ids) {
            DIAG_ENTREE.put(id, valeur);
        }
        borner();
    }

    /** Diagnostic (#148) : « signalée@… entrée=voie@… » pour une production, ou vide. */
    public static String diagnostic(Long productionId) {
        if (productionId == null) {
            return "";
        }
        Long signal = DIAG_SIGNAL.get(productionId);
        return "signalée@" + (signal == null ? "jamais" : Instant.ofEpochMilli(signal)) + " entrée="
                + DIAG_ENTREE.getOrDefault(productionId, "jamais");
    }

    /** Vrai s'il reste des productions signalées à avancer (dans une voie quelconque). */
    public boolean aDesCibles() {
        for (RunScheduler v : voies) {
            if (v.aDesCiblesDansLaVoie()) {
                return true;
            }
        }
        return false;
    }

    /** Vrai s'il reste des productions signalées à avancer dans CETTE voie. */
    public boolean aDesCiblesDansLaVoie() {
        return !cibleesEnAttente.isEmpty() || !filetEnAttente.isEmpty();
    }

    /** Inscrit des productions de CETTE voie dans son filet. */
    public void ajouterAuFilet(java.util.Collection<Long> productionIds) {
        filetEnAttente.addAll(productionIds);
    }

    /** File basse priorité du filet (#148) : productions ayant du travail, avancées quand aucun événement n'attend. */
    private final Set<Long> filetEnAttente = java.util.concurrent.ConcurrentHashMap.newKeySet();

    /**
     * Mode réveil (production : {@code ReveilMoteur} actif) : la passe complète ne tient plus le verrou du moteur, ses
     * productions passent par la file du filet (#148). Faux dans les tests qui appellent {@code Engine.tick()} et attendent
     * un avancement complet synchrone.
     */
    public boolean modeReveil() {
        return reveilCible != null;
    }

    /**
     * Filet (#148) : inscrit dans la file basse priorité les productions qui ont du travail (même sélection que la passe
     * complète) et réveille le moteur, qui les avance par petites passes entre les événements, verrou rendu entre deux.
     *
     * @return nombre de productions inscrites
     */
    public int planifierLeFilet() {
        balayerLesRessources(); // fait par advanceEnChaine en mode synchrone
        return inscrireLeFilet();
    }

    /** Partie du filet qui écrit (libération des jetons de ressources) : sous le verrou du moteur. */
    public void balayerAvantLeFilet() {
        balayerLesRessources();
    }

    /**
     * Partie du filet en lecture seule (sélection des productions qui ont du travail, file, réveil) : appelée HORS du verrou du
     * moteur (#148). Elle tenait le verrou 0,1 à 0,3 s par seconde sous charge ; la file est concurrente et la passe relit
     * chaque production sous le verrou avant d'agir.
     *
     * @return nombre de productions inscrites
     */
    public int inscrireLeFilet() {
        List<Production> aFaire = avecTravail(productionRepository.chargerDues(clock.now()));
        List<RunScheduler> v = voies;
        Map<Integer, List<Long>> parVoie = new java.util.HashMap<>();
        for (Production p : aFaire) {
            parVoie.computeIfAbsent(numeroDeVoie(p.getId()), k -> new java.util.ArrayList<>()).add(p.getId());
        }
        parVoie.forEach((i, ids) -> v.get(i).ajouterAuFilet(ids));
        Runnable reveil = reveilCible;
        if (reveil != null && !aFaire.isEmpty()) {
            reveil.run();
        }
        return aFaire.size();
    }

    /** Dernière part servie au filet (System.nanoTime) : part garantie, {@code avancement-filet-delai-max-ms}. */
    private long dernierFiletNs = System.nanoTime();

    /**
     * Productions d'une passe : les signalées d'abord (une tranche au plus), sinon une petite part du filet ; le filet passe aussi
     * avec les signalées s'il n'a pas été servi depuis {@code avancement-filet-delai-max-ms}.
     */
    private Set<Long> prochainesProductions() {
        Set<Long> ids = drainerLesCibles();
        if (filetEnAttente.isEmpty()) {
            return ids;
        }
        long maintenant = System.nanoTime();
        long delaiMax = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(properties.getAvancementFiletDelaiMaxMs());
        // signalées en attente : le filet ne passe avec elles que s'il n'a pas été servi depuis le délai maximal (part garantie)
        if (!ids.isEmpty() && (delaiMax <= 0 || maintenant - dernierFiletNs < delaiMax)) {
            return ids;
        }
        dernierFiletNs = maintenant;
        int part = Math.max(1, properties.getAvancementFiletTranche());
        for (java.util.Iterator<Long> it = filetEnAttente.iterator(); it.hasNext() && ids.size() < part; ) {
            ids.add(it.next());
            it.remove();
        }
        noterEntree(ids, "filet");
        return ids;
    }

    /** Demande au réveil du moteur de traiter les productions signalées (sans effet hors mode réveil). */
    public void reveiller() {
        Runnable reveil = reveilCible;
        if (reveil != null) {
            reveil.run();
        }
    }

    /** Réveil du moteur à appeler quand un minuteur de relance échoit (ReveilMoteur). */
    public void surReveilCible(Runnable reveil) {
        this.reveilCible = reveil;
        List<RunScheduler> v = voies;
        for (int i = 1; i < v.size(); i++) {
            v.get(i).poserLeReveil(reveil);
        }
    }

    /** Réveil du moteur d'une voie (diffusé par la première). */
    public void poserLeReveil(Runnable reveil) {
        this.reveilCible = reveil;
    }

    /** Une production d'une chaîne s'est terminée : toutes les voies réévaluent leurs retenues par les liens. */
    private void signalerChaineTerminee(Long chainId) {
        for (RunScheduler v : voies) {
            v.noterChaineTerminee(chainId);
        }
    }

    /** Chaîne terminée, pour les retenues par les liens de CETTE voie. */
    public void noterChaineTerminee(Long chainId) {
        chainesTerminees.add(chainId);
    }

    @jakarta.annotation.PreDestroy
    void arreterLesMinuteurs() {
        minuteursDeRelance.shutdownNow();
    }

    /**
     * Avance seulement les productions signalées (puis, de passe en passe, celles qui ont changé), au lieu de relire toutes les
     * productions actives : une fin de run ne coûte plus la relecture de ~80 000 runs (#148).
     *
     * @return nombre de passes effectuées (0 si rien n'était signalé)
     */
    public synchronized int avancerCiblees() {
        Set<Long> ids = prochainesProductions();
        if (ids.isEmpty()) {
            return 0;
        }
        return advance(Math.max(1, properties.getMaxPassesPerTick()), ids);
    }

    private Set<Long> drainerLesCibles() {
        Set<Long> ids = new java.util.HashSet<>();
        for (java.util.Iterator<Long> it = cibleesEnAttente.iterator(); it.hasNext(); ) {
            ids.add(it.next());
            it.remove();
        }
        noterEntree(ids, "cible");
        return ids;
    }

    /** Productions dues parmi ces identifiants (IN découpé : la liste peut être longue). */
    private List<Production> chargerDuesParIds(Set<Long> ids, Instant now) {
        if (ids.isEmpty()) {
            return List.of();
        }
        List<Long> liste = new java.util.ArrayList<>(ids);
        List<Production> resultat = new java.util.ArrayList<>();
        for (int i = 0; i < liste.size(); i += 5000) {
            resultat.addAll(productionRepository.chargerDuesParIds(liste.subList(i, Math.min(liste.size(), i + 5000)), now));
        }
        return resultat;
    }

    /**
     * Dépendants à réveiller après la fin de productions : productions retenues par la barrière des liens (l'une d'elles
     * attendait peut-être celle-ci) et productions des runs parents de sous-chaînes filles terminées.
     */
    private Set<Long> dependantsAReveiller() {
        Set<Long> reveils = new java.util.HashSet<>();
        List<Long> terminees = new java.util.ArrayList<>();
        for (java.util.Iterator<Long> it = chainesTerminees.iterator(); it.hasNext(); ) {
            terminees.add(it.next());
            it.remove();
        }
        if (!terminees.isEmpty() && !retenuesParLiens.isEmpty() && linkRepository != null) {
            // seules les retenues dont la chaîne a un lien entrant depuis une chaîne terminée (avant : toutes, à chaque fin)
            Set<Long> aval = new java.util.HashSet<>();
            for (ChainLink l : linkRepository.findByFromChainIdIn(terminees)) {
                aval.add(l.getToChainId());
            }
            retenuesParLiens.forEach((production, chaine) -> {
                if (aval.contains(chaine)) {
                    reveils.add(production);
                }
            });
        }
        List<Long> parents = new java.util.ArrayList<>();
        for (java.util.Iterator<Long> it = parentsDeFillesTerminees.iterator(); it.hasNext(); ) {
            parents.add(it.next());
            it.remove();
        }
        if (!parents.isEmpty()) {
            for (Object[] ligne : runRepository.productionsDesRuns(parents)) {
                reveils.add((Long) ligne[1]);
            }
        }
        return reveils;
    }

    /** Programme l'avancement de la production à l'échéance d'une relance différée (minuteur en mémoire, filet : la passe complète). */
    private void programmerLaRelance(Long productionId, Instant quand) {
        Runnable reveil = reveilCible;
        if (reveil == null || quand == null) {
            return;
        }
        Instant deja = reveilsProgrammes.get(productionId);
        if (deja != null && !deja.isAfter(quand)) {
            return; // un réveil au plus tard à cet instant est déjà programmé
        }
        reveilsProgrammes.put(productionId, quand);
        long dansMs = Math.max(0, java.time.Duration.between(clock.now(), quand).toMillis()) + 5;
        try {
            minuteursDeRelance.schedule(() -> {
                reveilsProgrammes.remove(productionId, quand);
                cibler(List.of(productionId));
                reveil.run();
            }, dansMs, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (java.util.concurrent.RejectedExecutionException e) {
            reveilsProgrammes.remove(productionId, quand); // arrêt en cours : la passe complète reprendra
        }
    }

    private final com.homelab.app.scheduler.run.RunStateService runState;
    private final com.homelab.app.scheduler.ClockService clock;
    private final com.homelab.app.scheduler.SchedulerProperties properties;
    private final com.homelab.app.scheduler.SchedulerMetrics metrics;
    private final com.homelab.app.scheduler.AlertService alerts;

    /**
     * Avance les productions actives d'un cran. Synchronisé (sans transaction englobante :
     * chaque transition CAS de RunStateService commite immédiatement en REQUIRES_NEW avant
     * le lancement des threads asynchrones des exécuteurs).
     */
    public synchronized void advance() {
        advance(1);
    }

    /**
     * Avancement « en chaîne » : rejoue l'avancement tant qu'au moins un run a changé d'état (au plus
     * {@code scheduler.max-passes-per-tick} passes). Un run prêt est ainsi lancé dans le même tick, et un prérequis
     * terminé débloque ses dépendants sans attendre le tick suivant. Chaque passe relit les runs en base ; les
     * transitions restent des CAS, une par run et par passe.
     *
     * @return nombre de passes effectuées (la dernière n'a rien changé, sauf si la borne est atteinte)
     */
    public synchronized int advanceEnChaine() {
        balayerLesRessources();
        return advance(Math.max(1, properties.getMaxPassesPerTick()));
    }

    /**
     * Rend les jetons des runs qui ne sont plus actifs (fin, abandon opérateur, crash) ou dont la réservation est périmée,
     * avant de lancer : une ressource libérée sert dès cet avancement. Ne doit jamais interrompre l'avancement.
     */
    private void balayerLesRessources() {
        if (ressourceService == null) {
            return;
        }
        try {
            ressourceService.balayer();
        } catch (Exception e) {
            log.warn("Balayage des ressources en échec", e);
        }
    }

    /** Places restantes pour lancer des runs K8S_JOB pendant la passe en cours (limite scheduler.k8s.max-concurrent). */
    private int placesK8s;
    /**
     * Faux au début de chaque passe : les places ne sont relues en base qu'au premier run K8S_JOB rencontré (#148). Avant, chaque
     * passe relisait le compte (22 ms, parcours de la table job) même sans aucun run K8S : plusieurs fois par seconde en mode réveil.
     */
    private boolean placesK8sConnues;
    private final Object verrouK8s = new Object();

    private boolean placesK8sEpuisees() {
        return voies.size() == 1 ? k8sEpuisees() : voies.get(0).k8sEpuisees();
    }

    private boolean prendrePlaceK8s() {
        return voies.size() == 1 ? k8sPrendre() : voies.get(0).k8sPrendre();
    }

    /** Places K8S (compteur de la première voie, partagé par toutes) : limite atteinte ? */
    public boolean k8sEpuisees() {
        synchronized (verrouK8s) {
            lirePlacesK8sSiBesoin();
            return placesK8s <= 0;
        }
    }

    /** Prend une place K8S (vrai) ou signale que la limite est atteinte (faux) ; les fils de démarrage la partagent. */
    public boolean k8sPrendre() {
        synchronized (verrouK8s) {
            lirePlacesK8sSiBesoin();
            if (placesK8s <= 0) {
                return false;
            }
            placesK8s--;
            return true;
        }
    }

    /** Appelé sous {@code verrouK8s}. */
    private void lirePlacesK8sSiBesoin() {
        if (placesK8sConnues) {
            return;
        }
        long enCours = runRepository.compter(RunStatus.RUNNING, JobType.K8S_JOB);
        placesK8s = (int) Math.max(0, properties.getK8s().getMaxConcurrent() - enCours);
        placesK8sConnues = true;
    }

    /** Vrai pendant qu'un avancement tourne sur ce thread : ses propres transitions ne réveillent pas le moteur (il rejoue ses passes). */
    private static final ThreadLocal<Boolean> EN_AVANCEMENT = ThreadLocal.withInitial(() -> false);

    public static boolean enAvancement() {
        return EN_AVANCEMENT.get();
    }

    /**
     * Runs passés à un état terminal PAR un avancement (mode réveil, #148) : leur production est relue. Partagé entre les voies
     * (l'écouteur est celui du bean) : chaque voie reprend les runs qu'elle a lus ; les autres sont oubliés après 60 s.
     */
    private static final Map<Long, Long> TERMINES_EN_AVANCEMENT = new java.util.concurrent.ConcurrentHashMap<>();
    /** Production de chaque run lu pendant l'avancement en cours (pour rattacher {@link #TERMINES_EN_AVANCEMENT}). */
    private final Map<Long, Long> productionDuRun = new java.util.concurrent.ConcurrentHashMap<>();

    /**
     * Un run vient d'être conclu par l'avancement lui-même (après commit de sa transition) : sa production sera relue à la passe
     * suivante (une porte, un saut ou une erreur d'application peut débloquer la suite). Les transitions hors avancement sont
     * pour {@code ReveilMoteur}. Sans effet hors mode réveil.
     */
    @org.springframework.transaction.event.TransactionalEventListener(
            phase = org.springframework.transaction.event.TransactionPhase.AFTER_COMMIT, fallbackExecution = true)
    public void surTransitionTerminale(com.homelab.app.scheduler.AvancementDemande evenement) {
        if (enAvancement() && evenement.runId() != null && modeReveil()) {
            TERMINES_EN_AVANCEMENT.put(evenement.runId(), System.nanoTime()); // partagé : la voie du run le reprend
        }
    }

    /** Mesures d'un avancement (durées par phase en ns, compteurs) : détaillées dans l'avertissement « Avancement long ». */
    private static final class Chrono {
        long selection;
        long lecture;
        long poll;
        long dependances;
        final java.util.concurrent.atomic.LongAdder traitement = new java.util.concurrent.atomic.LongAdder();
        final java.util.concurrent.atomic.LongAdder reconciliation = new java.util.concurrent.atomic.LongAdder();
        int productions;
        final java.util.concurrent.atomic.LongAdder lancements = new java.util.concurrent.atomic.LongAdder();
        int ignorees;

        static long ms(long ns) {
            return ns / 1_000_000;
        }
    }

    private Chrono chrono = new Chrono();

    private int advance(int maxPasses) {
        return advance(maxPasses, null);
    }

    /** {@code initiale} non nulle : avancement ciblé sur ces productions (puis celles qui changent). */
    private int advance(int maxPasses, Set<Long> initiale) {
        boolean dejaEnAvancement = EN_AVANCEMENT.get();
        EN_AVANCEMENT.set(true);
        long debut = System.nanoTime();
        int passes = 0;
        chrono = new Chrono();
        try {
            passes = avancer(maxPasses, initiale);
            return passes;
        } finally {
            EN_AVANCEMENT.set(dejaEnAvancement);
            if (!dejaEnAvancement) {
                productionDuRun.clear();
            }
            long ms = (System.nanoTime() - debut) / 1_000_000;
            if (ms > 2000) {
                // un avancement long retarde la détection des fins : à surveiller
                Chrono c = chrono;
                log.warn("Avancement long : {} passes en {} ms (sélection {} ms, lecture {} ms, poll {} ms, dépendances {} ms, "
                                + "runs {} ms dont {} lancements, réconciliation {} ms ; {} productions traitées, {} sans travail ignorées)",
                        passes, ms, Chrono.ms(c.selection), Chrono.ms(c.lecture), Chrono.ms(c.poll), Chrono.ms(c.dependances),
                        Chrono.ms(c.traitement.sum()), c.lancements.sum(), Chrono.ms(c.reconciliation.sum()), c.productions, c.ignorees);
            }
        }
    }

    /**
     * Passes d'avancement. La première ne retient que les productions qui ont du travail ; les suivantes reprennent seulement
     * celles dont un run a changé à la passe précédente (les autres n'ont aucune raison d'avoir bougé : leurs fins arrivent
     * par événement et réveillent un nouvel avancement).
     */
    private int avancer(int maxPasses, Set<Long> initiale) {
        int passes = 0;
        Set<Long> aSurveiller = initiale;
        long limite = System.nanoTime() + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(properties.getAvancementCibleBudgetMs());
        while (passes < maxPasses) {
            if (passes > 0 && properties.getAvancementCibleBudgetMs() > 0 && System.nanoTime() > limite) {
                // budget épuisé (avancement ciblé ou passes suivantes d'une passe complète, qui absorbent les productions signalées
                // en continu) : le reste repart en file et le verrou est rendu, le réveil du moteur reprend aussitôt
                cibler(aSurveiller);
                Runnable reveil = reveilCible;
                if (reveil != null) {
                    reveil.run(); // créneaux ou tick : le réveil du moteur reprendra le reste dès le verrou rendu
                }
                break;
            }
            passes++;
            if (leaseService != null) {
                leaseService.verifierFencing(); // lease repris par l'autre réplique : LeasePerdu arrête l'avancement
            }
            calculerPlacesK8s();
            long t = System.nanoTime();
            Instant maintenant = clock.now();
            // garde de démarrage : une production anticipée (créée avant l'instant de son créneau) n'est pas lue, donc aucun de ses
            // runs (tête, aval, porte, sous-chaîne) ne peut quitter WAITING avant l'heure ; c'est l'unique chemin d'avancement
            List<Production> aTraiter;
            if (aSurveiller == null) {
                aTraiter = avecTravail(productionRepository.chargerDues(maintenant));
            } else {
                // passes suivantes et avancement ciblé (#148) : seules les productions à surveiller sont lues, plus les signalées
                Set<Long> ids = new java.util.HashSet<>(aSurveiller);
                noterEntree(aSurveiller, "surveillee");
                ids.addAll(drainerLesCibles());
                ids = auPlusUneTranche(ids);
                aTraiter = chargerDuesParIds(ids, maintenant);
                if (!retenuesParLiens.isEmpty()) {
                    Set<Long> lues = aTraiter.stream().map(Production::getId).collect(Collectors.toSet());
                    ids.stream().filter(id -> !lues.contains(id)).forEach(retenuesParLiens::remove); // plus dues : oubliées
                }
            }
            chrono.selection += System.nanoTime() - t;
            if (aTraiter.isEmpty()) {
                break;
            }
            bloqueesParLiens = new java.util.HashSet<>();
            // seule la première passe d'une passe complète est découpée (laisser passer les événements) ; un avancement ciblé
            // (créneau groupé : des centaines de productions à la fois) part en une fois, sans les coûts fixes de chaque tranche
            Set<Long> changees = new java.util.HashSet<>(aSurveiller == null
                    ? avancerParTranches(aTraiter, maintenant) : avancerLesProductions(aTraiter));
            Set<Long> reveils = dependantsAReveiller();
            if (modeReveil()) {
                changees = aRelire(changees, aTraiter);
            }
            if (changees.isEmpty() && reveils.isEmpty()) {
                break;
            }
            aSurveiller = changees;
            // [LIENS] une production qui attend un prédécesseur est réévaluée à la passe suivante : le prédécesseur
            // vient peut-être de se terminer dans celle-ci (sinon la dépendante attendrait le tick suivant)
            if (!modeReveil()) {
                aSurveiller.addAll(bloqueesParLiens); // mode réveil : réveillées seulement par la fin d'une de leurs sources
            }
            for (Long id : reveils) {
                if (numeroDeVoie(id) == numeroDeVoie) {
                    aSurveiller.add(id);
                } else {
                    cibler(List.of(id)); // dépendant d'une autre voie : signalé dans la sienne
                    reveiller();
                }
            }
        }
        return passes;
    }

    /**
     * Mode réveil (#148) : parmi les productions modifiées par la passe, ne relit à la suivante que celles qui peuvent encore
     * avancer sans nouvel événement. Une production dont les runs viennent seulement d'être lancés (RUNNING) n'a rien à faire
     * avant leur fin, qui la signalera ; la relire doublait le coût de chaque fin de run (~53 runs relus). Restent relues : un
     * run conclu dans la passe (porte, saut, erreur d'application, propagation d'échec), une production qui démarrait
     * (PENDING au début de la passe), un run resté PENDING (place, ressource, K8S : chemin unitaire à la passe suivante).
     */
    private Set<Long> aRelire(Set<Long> changees, List<Production> lues) {
        Set<Long> terminees = new java.util.HashSet<>();
        long perime = System.nanoTime() - java.util.concurrent.TimeUnit.SECONDS.toNanos(60);
        for (java.util.Iterator<Map.Entry<Long, Long>> it = TERMINES_EN_AVANCEMENT.entrySet().iterator(); it.hasNext(); ) {
            Map.Entry<Long, Long> e = it.next();
            Long production = productionDuRun.get(e.getKey());
            if (production != null) {
                terminees.add(production); // run lu par CETTE voie
                it.remove();
            } else if (e.getValue() < perime) {
                it.remove(); // run d'aucune voie en cours (avancement terminé) : oublié
            }
        }
        // un run conclu par le poll pendant la passe est écrit en lot en fin de passe, sans marquer sa production « changée » ni
        // réveiller le moteur (transition de l'avancement lui-même) : sa production est relue quoi qu'il arrive, sinon son
        // successeur attendait la fin suivante de la production ou le filet (2 à 45 s sous charge)
        Set<Long> retenues = new java.util.HashSet<>(terminees);
        if (changees.isEmpty()) {
            return retenues;
        }
        Set<Long> aVerifier = new java.util.HashSet<>();
        Set<Long> demarrees = lues.stream().filter(p -> p.getStatus() == ProductionStatus.PENDING)
                .map(Production::getId).collect(Collectors.toSet());
        for (Long id : changees) {
            if (terminees.contains(id) || demarrees.contains(id)) {
                retenues.add(id);
            } else {
                aVerifier.add(id);
            }
        }
        if (!aVerifier.isEmpty()) {
            retenues.addAll(runRepository.productionsAvecRunPending(aVerifier));
        }
        return retenues;
    }

    /**
     * Une passe ciblée traite au plus une tranche de productions (#148) : le reste repart en file et le réveil du moteur
     * le reprend après avoir rendu le verrou (une passe de 2 403 productions signalées l'a tenu 18,8 s). Les plus anciennes
     * (plus petits identifiants) d'abord.
     */
    private Set<Long> auPlusUneTranche(Set<Long> ids) {
        int tranche = properties.getAvancementTranche();
        if (tranche <= 0 || ids.size() <= tranche) {
            return ids;
        }
        List<Long> tries = ids.stream().sorted().toList();
        cibler(tries.subList(tranche, tries.size()));
        Runnable reveil = reveilCible;
        if (reveil != null) {
            reveil.run();
        }
        return new java.util.HashSet<>(tries.subList(0, tranche));
    }

    /**
     * Passe découpée en tranches (#148) : entre deux tranches, les productions signalées par un événement passent d'abord.
     * Un run prêt n'attend plus la fin d'une passe complète (~1 500 productions), au plus celle d'une tranche.
     */
    private Set<Long> avancerParTranches(List<Production> productions, Instant maintenant) {
        int tranche = properties.getAvancementTranche();
        if (tranche <= 0 || productions.size() <= tranche) {
            return avancerLesProductions(productions);
        }
        Set<Long> changees = new java.util.HashSet<>();
        for (int i = 0; i < productions.size(); i += tranche) {
            changees.addAll(avancerLesProductions(productions.subList(i, Math.min(productions.size(), i + tranche))));
            if (i + tranche < productions.size() && !cibleesEnAttente.isEmpty()) {
                List<Production> signalees = chargerDuesParIds(drainerLesCibles(), clock.now());
                if (!signalees.isEmpty()) {
                    changees.addAll(avancerLesProductions(signalees));
                }
            }
        }
        return changees;
    }

    /** Types de job dont les runs RUNNING doivent être interrogés à chaque avancement (K8S_JOB, SUB_CHAIN, FILE_WATCH). */
    private Set<JobType> typesSondes() {
        return executors.values().stream().filter(RunExecutor::sondeParPoll).map(RunExecutor::type).collect(Collectors.toSet());
    }

    /**
     * Productions qui ont quelque chose à faire : une production PENDING (démarrage), un run WAITING (dépendances) ou PENDING
     * (lancement, retry), un run RUNNING d'un type interrogé par poll, ou aucun run actif (clôture de la production).
     * Une seule requête groupée ; une production dont tous les runs actifs sont des SHELL / HTTP / SSH… en cours n'est pas lue.
     */
    private List<Production> avecTravail(List<Production> actives) {
        if (actives.isEmpty()) {
            return actives;
        }
        Set<JobType> sondes = typesSondes();
        Map<Long, Boolean> travail = new java.util.HashMap<>();
        Map<Long, Boolean> actifs = new java.util.HashMap<>();
        for (Object[] ligne : runRepository.statutsParProduction(List.of(ProductionStatus.PENDING, ProductionStatus.RUNNING), clock.now())) {
            Long id = (Long) ligne[0];
            RunStatus statut = (RunStatus) ligne[1];
            JobType type = (JobType) ligne[2];
            boolean actif = statut == RunStatus.WAITING || statut == RunStatus.PENDING || statut == RunStatus.RUNNING
                    || statut == RunStatus.HELD;
            actifs.merge(id, actif, Boolean::logicalOr);
            if (statut == RunStatus.WAITING || statut == RunStatus.PENDING || (statut == RunStatus.RUNNING && sondes.contains(type))) {
                travail.put(id, true);
            }
        }
        List<Production> retenues = new java.util.ArrayList<>();
        for (Production p : actives) {
            boolean aTravail = p.getStatus() == ProductionStatus.PENDING
                    || Boolean.TRUE.equals(travail.get(p.getId()))
                    || !Boolean.TRUE.equals(actifs.get(p.getId()));
            if (aTravail) {
                retenues.add(p);
            } else {
                chrono.ignorees++;
            }
        }
        return retenues;
    }

    /**
     * Début de passe : places libres = limite - runs K8S_JOB déjà RUNNING, relus en base au premier besoin (valable aussi après un
     * redémarrage ou avec 2 instances).
     */
    private void calculerPlacesK8s() {
        if (voies.size() == 1) {
            k8sNouvellePasse();
        } else {
            voies.get(0).k8sNouvellePasse(); // compteur partagé par les voies (une relecture en base au premier besoin)
        }
    }

    /** Début d'une passe : places K8S à relire au premier besoin (compteur de la première voie). */
    public void k8sNouvellePasse() {
        synchronized (verrouK8s) {
            if (!executors.containsKey(JobType.K8S_JOB)) {
                placesK8s = Integer.MAX_VALUE;
                placesK8sConnues = true;
            } else {
                placesK8sConnues = false; // relues au premier run K8S_JOB de la passe
            }
        }
    }

    /** Vrai s'il existe au moins une production à faire avancer (le tick rapide ne tourne que dans ce cas). */
    public boolean hasActiveProductions() {
        // une production anticipée qui attend son créneau n'est pas « active » : pas de tick rapide en boucle pendant l'attente
        return !productionRepository.idsDues(clock.now(), org.springframework.data.domain.PageRequest.of(0, 1)).isEmpty();
    }

    /**
     * À appeler depuis une méthode {@code @Transactional} qui vient de modifier des runs : les CAS de
     * {@link RunStateService} s'exécutent en REQUIRES_NEW et ne voient pas les modifications non
     * commitées de la transaction englobante (ils ne trouvent aucune ligne et ne font rien, l'effet
     * n'arrive alors qu'au tick suivant). L'avancement est donc différé après le commit.
     * Sans transaction active, il s'exécute immédiatement.
     */
    public void advanceAfterCommit() {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            advanceEnChaine();
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    advanceEnChaine();
                } catch (Exception e) {
                    log.error("Echec de l'avancement après commit", e);
                }
            }
        });
    }

    /**
     * Fait avancer ces productions d'un cran : leurs runs et leurs dépendances sont lus en une requête chacun pour toutes, et l'état des
     * exécutions en cours en un appel par type (un seul {@code list} Kubernetes pour tous les runs K8S).
     *
     * @return identifiants des productions dont au moins un run a changé d'état
     */
    private Set<Long> avancerLesProductions(List<Production> productions) {
        Instant now = Instant.now();
        Set<Long> changees = new java.util.HashSet<>();
        productions = appliquerLaBarriereDesLiens(productions, changees);
        chrono.productions += productions.size();

        long t = System.nanoTime();
        Map<Long, List<Run>> runsParProduction = new java.util.HashMap<>();
        boolean suivre = modeReveil();
        for (Run r : lireLesRuns(productions.stream().map(Production::getId).toList())) {
            runsParProduction.computeIfAbsent(r.getProduction().getId(), k -> new java.util.ArrayList<>()).add(r);
            if (suivre) {
                productionDuRun.put(r.getId(), r.getProduction().getId());
            }
            if (r.getStatus() == RunStatus.PENDING && r.getNextAttemptAt() != null && r.getNextAttemptAt().isAfter(now)) {
                programmerLaRelance(r.getProduction().getId(), r.getNextAttemptAt()); // relance différée : réveil à l'échéance (#148)
            }
        }
        chrono.lecture += System.nanoTime() - t;
        productions = trierParPriorite(productions, runsParProduction);

        t = System.nanoTime();
        Set<Long> chainesAvecAttente = new java.util.HashSet<>();
        for (Production p : productions) {
            if (runsParProduction.getOrDefault(p.getId(), List.of()).stream()
                    .anyMatch(r -> r.getStatus() == RunStatus.WAITING && r.getChainStep() != null)) {
                chainesAvecAttente.add(p.getChain().getId());
            }
        }
        Map<Long, Map<Long, List<DependanceLegere>>> dependances = new java.util.HashMap<>();
        if (!chainesAvecAttente.isEmpty()) {
            for (DependanceLegere d : (graphe != null ? graphe.dependancesDesChaines(chainesAvecAttente) : dependencyRepository.dependancesLegeresDesChaines(chainesAvecAttente))) {
                dependances.computeIfAbsent(d.chaineId(), k -> new java.util.HashMap<>())
                        .computeIfAbsent(d.etapeId(), k -> new java.util.ArrayList<>()).add(d);
            }
        }
        chrono.dependances += System.nanoTime() - t;

        // lecture groupée de l'état des exécutions en cours de TOUTES les productions (un appel par type)
        t = System.nanoTime();
        Map<JobType, List<Run>> enCours = runsParProduction.values().stream().flatMap(List::stream)
                .filter(r -> r.getStatus() == RunStatus.RUNNING)
                .collect(Collectors.groupingBy(r -> r.getJob().getType()));
        enCours.forEach((type, liste) -> {
            RunExecutor executor = executors.get(type);
            if (executor != null && executor.sondeParPoll()) {
                try {
                    executor.preparerPoll(liste);
                } catch (Exception e) {
                    log.warn("Lecture groupée impossible pour le type {} (lecture run par run)", type, e);
                }
            }
        });
        chrono.poll += System.nanoTime() - t;
        Map<Long, ContextePasse> contextes = new java.util.HashMap<>();
        for (Production production : productions) {
            contextes.put(production.getId(), contexteDeLaPasse(runsParProduction.getOrDefault(production.getId(), List.of()),
                    dependances.getOrDefault(production.getChain().getId(), Map.of())));
        }
        preDemarresPasse = new java.util.concurrent.ConcurrentHashMap<>();
        productionsADemarrer = java.util.concurrent.ConcurrentHashMap.newKeySet();
        promusParLot = java.util.concurrent.ConcurrentHashMap.newKeySet();
        // succès conclus pendant la passe (poll) : écrits par lots au lieu d'un commit chacun (#147)
        CollecteurFins fins = new CollecteurFins(runState, properties.getDemarrageLot());
        try {
            preparerLesLots(productions, runsParProduction, contextes, changees);
            // les productions à priorité (ordre de lancement et d'acquisition des ressources) restent en séquence, en tête ;
            // les autres sont traitées en parallèle : chaque production ne touche que ses propres runs
            List<Production> sequence = new java.util.ArrayList<>();
            List<Production> parallele = new java.util.ArrayList<>();
            for (Production production : productions) {
                (aUnePriorite(runsParProduction.getOrDefault(production.getId(), List.of())) ? sequence : parallele).add(production);
            }
            for (Production production : sequence) {
                fins.pourLeFil(() -> avancerUneProduction(production, runsParProduction, contextes, now, changees));
            }
            // les productions qui ont un run démarré par lot sont avancées d'abord : leur exécution part avant le reste de la passe
            Set<Long> avecPreDemarre = new java.util.HashSet<>();
            preDemarresPasse.values().forEach(r -> avecPreDemarre.add(r.getProduction().getId()));
            List<Runnable> taches = new java.util.ArrayList<>();
            for (Production production : parallele) {
                if (avecPreDemarre.contains(production.getId())) {
                    taches.add(() -> fins.pourLeFil(() -> avancerUneProduction(production, runsParProduction, contextes, now, changees)));
                }
            }
            for (Production production : parallele) {
                if (!avecPreDemarre.contains(production.getId())) {
                    taches.add(() -> fins.pourLeFil(() -> avancerUneProduction(production, runsParProduction, contextes, now, changees)));
                }
            }
            enParallele(taches);
            fins.vider();
            abandonnerLesPreDemarresRestants();
            demarrerLesProductions();
        } finally {
            fins.vider(); // après une erreur de la passe, les succès déjà conclus partent quand même
            productionsADemarrer = null;
            preDemarresPasse.clear();
            enCours.keySet().forEach(type -> {
                RunExecutor executor = executors.get(type);
                if (executor != null && executor.sondeParPoll()) {
                    executor.terminerPoll();
                }
            });
        }
        return changees;
    }

    // ---- Lots et parallélisme d'une passe ----

    /** Runs démarrés par lot (CAS PENDING -> RUNNING commité) mais pas encore lancés, de la passe en cours. */
    private volatile Map<Long, Run> preDemarresPasse = new java.util.concurrent.ConcurrentHashMap<>();
    /** Productions PENDING à passer RUNNING par lot à la fin de la passe ; null hors passe (transition immédiate). */
    private volatile Set<Long> productionsADemarrer;
    /** Runs passés WAITING -> PENDING par lot pendant la passe en cours. */
    private volatile Set<Long> promusParLot = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private boolean aUnePriorite(List<Run> runs) {
        for (Run r : runs) {
            if ((r.getStatus() == RunStatus.WAITING || r.getStatus() == RunStatus.PENDING) && priorite(r) != 0) {
                return true;
            }
        }
        return false;
    }

    /** Exécute les tâches sur le pool de démarrage et les attend toutes ; en séquence sans pool ou pour une seule tâche. */
    /** Productions lues par sous-requête dans {@link #lireLesRuns}. */
    private static final int LECTURE_PAR_REQUETE = 100;
    /** Sous-requêtes de lecture simultanées au plus. */
    private static final int LECTURES_CONCURRENTES = 4;

    /**
     * Runs de ces productions (avec job, étape, production, chaîne), lus en sous-requêtes concurrentes au-delà de
     * {@value #LECTURE_PAR_REQUETE} productions (#148) : la lecture et l'hydratation des entités d'un créneau groupé (~700
     * productions, ~35 000 runs) prenait 1 s en série. Chaque sous-requête a son propre contexte de persistance (hors
     * transaction) ; ordre global par id de run conservé.
     */
    /** Lecture allégée (#148) ; sans le lecteur (construction à la main dans les tests), la requête jointe d'origine. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LecteurDesRuns lecteurDesRuns;

    private List<Run> lireUnMorceau(java.util.Collection<Long> productionIds) {
        return lecteurDesRuns != null ? lecteurDesRuns.lire(productionIds) : runRepository.chargerDesProductions(productionIds);
    }

    private List<Run> lireLesRuns(List<Long> productionIds) {
        java.util.concurrent.ExecutorService pool = pools != null ? pools.demarrage() : null;
        if (pool == null || productionIds.size() <= LECTURE_PAR_REQUETE) {
            return lireUnMorceau(productionIds);
        }
        // au plus LECTURES_CONCURRENTES sous-requêtes à la fois (mémoire partagée de PostgreSQL, connexions)
        java.util.concurrent.Semaphore places = new java.util.concurrent.Semaphore(LECTURES_CONCURRENTES);
        List<java.util.concurrent.Future<List<Run>>> parts = new java.util.ArrayList<>();
        for (int i = 0; i < productionIds.size(); i += LECTURE_PAR_REQUETE) {
            List<Long> morceau = productionIds.subList(i, Math.min(productionIds.size(), i + LECTURE_PAR_REQUETE));
            parts.add(pool.submit(() -> {
                places.acquireUninterruptibly();
                try {
                    return lireUnMorceau(morceau);
                } finally {
                    places.release();
                }
            }));
        }
        List<Run> runs = new java.util.ArrayList<>();
        for (java.util.concurrent.Future<List<Run>> f : parts) {
            try {
                runs.addAll(f.get());
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Lecture des runs interrompue", e);
            } catch (java.util.concurrent.ExecutionException e) {
                throw new IllegalStateException("Lecture des runs en échec", e.getCause());
            }
        }
        runs.sort(java.util.Comparator.comparing(Run::getId));
        return runs;
    }

    private void enParallele(List<Runnable> taches) {
        java.util.concurrent.ExecutorService pool = pools != null ? pools.demarrage() : null;
        if (pool == null || taches.size() < 2) {
            taches.forEach(Runnable::run);
            return;
        }
        List<java.util.concurrent.Future<?>> futurs = new java.util.ArrayList<>();
        for (Runnable t : taches) {
            futurs.add(pool.submit(() -> {
                boolean avant = EN_AVANCEMENT.get();
                EN_AVANCEMENT.set(true); // leurs transitions ne réveillent pas le moteur : la passe les voit
                try {
                    t.run();
                } finally {
                    EN_AVANCEMENT.set(avant);
                }
            }));
        }
        // une interruption (arrêt) n'abrège jamais l'attente : les tâches déjà soumises vont à leur terme, sinon l'appelant
        // verrait comme « jamais lancés » des pré-démarrés encore en cours de lancement (double lancement possible)
        boolean interrompu = false;
        for (java.util.concurrent.Future<?> f : futurs) {
            while (true) {
                try {
                    f.get();
                    break;
                } catch (InterruptedException e) {
                    interrompu = true;
                } catch (java.util.concurrent.ExecutionException e) {
                    log.error("Tâche d'avancement en échec", e.getCause());
                    break;
                }
            }
        }
        if (interrompu) {
            Thread.currentThread().interrupt();
        }
    }

    private static <T> List<List<T>> par(List<T> liste, int taille) {
        List<List<T>> lots = new java.util.ArrayList<>();
        for (int i = 0; i < liste.size(); i += taille) {
            lots.add(liste.subList(i, Math.min(liste.size(), i + taille)));
        }
        return lots;
    }

    /**
     * Pour chaque job des runs candidats au démarrage par lot (PENDING ou promus dans la passe) : vrai s'il consomme une
     * ressource. Une requête groupée par passe (#148) ; le profil sous charge montrait une requête {@code existsByJobId} par
     * job lancé (12 % du fil du moteur). Sans service de ressources : vide.
     */
    private Map<Long, Boolean> consommateursDeRessources(List<Production> productions, Map<Long, List<Run>> runsParProduction) {
        Map<Long, Boolean> avecRessources = new java.util.HashMap<>();
        if (ressourceService == null) {
            return avecRessources;
        }
        Set<Long> jobs = new java.util.HashSet<>();
        for (Production p : productions) {
            for (Run run : runsParProduction.getOrDefault(p.getId(), List.of())) {
                if (run.getStatus() == RunStatus.PENDING || promusParLot.contains(run.getId())) {
                    jobs.add(run.getJob().getId());
                }
            }
        }
        if (jobs.isEmpty()) {
            return avecRessources;
        }
        Set<Long> consommateurs = ressourceService.consommateurs(jobs);
        for (Long job : jobs) {
            avecRessources.put(job, consommateurs.contains(job));
        }
        return avecRessources;
    }

    /** Types dont le run suit le chemin ordinaire (hors porte, erreur applicative, K8S, remise externe) : éligibles aux lots. */
    private boolean demarrableParLot(Run run, Instant now, Map<Long, Boolean> avecRessources) {
        JobType type = run.getJob().getType();
        if (type == JobType.GATE || type == JobType.ERREUR_APPLICATION || type == JobType.K8S_JOB) {
            return false;
        }
        RunExecutor executor = executors.get(type);
        if (executor == null || executor.remiseExterne() || !executor.demarrageParLot()) {
            return false;
        }
        if (run.getNextAttemptAt() != null && now.isBefore(run.getNextAttemptAt())) {
            return false;
        }
        if (ressourceService == null) {
            return true;
        }
        return !avecRessources.computeIfAbsent(run.getJob().getId(), ressourceService::consomme);
    }

    /**
     * Regroupe les transitions de démarrage de la passe : WAITING -> PENDING des runs prêts (sans dépendance en attente), puis
     * PENDING -> RUNNING des runs ordinaires, par lots de {@code scheduler.demarrage-lot} en UNE transaction chacun (un fsync par
     * lot au lieu d'un par run), lots exécutés en parallèle. Les CAS restent conditionnels et commités AVANT tout lancement ; un
     * run déjà pris est ignoré. Les runs passés RUNNING sont lancés ensuite par {@link #lancerPreDemarre}. Le reste (portes,
     * K8S, ressources, retries différés, agents) suit le chemin unitaire de {@link #processRun}.
     */
    private void preparerLesLots(List<Production> productions, Map<Long, List<Run>> runsParProduction,
                                 Map<Long, ContextePasse> contextes, Set<Long> changees) {
        int lot = Math.max(1, properties.getDemarrageLot());
        Instant now = Instant.now();
        // A : WAITING -> PENDING
        List<Run> pretes = new java.util.ArrayList<>();
        for (Production p : productions) {
            ContextePasse contexte = contextes.get(p.getId());
            for (Run run : runsParProduction.getOrDefault(p.getId(), List.of())) {
                if (run.getStatus() == RunStatus.WAITING && run.getJob().getType() != JobType.GATE
                        && run.getJob().getType() != JobType.ERREUR_APPLICATION
                        && evaluateDependencies(run, contexte) == DependencyOutcome.SATISFIED) {
                    pretes.add(run);
                }
            }
        }
        List<Runnable> taches = new java.util.ArrayList<>();
        for (List<Run> morceau : par(pretes, lot)) {
            taches.add(() -> {
                try {
                    Set<Long> ok = runState.casRunLot(morceau.stream().map(Run::getId).toList(), RunStatus.WAITING, RunStatus.PENDING);
                    for (Run r : morceau) {
                        if (ok.contains(r.getId())) {
                            // statut en mémoire inchangé (WAITING) ; le lot B ci-dessous les reprend dans la même passe
                            promusParLot.add(r.getId());
                            synchronized (changees) {
                                changees.add(r.getProduction().getId());
                            }
                        }
                    }
                } catch (com.homelab.app.scheduler.LeasePerdu e) {
                    log.debug("Lot WAITING -> PENDING refusé : {}", e.getMessage());
                } catch (Exception e) {
                    log.error("Lot WAITING -> PENDING en échec (chemin unitaire à la passe suivante)", e);
                }
            });
        }
        enParallele(taches);

        // B : PENDING -> RUNNING
        // jobs consommateurs de ressources : UNE requête pour tous les candidats de la passe (#148), au lieu d'une par job
        Map<Long, Boolean> avecRessources = consommateursDeRessources(productions, runsParProduction);
        List<Run> partantes = new java.util.ArrayList<>();
        for (Production p : productions) {
            for (Run run : runsParProduction.getOrDefault(p.getId(), List.of())) {
                // une tête promue par le lot A part dans cette passe : attendre la passe suivante retardait toutes les têtes
                // d'un créneau de la durée d'une passe complète (plusieurs secondes avec des milliers de productions actives)
                boolean pending = run.getStatus() == RunStatus.PENDING || promusParLot.contains(run.getId());
                if (pending && demarrableParLot(run, now, avecRessources)) {
                    partantes.add(run);
                }
            }
        }
        partantes = dansLaLimiteDesPlaces(partantes);
        taches = new java.util.ArrayList<>();
        for (List<Run> morceau : par(partantes, lot)) {
            taches.add(() -> {
                try {
                    for (Long id : runState.markRunningLot(morceau)) {
                        for (Run r : morceau) {
                            if (r.getId().equals(id)) {
                                preDemarresPasse.put(id, r);
                                synchronized (changees) {
                                    changees.add(r.getProduction().getId());
                                }
                                break;
                            }
                        }
                    }
                } catch (com.homelab.app.scheduler.LeasePerdu e) {
                    log.debug("Lot PENDING -> RUNNING refusé : {}", e.getMessage());
                } catch (Exception e) {
                    log.error("Lot PENDING -> RUNNING en échec (chemin unitaire à la passe suivante)", e);
                }
            });
        }
        enParallele(taches);
    }

    /**
     * Ne garde, par type, que les runs qui ont une place d'exécution libre (#92) : les autres restent PENDING (motif posé)
     * au lieu d'être passés RUNNING par lot puis remis PENDING faute de thread. Instantané des places : un écart reste
     * possible (fins concurrentes), {@code ExecutorSupport#start} le rattrape.
     */
    private List<Run> dansLaLimiteDesPlaces(List<Run> partantes) {
        Map<JobType, Integer> restantes = new java.util.EnumMap<>(JobType.class);
        List<Run> retenues = new java.util.ArrayList<>(partantes.size());
        for (Run run : partantes) {
            JobType type = run.getJob().getType();
            if (!executors.get(type).occupeUnePlace(run)) {
                retenues.add(run); // ce run ne tient pas de thread (SIMULE en mode poll) : hors places
                continue;
            }
            int libres = restantes.computeIfAbsent(type, t -> executors.get(t).placesLibres());
            if (libres <= 0) {
                attendreUnePlace(run);
                continue;
            }
            if (libres != Integer.MAX_VALUE) {
                restantes.put(type, libres - 1);
            }
            retenues.add(run);
        }
        return retenues;
    }

    /** Motif d'attente du run resté PENDING faute de thread (affiché ; effacé à son démarrage). */
    private void attendreUnePlace(Run run) {
        try {
            runState.poserMotifAttente(run.getId(), "en attente d'un thread d'exécution "
                    + run.getJob().getType() + " (" + properties.getWorkerThreads() + " occupés)");
        } catch (RuntimeException e) {
            log.debug("Motif d'attente du run {} non posé", run.getId(), e);
        }
    }

    /** Lance l'exécuteur d'un run dont le CAS PENDING -> RUNNING a été commité par lot (l'exécuteur ne le refait pas). */
    private boolean lancerPreDemarre(Run run) {
        // le CAS a été commité par lot avant ce lancement : un opérateur a pu abort/hold le run entre-temps
        RunStatus reel = runRepository.statutDe(run.getId());
        if (reel != RunStatus.RUNNING) {
            log.info("Run {} n'est plus RUNNING ({}) avant son lancement : rien n'est lancé", run.getId(), reel);
            return false;
        }
        RunExecutor executor = executors.get(run.getJob().getType());
        RunStateService.annoncerPreDemarre(run.getId());
        try {
            executor.dispatch(run);
        } finally {
            RunStateService.oublierPreDemarre(run.getId());
        }
        chrono.lancements.increment();
        return true;
    }

    /**
     * Un run démarré par lot que sa production n'a pas lancé (échec avant) ne reste jamais RUNNING sans exécution : il est
     * remis PENDING (tentative annulée, retries intacts) et repris au tick suivant ; ce n'est pas un échec du job.
     */
    private void abandonnerLesPreDemarresRestants() {
        for (Run run : preDemarresPasse.values()) {
            log.error("Run {} démarré par lot mais jamais lancé : remis PENDING", run.getId());
            try {
                runState.remettreEnAttenteSansLancement(run.getId());
            } catch (Exception e) {
                log.error("Run {} : abandon impossible (la réconciliation des orphelins prendra le relais)", run.getId(), e);
            }
        }
        preDemarresPasse.clear();
    }

    /** PENDING -> RUNNING des productions dont un run a démarré, par lots (une transaction chacun). */
    private void demarrerLesProductions() {
        Set<Long> ids = productionsADemarrer;
        productionsADemarrer = null;
        if (ids == null || ids.isEmpty()) {
            return;
        }
        Instant maintenant = clock.now();
        List<Runnable> taches = new java.util.ArrayList<>();
        for (List<Long> morceau : par(new java.util.ArrayList<>(ids), Math.max(1, properties.getDemarrageLot()))) {
            taches.add(() -> {
                try {
                    runState.demarrerProductionsLot(morceau, maintenant);
                } catch (Exception e) {
                    log.error("Lot de démarrage de productions en échec (réessayé à la passe suivante)", e);
                }
            });
        }
        enParallele(taches);
    }

    /** Avance une production (ses runs, puis sa réconciliation) ; une erreur n'affecte que cette production. */
    private void avancerUneProduction(Production production, Map<Long, List<Run>> runsParProduction,
                                      Map<Long, ContextePasse> contextes, Instant now, Set<Long> changees) {
        try {
            List<Run> runs = runsParProduction.getOrDefault(production.getId(), List.of());
            ContextePasse contexte = contextes.get(production.getId());
            long debutRuns = System.nanoTime();
            boolean change = false;
            for (Run run : runs) {
                change |= processRun(run, now, contexte);
            }
            chrono.traitement.add(System.nanoTime() - debutRuns);
            if (change) {
                synchronized (changees) {
                    changees.add(production.getId());
                }
            }
            // statuts relus en base : dans le rappel afterCommit d'une action opérateur, le contexte de
            // persistance de la transaction close sert encore les entités Run dans leur état d'avant les CAS
            // (REQUIRES_NEW) de cet avancement. Inutile quand rien n'a changé et qu'il reste des runs actifs.
            boolean runsActifs = runs.stream().anyMatch(r -> r.getStatus() == RunStatus.WAITING
                    || r.getStatus() == RunStatus.PENDING || r.getStatus() == RunStatus.RUNNING || r.getStatus() == RunStatus.HELD);
            if (change || production.getStatus() == ProductionStatus.PENDING || !runsActifs) {
                long debutRec = System.nanoTime();
                reconcile(production, runRepository.findStatusesByProductionId(production.getId()));
                chrono.reconciliation.add(System.nanoTime() - debutRec);
            }
        } catch (Exception e) {
            log.error("Echec d'avancement de la production {}", production.getId(), e);
        }
    }

    /** Pools bornés de démarrage (absent dans les tests qui construisent le moteur à la main : traitement séquentiel). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.scheduler.PoolsMoteur pools;

    // ---- Priorités ----

    private static int priorite(Run r) {
        Integer p = r.getJob() == null ? null : r.getJob().getPriorite();
        return p == null ? 0 : p;
    }

    /**
     * Ordre de traitement d'une passe : la production dont un run actif (WAITING / PENDING) a la meilleure priorité passe
     * d'abord, et dans une production les runs de plus forte priorité d'abord. Tris stables : à priorités égales, l'ordre
     * d'origine (identifiants croissants, donc l'ancienneté) est conservé. L'ordre de lancement fixe l'ordre d'entrée dans le
     * pool des fils d'exécution et l'ordre d'acquisition des ressources.
     */
    private List<Production> trierParPriorite(List<Production> productions, Map<Long, List<Run>> runsParProduction) {
        Map<Long, Integer> meilleure = new java.util.HashMap<>();
        boolean tousEgaux = true;
        for (Production p : productions) {
            List<Run> runs = runsParProduction.get(p.getId());
            if (runs == null) {
                continue;
            }
            int max = 0;
            for (Run r : runs) {
                if (r.getStatus() == RunStatus.WAITING || r.getStatus() == RunStatus.PENDING) {
                    max = Math.max(max, priorite(r));
                }
            }
            meilleure.put(p.getId(), max);
            tousEgaux &= max == 0;
            runs.sort(java.util.Comparator.comparingInt((Run r) -> -priorite(r)));
        }
        if (tousEgaux) {
            return productions;
        }
        List<Production> triees = new java.util.ArrayList<>(productions);
        triees.sort(java.util.Comparator.comparingInt((Production p) -> -meilleure.getOrDefault(p.getId(), 0)));
        return triees;
    }

    // ---- [LIENS ENTRE APPLICATIONS] Barrière entre productions ----

    /**
     * Une production PENDING dont la chaîne a des liens entrants {@code A → B} n'est pas traitée (aucun run lancé, runs WAITING)
     * tant que les productions des chaînes A pour la MÊME date de production ne sont pas toutes terminées
     * (DONE_OK / DONE_KO / ABORTED / SKIPPED). Prédécesseur sans production pour cette date : on attend tant que la date de
     * production n'est pas passée (elle peut encore être créée) ; une fois passée, la production est SKIPPED (jamais lancée).
     * Tous terminés : conditions satisfaites (ON_SUCCESS = DONE_OK ; ON_FAILURE = DONE_KO ou ABORTED ; ALWAYS) → la production
     * démarre normalement ; sinon SKIPPED (runs WAITING → SKIPPED, puis production, par CAS ; pas une alerte d'échec).
     * Hors barrière : production déjà RUNNING (barrière franchie, ou reprise opérateur), production fille d'une étape
     * SUB_CHAIN. Chemin chaud : une seule requête de liens, seulement s'il y a des productions PENDING.
     *
     * @return les productions à faire avancer dans cette passe (les bloquées et les sautées en sont retirées)
     */
    private List<Production> appliquerLaBarriereDesLiens(List<Production> productions, Set<Long> changees) {
        if (linkRepository == null) {
            return productions;
        }
        Set<Long> chaines = new java.util.HashSet<>();
        for (Production p : productions) {
            if (p.getStatus() == ProductionStatus.PENDING && p.getParentRunId() == null) {
                chaines.add(p.getChain().getId());
            }
        }
        if (chaines.isEmpty()) {
            return productions;
        }
        Map<Long, List<ChainLink>> entrants = new java.util.HashMap<>();
        for (ChainLink l : linkRepository.findByToChainIdIn(chaines)) {
            entrants.computeIfAbsent(l.getToChainId(), k -> new java.util.ArrayList<>()).add(l);
        }
        if (entrants.isEmpty()) {
            return productions;
        }
        java.time.LocalDate aujourdhui = clock.today();
        Map<String, java.util.TreeMap<Integer, ProductionStatus>> sources = etatsDesSources(productions, entrants);
        List<Production> retenues = new java.util.ArrayList<>();
        for (Production p : productions) {
            List<ChainLink> liens = p.getStatus() == ProductionStatus.PENDING && p.getParentRunId() == null
                    ? entrants.get(p.getChain().getId()) : null;
            if (liens == null) {
                retenues.add(p);
                continue;
            }
            switch (evaluerLesLiens(p, liens, aujourdhui, sources)) {
                case SATISFAITE -> {
                    retenuesParLiens.remove(p.getId());
                    retenues.add(p);
                }
                case ATTENTE -> {
                    bloqueesParLiens.add(p.getId());
                    retenuesParLiens.put(p.getId(), p.getChain().getId()); // réveillée par la fin d'une source (#148)
                }
                case NON_SATISFAITE -> {
                    retenuesParLiens.remove(p.getId());
                    if (sauterLaProduction(p)) {
                        changees.add(p.getId());
                    }
                }
            }
        }
        return retenues;
    }

    private enum IssueDesLiens { SATISFAITE, ATTENTE, NON_SATISFAITE }

    /**
     * États des productions sources de toutes les dépendantes de la passe, en une requête (#148 : une requête par lien et par
     * production, en série, était le goulet de l'avancement). Clé {@code chaîne|date} -> occurrence -> statut.
     */
    private Map<String, java.util.TreeMap<Integer, ProductionStatus>> etatsDesSources(List<Production> productions,
                                                                                   Map<Long, List<ChainLink>> entrants) {
        Set<Long> chaines = new java.util.HashSet<>();
        Set<java.time.LocalDate> dates = new java.util.HashSet<>();
        for (Production p : productions) {
            List<ChainLink> liens = entrants.get(p.getChain().getId());
            if (liens != null && p.getStatus() == ProductionStatus.PENDING && p.getParentRunId() == null) {
                liens.forEach(l -> chaines.add(l.getFromChainId()));
                dates.add(p.getDateProduction());
            }
        }
        Map<String, java.util.TreeMap<Integer, ProductionStatus>> etats = new java.util.HashMap<>();
        if (chaines.isEmpty()) {
            return etats;
        }
        for (Object[] l : productionRepository.etatsDesSources(chaines, dates)) {
            etats.computeIfAbsent(l[0] + "|" + l[1], k -> new java.util.TreeMap<>())
                    .put(((Number) l[2]).intValue(), (ProductionStatus) l[3]);
        }
        return etats;
    }

    private IssueDesLiens evaluerLesLiens(Production p, List<ChainLink> liens, java.time.LocalDate aujourdhui,
                                          Map<String, java.util.TreeMap<Integer, ProductionStatus>> sources) {
        boolean attente = false;
        boolean nonSatisfaite = false;
        for (ChainLink lien : liens) {
            // prédécesseur de MÊME occurrence (cyclique : la fille d'un lien reprend le rang de sa source) ; à défaut,
            // sa dernière occurrence de rang inférieur (déclencheur propre : cron en occurrence 0, source cyclique)
            java.util.TreeMap<Integer, ProductionStatus> occurrences = sources.get(lien.getFromChainId() + "|" + p.getDateProduction());
            Map.Entry<Integer, ProductionStatus> trouve = occurrences == null ? null
                    : occurrences.floorEntry(p.getOccurrence());
            Optional<ProductionStatus> pred = Optional.ofNullable(trouve).map(Map.Entry::getValue);
            if (pred.isEmpty()) {
                if (aujourdhui.isAfter(p.getDateProduction())) {
                    nonSatisfaite = true; // la date est passée : le prédécesseur n'aura pas de production
                } else {
                    attente = true;
                }
                continue;
            }
            ProductionStatus st = pred.get();
            if (st == ProductionStatus.PENDING || st == ProductionStatus.RUNNING) {
                attente = true;
                continue;
            }
            DependencyCondition c = lien.getCondition() != null ? lien.getCondition() : DependencyCondition.ON_SUCCESS;
            boolean ok = switch (c) {
                case ON_SUCCESS -> st == ProductionStatus.DONE_OK;
                case ON_FAILURE -> st == ProductionStatus.DONE_KO || st == ProductionStatus.ABORTED;
                case ALWAYS -> true;
            };
            nonSatisfaite |= !ok;
        }
        // on attend TOUS les prédécesseurs avant de décider, même si l'un d'eux est déjà décisif
        return attente ? IssueDesLiens.ATTENTE : nonSatisfaite ? IssueDesLiens.NON_SATISFAITE : IssueDesLiens.SATISFAITE;
    }

    /** Runs WAITING → SKIPPED puis production PENDING → SKIPPED (CAS, fin renseignée). Rejouable après un arrêt entre les deux. */
    private boolean sauterLaProduction(Production p) {
        for (Run r : runRepository.findByProductionId(p.getId())) {
            if (r.getStatus() == RunStatus.WAITING) {
                runState.casRun(r.getId(), RunStatus.WAITING, RunStatus.SKIPPED);
            }
        }
        Instant maintenant = clock.now();
        int lignes = runState.casProduction(p.getId(), ProductionStatus.PENDING, ProductionStatus.SKIPPED, maintenant, maintenant);
        if (lignes > 0) {
            signalerChaineTerminee(p.getChain().getId()); // SKIPPED satisfait les liens ALWAYS de ses propres dépendantes (#148)
            log.info("Production {} sautée : un lien vers une autre application n'est pas satisfait", p.getId());
        }
        return lignes > 0;
    }

    /**
     * Ce que la passe lit pour évaluer les dépendances, relu UNE fois par production et par passe : dépendances de la chaîne par
     * étape, et dernier run de chaque étape (le plus récent : une relance d'étape crée un nouveau run). Un prérequis passé à
     * l'état terminal pendant la passe est vu à la passe suivante (l'avancement en chaîne rejoue les passes).
     */
    private record ContextePasse(Map<Long, List<DependanceLegere>> dependances, Map<Long, Run> runParEtape) {
    }

    private ContextePasse contexteDeLaPasse(List<Run> runs, Map<Long, List<DependanceLegere>> deps) {
        Map<Long, Run> parEtape = new java.util.HashMap<>();
        for (Run r : runs) {
            if (r.getChainStep() != null) {
                parEtape.merge(r.getChainStep().getId(), r, (a, b) -> a.getId() >= b.getId() ? a : b);
            }
        }
        return new ContextePasse(deps, parEtape);
    }

    private boolean processRun(Run run, Instant now, ContextePasse contexte) {
        switch (run.getStatus()) {
            case WAITING: {
                if (promusParLot.contains(run.getId())) {
                    Run preDemarre = preDemarresPasse.remove(run.getId());
                    // promu PENDING puis passé RUNNING par les lots de cette passe : lancé ici ; sinon il reste PENDING
                    return preDemarre != null ? lancerPreDemarre(run) : false;
                }
                if (run.getJob().getType() == JobType.GATE) {
                    return traiterPorte(run, contexte);
                }
                if (run.getJob().getType() == JobType.ERREUR_APPLICATION) {
                    return traiterErreurApplication(run, contexte);
                }
                DependencyOutcome outcome = evaluateDependencies(run, contexte);
                if (outcome == DependencyOutcome.NOT_YET) {
                    return false;
                }
                if (outcome == DependencyOutcome.FAIL_PROPAGATE) {
                    return runState.casRun(run.getId(), RunStatus.WAITING, RunStatus.SKIPPED);
                }
                return runState.casRun(run.getId(), RunStatus.WAITING, RunStatus.PENDING);
            }
            case PENDING: {
                Run preDemarre = preDemarresPasse.remove(run.getId());
                if (preDemarre != null) {
                    return lancerPreDemarre(run);
                }
                if (run.getNextAttemptAt() != null && now.isBefore(run.getNextAttemptAt())) {
                    return false; // retry différé
                }
                if (run.getJob().getType() == JobType.K8S_JOB && placesK8sEpuisees()) {
                    return false; // limite atteinte : inutile de relire le run, il reste PENDING
                }
                // garde-fou anti double-dispatch : statut relu EN BASE (pas l'entité, éventuellement périmée)
                RunStatus reel = runRepository.statutDe(run.getId());
                if (reel != RunStatus.PENDING) {
                    // un run AGENT est pris par la remise (fil agents-remise) entre la lecture du tick et ce contrôle :
                    // cas normal (jamais passé par le démarrage par lot, qui exclut remiseExterne), donc sans bruit
                    if (run.getJob().getType() == JobType.AGENT) {
                        log.debug("Run {} AGENT n'est plus PENDING ({}), déjà remis", run.getId(), reel);
                    } else {
                        log.info("Run {} n'est plus PENDING ({}), dispatch annulé", run.getId(), reel);
                    }
                    return false;
                }
                RunExecutor executor = executors.get(run.getJob().getType());
                if (executor == null) {
                    runState.markTerminal(run, RunStatus.DONE_KO, null, null,
                            "Aucun exécuteur disponible pour le type " + run.getJob().getType());
                    return true; // le run a changé d'état : la production doit être réévaluée (clôture)
                }
                // ressources : tous les jetons ou rien ; sinon le run reste PENDING avec son motif d'attente
                boolean avecRessources = ressourceService != null && ressourceService.consomme(run.getJob().getId());
                if (avecRessources && !ressourceService.acquerir(run).ok()) {
                    return false;
                }
                if (executor.remiseExterne()) {
                    // run AGENT : le moteur ne parle jamais à un agent, il signale seulement le run prêt ; la remise (CAS
                    // PENDING -> RUNNING puis LANCER) est faite par la réplique qui tient la session de l'agent. Le run
                    // reste PENDING ici : ce n'est pas un changement d'état de cette passe.
                    executor.dispatch(run);
                    return false;
                }
                if (run.getJob().getType() == JobType.K8S_JOB) {
                    if (!prendrePlaceK8s()) {
                        return false; // limite atteinte : le run reste PENDING, il partira dès qu'une place se libère
                    }
                } else if (executor.occupeUnePlace(run) && executor.placesLibres() <= 0) {
                    // aucun thread libre (#92) : le run reste PENDING, il partira à la fin d'un run de ce type
                    attendreUnePlace(run);
                    if (avecRessources) {
                        ressourceService.liberer(run.getId());
                    }
                    return false;
                }
                executor.dispatch(run);
                chrono.lancements.increment();
                if (avecRessources && runRepository.statutDe(run.getId()) == RunStatus.PENDING) {
                    // lancement avorté (CAS perdu, échec avant RUNNING, retry) : les jetons ne sont pas gardés
                    ressourceService.liberer(run.getId());
                }
                // changement seulement si le CAS du lancement a abouti (un autre fil peut avoir pris le run entre-temps) : sinon
                // la boucle d'avancement se croirait toujours en mouvement et irait jusqu'à sa borne de passes
                return runRepository.statutDe(run.getId()) != RunStatus.PENDING;
            }
            case RUNNING: {
                RunExecutor executor = executors.get(run.getJob().getType());
                if (executor != null && executor.poll(run)) {
                    // idem : le run est-il réellement sorti de RUNNING en base ?
                    return runRepository.statutDe(run.getId()) != RunStatus.RUNNING;
                }
                return false;
            }
            default:
                return false; // DONE_*, ABORTED, HELD, SKIPPED : rien à faire
        }
    }

    private enum DependencyOutcome {
        SATISFIED,
        NOT_YET,
        FAIL_PROPAGATE
    }

    private DependencyOutcome evaluateDependencies(Run run, ContextePasse contexte) {
        List<Boolean> satisfactions = satisfactions(run, contexte);
        if (satisfactions == null) {
            return DependencyOutcome.NOT_YET;
        }
        // jointure : l'étape n'est lancée que si chaque dépendance est satisfaite
        return satisfactions.stream().allMatch(Boolean::booleanValue) ? DependencyOutcome.SATISFIED : DependencyOutcome.FAIL_PROPAGATE;
    }

    /**
     * Satisfaction de chaque dépendance du run selon sa condition (succès, échec, toujours), dans l'ordre des liens ; null si
     * un prérequis n'est pas terminé (le run attend). Un prérequis retiré sans run est ignoré. Sans étape : aucune dépendance.
     */
    private List<Boolean> satisfactions(Run run, ContextePasse contexte) {
        if (run.getChainStep() == null) {
            return List.of();
        }
        List<DependanceLegere> deps = contexte.dependances().getOrDefault(run.getChainStep().getId(), List.of());
        List<Boolean> resultat = new java.util.ArrayList<>();
        for (DependanceLegere dep : deps) {
            Run prerequis = contexte.runParEtape().get(dep.prerequisId());
            if (prerequis == null) {
                // un prérequis retiré n'a pas de run dans les productions créées après son retrait :
                // on l'ignore ; s'il a un run (production plus ancienne), il est attendu comme avant
                if (dep.prerequisRetire()) {
                    continue;
                }
                return null;
            }
            RunStatus st = prerequis.getStatus();
            if (st == RunStatus.WAITING || st == RunStatus.PENDING || st == RunStatus.RUNNING || st == RunStatus.HELD) {
                return null;
            }
            // un saut décidé par l'opérateur compte comme une étape terminée avec succès (style VTOM) ; le SKIPPED de
            // propagation, lui, reste un échec pour les conditions ON_FAILURE
            boolean sautOperateur = st == RunStatus.SKIPPED && prerequis.isSkippedByOperator();
            boolean ok = st == RunStatus.DONE_OK || sautOperateur;
            boolean failed = st == RunStatus.DONE_KO || st == RunStatus.ABORTED
                    || (st == RunStatus.SKIPPED && !sautOperateur);

            DependencyCondition condition = dep.condition() != null ? dep.condition() : DependencyCondition.ON_SUCCESS;
            boolean satisfaite;
            switch (condition) {
                case ON_SUCCESS:
                    satisfaite = ok;
                    break;
                case ON_FAILURE:
                    satisfaite = failed;
                    break;
                case ALWAYS:
                default:
                    satisfaite = true;
            }
            resultat.add(satisfaite);
        }
        return resultat;
    }

    /**
     * Porte logique : évaluée par le moteur dès que tous ses prérequis sont terminés, sans exécuteur. Vraie = DONE_OK, fausse =
     * SKIPPED (la production n'est pas en échec) ; un payload illisible ou un nombre d'entrées invalide = DONE_KO.
     */
    private boolean traiterPorte(Run run, ContextePasse contexte) {
        List<Boolean> entrees = satisfactions(run, contexte);
        if (entrees == null) {
            return false;
        }
        PorteLogique.Operateur op;
        try {
            op = PorteLogique.lire(run.getJob().getTaskPayload());
        } catch (IllegalArgumentException e) {
            runState.markTerminal(run, RunStatus.DONE_KO, null, null, e.getMessage());
            return true;
        }
        String probleme = PorteLogique.problemeArite(op, entrees.size());
        if (probleme != null) {
            runState.markTerminal(run, RunStatus.DONE_KO, null, null, probleme);
            return true;
        }
        boolean vraie = PorteLogique.evaluer(op, entrees);
        runState.markTerminal(run, vraie ? RunStatus.DONE_OK : RunStatus.SKIPPED, null, null,
                "Porte " + op + " : " + (vraie ? "vraie" : "fausse") + " (entrées : " + entrees + ")");
        return true;
    }

    /**
     * Job ERREUR_APPLICATION : évalué par le moteur sans exécuteur, avec les mêmes dépendances que les autres étapes.
     * Prérequis non satisfaits : SKIPPED (comme une étape ordinaire). Satisfaits : le message du payload est rendu (variables,
     * valeurs secrètes masquées), la production est marquée en erreur, puis le run passe DONE_OK (pas de branche « si échec »).
     * Payload illisible ou variable inconnue : DONE_KO.
     */
    private boolean traiterErreurApplication(Run run, ContextePasse contexte) {
        DependencyOutcome outcome = evaluateDependencies(run, contexte);
        if (outcome == DependencyOutcome.NOT_YET) {
            return false;
        }
        if (outcome == DependencyOutcome.FAIL_PROPAGATE) {
            return runState.casRun(run.getId(), RunStatus.WAITING, RunStatus.SKIPPED);
        }
        String message;
        try {
            String brut = ErreurApplication.lireMessage(run.getJob().getTaskPayload());
            message = rendreMessage(run, brut);
        } catch (IllegalArgumentException | UnknownVariableException e) {
            runState.markTerminal(run, RunStatus.DONE_KO, null, null, e.getMessage());
            return true;
        }
        // production marquée d'abord (idempotent, premier message conservé) : un crash entre les deux laisse le run WAITING, rejoué
        runState.marquerProductionEnErreur(run.getProduction().getId(), message);
        runState.markTerminal(run, RunStatus.DONE_OK, null, null, "Application mise en erreur : " + message);
        return true;
    }

    /** Message rendu avec les variables du run ; les valeurs des variables secrètes sont masquées, puis le texte est borné. */
    private String rendreMessage(Run run, String brut) {
        String rendu = new TemplateRenderer().renderTexte(brut, variableService.resolve(run));
        for (String secret : variableService.secretValues(run)) {
            rendu = rendu.replace(secret, "***");
        }
        return ErreurApplication.borner(rendu);
    }

    /**
     * Réévalue le statut global de la production (CAS : PENDING→RUNNING, RUNNING→terminal). Le CAS
     * terminal ne passe que si aucun run n'est redevenu actif depuis la lecture des statuts.
     */
    private void reconcile(Production production, List<RunStatus> statuts) {
        boolean allTerminal = statuts.stream()
                .allMatch(st -> st == RunStatus.DONE_OK || st == RunStatus.DONE_KO
                        || st == RunStatus.ABORTED || st == RunStatus.SKIPPED);
        Instant nowC = clock.now();
        if (allTerminal && !statuts.isEmpty()) {
            // en erreur : un run ABORTED, un DONE_KO dont le job propage son échec, ou une mise en erreur explicite
            // (job ERREUR_APPLICATION) ; les deux sont relus en base
            boolean ko = runRepository.compterErreursPropagees(production.getId()) > 0
                    || productionRepository.findEnErreurById(production.getId()).orElse(false);
            ProductionStatus target = ko ? ProductionStatus.DONE_KO : ProductionStatus.DONE_OK;
            int rows = runState.casProduction(production.getId(), ProductionStatus.RUNNING, target, null, nowC);
            if (rows == 0) {
                rows = runState.casProduction(production.getId(), ProductionStatus.PENDING, target, nowC, nowC);
            }
            if (rows > 0) {
                log.info("Production {} terminée : {}", production.getId(), target);
                // ses dépendants (barrière des liens, parent de sous-chaîne) sont réveillés à la passe suivante (#148)
                signalerChaineTerminee(production.getChain().getId());
                retenuesParLiens.remove(production.getId());
                if (production.getParentRunId() != null) {
                    parentsDeFillesTerminees.add(production.getParentRunId());
                }
                if (target == ProductionStatus.DONE_KO) {
                    metrics.productionKo();
                    alerts.productionFailed(production, target);
                }
            }
            return;
        }
        if (productionsADemarrer != null && production.getStatus() == ProductionStatus.PENDING) {
            productionsADemarrer.add(production.getId()); // PENDING -> RUNNING regroupé (un commit par lot) après la passe
            return;
        }
        runState.casProduction(production.getId(), ProductionStatus.PENDING, ProductionStatus.RUNNING, nowC, null);
    }

    // ---- Points d'entrée des exécuteurs ----
    // (transitions gérées par RunStateService : markRunning / markTerminal / handleFailure)

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "... [tronqué]";
    }

    // ---- Réconciliation des orphelins (test de chaos #1) ----

    /**
     * Un run RUNNING sans exécuteur vivant est un orphelin :
     *  - SHELL / HTTP / SQL_SCRIPT / SSH / SFTP : exécution in-JVM, perdue si le pod a redémarré → DONE_KO
     *    au-delà du seuil ;
     *  - K8S_JOB : le poll gère le job présent et dispose déjà de sa logique s'il a définitivement
     *    disparu : on ignore ces runs ici ;
     *  - SUB_CHAIN : aucune exécution locale, l'état est entièrement en base (production fille) et le poll
     *    le relit à chaque tick, quelle que soit la durée de la fille : on ignore ces runs aussi.
     *  - FILE_WATCH : attente reconstructible depuis le run, reprise par le poll après un redémarrage ; le poll
     *    échoue le run à son délai, donc le seuil (délai + 5 min) ne peut être franchi que si le poll ne conclut
     *    plus (type désactivé, bogue) : filet de sécurité, avec un message qui le dit.
     *  - AGENT : le script tourne sur une machine distante et va au bout même si l'agent est injoignable ; le run reste
     *    RUNNING sans limite de temps (spec §7.2) : seuls le FINI de l'agent, l'opérateur ou le délai du job appliqué par
     *    l'agent y mettent fin. On ignore ces runs.
     * L'âge est mesuré depuis le début de la tentative en cours ({@code startedAt}).
     */
    @Transactional
    public void reconcileOrphans() {
        Instant now = clock.now();
        List<Run> running = runRepository.findByStatusIn(List.of(RunStatus.RUNNING));
        Set<String> vivantes = null;
        for (Run run : running) {
            // run local lancé par une instance connue (V36) : orphelin si, et seulement si, cette instance est arrêtée ;
            // une instance vivante (même en vidange) exécute encore le run, quel que soit son âge
            if (run.getInstanceId() != null && instances != null && vidange != null
                    && (vidange.typesLocaux().contains(run.getJob().getType()) || executionLocale(run))) {
                if (vivantes == null) {
                    vivantes = instances.vivantes();
                }
                if (!vivantes.contains(run.getInstanceId())) {
                    if (runState.echouerSiLanceePar(run.getId(), run.getInstanceId(), 500,
                            "Réconcilié : l'instance " + run.getInstanceId() + " s'est arrêtée pendant l'exécution")) {
                        log.warn("Run {} ORPHELIN : instance {} arrêtée -> échec (retries appliqués)", run.getId(),
                                run.getInstanceId());
                    }
                    continue;
                }
                // instance vivante : l'exécution peut quand même avoir été perdue dans la JVM (fil mort, lancement
                // jamais fait). Au-delà du seuil d'âge habituel (timeout du job + 5 min), le run échoue au lieu de
                // rester RUNNING jusqu'au prochain arrêt de l'instance (et de bloquer sa vidange 15 min)
                if (run.getStartedAt() == null) continue;
                Integer limite = run.getJob().getTimeoutSeconds();
                long minutes = Math.max(properties.getMaxReconciliationMinutes(),
                        properties.timeoutDe(limite) / 60 + 5L);
                if (java.time.Duration.between(run.getStartedAt(), now).toMinutes() > minutes
                        && runState.echouerSiLanceePar(run.getId(), run.getInstanceId(), 500,
                        "Réconcilié : exécution perdue, aucune fin après " + minutes + " min (instance "
                                + run.getInstanceId() + " vivante)")) {
                    log.warn("Run {} ORPHELIN : aucune fin après {} min sur l'instance vivante {} -> échec",
                            run.getId(), minutes, run.getInstanceId());
                }
                continue;
            }
            if (run.getStartedAt() == null) continue;
            // seuil par run : un job long (timeout élevé) n'est pas un orphelin avant son timeout + 5 min
            Integer timeout = run.getJob().getTimeoutSeconds();
            long seuilMinutes = Math.max(properties.getMaxReconciliationMinutes(),
                    properties.timeoutDe(timeout) / 60 + 5L);
            java.time.Duration seuil = java.time.Duration.ofMinutes(seuilMinutes);
            java.time.Duration age = java.time.Duration.between(run.getStartedAt(), now);
            if (age.compareTo(seuil) <= 0) {
                continue;
            }
            if (run.getJob().getType() == JobType.K8S_JOB) {
                continue; // géré par le poll (job k8s vivant, avec deadline k8s)
            }
            if (run.getJob().getType() == JobType.SUB_CHAIN) {
                continue; // pas d'exécution locale : le poll relit la production fille
            }
            if (run.getJob().getType() == JobType.AGENT) {
                continue; // script sur l'agent distant : attente sans limite (spec §7.2), seul le FINI ou l'opérateur conclut
            }
            int rows = runRepository.cas(run.getId(), RunStatus.RUNNING, RunStatus.DONE_KO, null, now);
            if (rows == 1) {
                Optional<Run> fresh = runRepository.findById(run.getId());
                fresh.ifPresent(r -> {
                    r.setExitCode(500);
                    r.setDetails((r.getDetails() == null ? "" : r.getDetails() + " | ")
                            + (r.getJob().getType() == JobType.FILE_WATCH
                            ? "Réconcilié : le poll n'a pas conclu l'attente du fichier, considérée perdue après "
                            : "Réconcilié : l'orchestrateur a redémarré, l'exécution locale est considérée perdue après ")
                            + seuilMinutes + " min");
                    runRepository.save(r);
                    log.warn("Run {} ORPHELIN réconcilié (type {}, age {} s) -> DONE_KO",
                            r.getId(), r.getJob().getType(), age.toSeconds());
                });
            }
        }
    }

    /** Run exécuté dans la JVM qui l'a lancé bien que son type soit sondé par poll (SIMULE en mode thread, #143). */
    private boolean executionLocale(Run run) {
        RunExecutor executor = executors.get(run.getJob().getType());
        return executor != null && executor.executionLocale(run);
    }

    /** Registre des instances et vidange (absents dans les tests qui construisent le moteur à la main). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.instance.InstancesServeur instances;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @org.springframework.context.annotation.Lazy
    private com.homelab.app.instance.VidangeInstance vidange;

    /** Utilitaire de lecture (UI) : run d'une étape donnée. */
    public Optional<Run> findRun(Production production, Long chainStepId) {
        return runRepository.findByProductionIdAndChainStepId(production.getId(), chainStepId)
                .stream().findFirst();
    }
}
