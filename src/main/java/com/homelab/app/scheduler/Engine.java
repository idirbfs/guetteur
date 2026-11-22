package com.homelab.app.scheduler;

import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.Production;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.scheduler.run.RunScheduler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;

/**
 * Orchestrateur du moteur : à chaque tick, génère puis fait avancer les
 * productions. Le lancement manuel repose sur le même chemin.
 */
@Service
public class Engine {

    private static final Logger log = LoggerFactory.getLogger(Engine.class);

    private final TriggerScheduler triggerScheduler;
    private final RunScheduler runScheduler;
    private final JobTriggerRepository triggerRepository;
    private final LeaseService leaseService;
    private final ClockService clock;
    private final SchedulerProperties properties;
    private final AlertService alertService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private MetriquesRessources metriquesRessources;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SchedulerMetrics metrics;
    /** Productions échues à avancer au passage des créneaux (#148) ; absent (tests à la main) = passage complet. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.repository.ProductionRepository productionRepository;
    /** Fins conclues par une autre instance (#148) ; absent (tests à la main) = pas de relève. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.repository.RunRepository runRepository;
    /** Instant de la dernière relève des fins conclues ailleurs ; nul = pas encore faite. */
    private volatile Instant derniereReleve;
    /** Un passage à la fois sur cette instance, priorité au tick complet (#141). */
    private final ExclusionMoteur exclusion = new ExclusionMoteur();
    /**
     * Création des productions (#148) : une à la fois (tick complet, créneaux), mais hors du verrou du moteur en mode réveil.
     * Une production et ses runs sont créés dans une même transaction : l'avancement les voit d'un bloc (comme pour
     * {@link #fire}, qui crée déjà en parallèle de l'avancement).
     */
    private final java.util.concurrent.locks.ReentrantLock creation = new java.util.concurrent.locks.ReentrantLock();

    public Engine(TriggerScheduler triggerScheduler, RunScheduler runScheduler,
                  JobTriggerRepository triggerRepository, LeaseService leaseService,
                  ClockService clock, SchedulerProperties properties, AlertService alertService) {
        this.triggerScheduler = triggerScheduler;
        this.runScheduler = runScheduler;
        this.triggerRepository = triggerRepository;
        this.leaseService = leaseService;
        this.clock = clock;
        this.properties = properties;
        this.alertService = alertService;
    }

    /**
     * Un tick du moteur (appelé par le runner planifié et par les tests) : lease + génération + DAG + dépassements +
     * réconciliation. Prioritaire (#141) : attend au plus {@code tick-ms} la fin du passage en cours, les autres passages
     * cèdent pendant ce temps.
     *
     * @return faux seulement si le verrou n'a pas été obtenu dans le délai (le runner réessaie au passage suivant)
     */
    public boolean tick() {
        long debut = System.nanoTime();
        boolean horsVerrou = productionRepository != null && runScheduler.modeReveil();
        if (horsVerrou && !creerAvantLeTick()) {
            return true; // passage fait : c'est une autre réplique qui porte le lease
        }
        if (!exclusion.entrerComplet(properties.getTickMs())) {
            log.warn("Tick complet non lancé : un passage du moteur tient le verrou depuis plus de {} ms", properties.getTickMs());
            return false;
        }
        boolean travaille = false;
        try {
            // jalon 2 : seule l'instance porteuse du lease tick (2 répliques possibles)
            if (!leaseService.acquireEngineTick(properties.getLeaseTtlMs())) {
                return true; // passage fait : c'est une autre réplique qui porte le lease
            }
            leaseService.debutDuTick();
            travaille = true;
            if (horsVerrou) {
                // la passe complète ne tient plus le verrou : file du filet (inscrite après l'avoir rendu), avancée entre
                // les événements (#148)
                runScheduler.balayerAvantLeFilet();
            } else {
                creation.lock();
                try {
                    triggerScheduler.computeProductions(clock.now());
                } finally {
                    creation.unlock();
                }
                runScheduler.advanceEnChaine();
            }
        } catch (LeasePerdu e) {
            leasePerdu(e);
            travaille = false;
        } catch (Exception e) {
            log.error("Echec du tick", e);
        } finally {
            leaseService.finDuTick();
            exclusion.sortir();
        }
        if (travaille) {
            if (horsVerrou) {
                inscrireLeFiletHorsDuVerrou();
            }
            controlerHorsDuVerrou();
            if (metrics != null) {
                metrics.tickDuree("complet", System.nanoTime() - debut);
            }
        }
        return true;
    }

    /**
     * Création des productions du tick complet en mode réveil (#148) : sous le seul verrou de création, comme
     * {@link #creerHorsDuVerrou()}, avant d'entrer dans le verrou du moteur (1 à 2 s sous charge : les passages ciblés
     * continuent pendant ce temps). Faux si une autre réplique porte le lease.
     */
    private boolean creerAvantLeTick() {
        creation.lock();
        try {
            if (!leaseService.acquireEngineTick(properties.getLeaseTtlMs())) {
                return false;
            }
            leaseService.debutDuTick();
            triggerScheduler.computeProductions(clock.now());
            runScheduler.cibler(productionRepository.idsPendingDues(clock.now()));
            runScheduler.reveiller();
        } catch (LeasePerdu e) {
            leasePerdu(e);
        } catch (Exception e) {
            log.error("Echec de la création des productions du tick", e);
        } finally {
            leaseService.finDuTick();
            creation.unlock();
        }
        return true;
    }

    /**
     * Relève des fins conclues par une autre instance (#148) : leur réveil est émis sur l'instance qui exécutait le run et s'y
     * perd quand elle ne porte pas le lease (déploiement, bascule) ; le filet ne les rattrapait qu'après des minutes. Lecture
     * seule (index sur {@code fin_enregistree_le}), au rythme du tick rapide, recouvrement d'une seconde.
     */
    private void releverLesFinsDAilleurs() {
        if (runRepository == null) {
            return;
        }
        try {
            Instant maintenant = clock.now();
            Instant depuis = derniereReleve == null ? maintenant.minusSeconds(60) : derniereReleve.minusSeconds(1);
            derniereReleve = maintenant;
            java.util.List<Long> ids = runRepository.productionsFiniesAilleurs(depuis, leaseService.instanceId());
            if (!ids.isEmpty()) {
                runScheduler.cibler(ids);
                runScheduler.reveiller();
            }
        } catch (Exception e) {
            log.warn("Relève des fins conclues par une autre instance en échec", e);
        }
    }

    /** Sélection du filet en lecture seule, verrou du moteur rendu (#148) : une erreur n'interrompt pas le passage. */
    private void inscrireLeFiletHorsDuVerrou() {
        try {
            runScheduler.inscrireLeFilet();
        } catch (Exception e) {
            log.warn("Inscription du filet en échec", e);
        }
    }

    /**
     * Contrôles du tick complet qui ne touchent pas à l'avancement : dépassements de durée (alertes) et orphelins (CAS
     * conditionnés au statut et à l'instance). Hors du verrou du moteur (#148) : chacun relit tous les runs RUNNING (environ
     * 2 s sous charge) et retardait d'autant les démarrages. Même lease et même fencing que les autres passages.
     */
    private void controlerHorsDuVerrou() {
        try {
            if (!leaseService.acquireEngineTick(properties.getLeaseTtlMs())) {
                return;
            }
            leaseService.debutDuTick();
            try {
                // détection des dépassements de durée : rapide, envoi asynchrone, ne doit pas interrompre le tick
                alertService.checkOverruns(clock.now());
            } catch (Exception e) {
                log.warn("Contrôle des dépassements de durée en échec", e);
            }
            leaseService.verifierFencing();
            runScheduler.reconcileOrphans();
            if (metriquesRessources != null) {
                metriquesRessources.synchroniser(); // jauges des ressources créées depuis le dernier tick
            }
        } catch (LeasePerdu e) {
            leasePerdu(e);
        } catch (Exception e) {
            log.error("Echec des contrôles du tick", e);
        } finally {
            leaseService.finDuTick();
        }
    }

    /**
     * Passage « créneaux » déclenché à l'heure exacte d'un créneau (réveil des créneaux) : génère les productions dues puis
     * les fait avancer, sans les contrôles de durée ni d'orphelins du tick complet. Mêmes garanties que le tick : exclusion
     * locale ({@code OCCUPE} si un tick tourne, l'appelant réessaie) et lease (sans lui, {@code RIEN}).
     */
    public ReveilMoteur.Resultat tickCreneaux() {
        if (productionRepository != null && runScheduler.modeReveil()) {
            return creerHorsDuVerrou();
        }
        if (!exclusion.entrerSansAttente()) {
            return ReveilMoteur.Resultat.OCCUPE; // un passage tourne, ou un tick complet attend : l'appelant rejoue
        }
        long debut = System.nanoTime();
        try {
            if (!leaseService.acquireEngineTick(properties.getLeaseTtlMs())) {
                return ReveilMoteur.Resultat.RIEN;
            }
            leaseService.debutDuTick();
            if (productionRepository == null) {
                triggerScheduler.computeProductions(clock.now());
                runScheduler.advanceEnChaine();
            } else {
                // les productions déjà créées (anticipées) dont le créneau est atteint partent AVANT la création des
                // suivantes : la création des créneaux des prochaines secondes (productions et runs) les retardait de 1 à 5 s
                runScheduler.cibler(productionRepository.idsPendingDues(clock.now()));
                avancerLesVoies();
                triggerScheduler.computeProductions(clock.now());
                // seules les productions échues (créneau atteint) sont avancées, pas toutes les productions actives (#148)
                runScheduler.cibler(productionRepository.idsPendingDues(clock.now()));
                avancerLesVoies();
            }
            return ReveilMoteur.Resultat.AVANCE;
        } catch (LeasePerdu e) {
            leasePerdu(e);
            return ReveilMoteur.Resultat.RIEN;
        } catch (Exception e) {
            log.error("Echec du passage des créneaux", e);
            return ReveilMoteur.Resultat.RIEN;
        } finally {
            leaseService.finDuTick();
            exclusion.sortir();
            if (metrics != null) {
                metrics.tickDuree("creneaux", System.nanoTime() - debut);
            }
        }
    }

    /**
     * Tick rapide : tant qu'une production est active, la fait avancer sans recalculer les déclencheurs ni
     * relancer les contrôles de durée et d'orphelins (réservés au tick complet). Même exclusion et même lease que
     * le tick complet. Sans production active : ne fait rien.
     *
     * @return vrai si un avancement a eu lieu
     */
    public boolean tickRapide() {
        return essayerAvancement() == ReveilMoteur.Resultat.AVANCE;
    }

    /** Comme {@link #tickRapide()}, en distinguant « rien à faire » de « un tick tourne déjà » (le réveil rejoue alors son signal). */
    public ReveilMoteur.Resultat essayerAvancement() {
        if (!exclusion.entrerSansAttente()) {
            return ReveilMoteur.Resultat.OCCUPE; // un passage tourne, ou un tick complet attend : l'appelant rejoue
        }
        long debutRapide = 0;
        boolean filet = false;
        try {
            if (!runScheduler.hasActiveProductions() || !leaseService.acquireEngineTick(properties.getLeaseTtlMs())) {
                return ReveilMoteur.Resultat.RIEN;
            }
            leaseService.debutDuTick();
            debutRapide = System.nanoTime();
            if (runScheduler.modeReveil()) {
                runScheduler.balayerAvantLeFilet(); // filet en file basse priorité (#148), inscrit après le verrou rendu
                filet = true;
            } else {
                runScheduler.advanceEnChaine();
            }
            return ReveilMoteur.Resultat.AVANCE;
        } catch (LeasePerdu e) {
            leasePerdu(e);
            return ReveilMoteur.Resultat.RIEN;
        } catch (Exception e) {
            log.error("Echec du tick rapide", e);
            return ReveilMoteur.Resultat.RIEN;
        } finally {
            leaseService.finDuTick();
            exclusion.sortir();
            if (filet) {
                inscrireLeFiletHorsDuVerrou();
                releverLesFinsDAilleurs();
            }
            if (debutRapide != 0 && metrics != null) {
                metrics.tickDuree("rapide", System.nanoTime() - debutRapide);
            }
        }
    }

    /**
     * Passage des créneaux en mode réveil (#148) : les productions échues sont signalées en priorité (le réveil du moteur les
     * avance sous son verrou), puis les productions des créneaux à venir sont créées SOUS LE SEUL VERROU DE CRÉATION, et les
     * nouvelles échues signalées à leur tour. La création (0,3 s par seconde sous charge) ne bloque plus l'avancement.
     */
    private ReveilMoteur.Resultat creerHorsDuVerrou() {
        if (!creation.tryLock()) {
            return ReveilMoteur.Resultat.OCCUPE; // une création tourne (tick complet) : l'appelant rejoue
        }
        long debut = System.nanoTime();
        try {
            if (!leaseService.acquireEngineTick(properties.getLeaseTtlMs())) {
                return ReveilMoteur.Resultat.RIEN;
            }
            runScheduler.cibler(productionRepository.idsPendingDues(clock.now()));
            runScheduler.reveiller();
            leaseService.debutDuTick();
            triggerScheduler.computeProductions(clock.now());
            runScheduler.cibler(productionRepository.idsPendingDues(clock.now()));
            runScheduler.reveiller();
            return ReveilMoteur.Resultat.AVANCE;
        } catch (LeasePerdu e) {
            leasePerdu(e);
            return ReveilMoteur.Resultat.RIEN;
        } catch (Exception e) {
            log.error("Echec du passage des créneaux", e);
            return ReveilMoteur.Resultat.RIEN;
        } finally {
            leaseService.finDuTick();
            creation.unlock();
            if (metrics != null) {
                metrics.tickDuree("creneaux", System.nanoTime() - debut);
            }
        }
    }

    /**
     * Instant d'un créneau anticipé (#148) : les productions échues sont signalées EN PRIORITÉ puis avancées. Verrou pris
     * (autre passage) : elles restent en file prioritaire et le réveil du moteur les prend dès qu'il est rendu, sans nouvel
     * essai du réveil des créneaux. Avant : {@link #essayerAvancement()}, qui en mode réveil ne fait qu'inscrire le filet
     * (file basse priorité) : les têtes du créneau attendaient derrière les événements.
     */
    public ReveilMoteur.Resultat avancerEchues() {
        if (productionRepository == null || !runScheduler.modeReveil()) {
            return essayerAvancement();
        }
        runScheduler.cibler(productionRepository.idsPendingDues(clock.now()));
        ReveilMoteur.Resultat r = avancerCiblees();
        if (r == ReveilMoteur.Resultat.OCCUPE) {
            runScheduler.reveiller();
            return ReveilMoteur.Resultat.AVANCE;
        }
        return r;
    }

    /**
     * Avancement ciblé (#148) : seulement les productions signalées ({@link RunScheduler#cibler}), sous la même exclusion et
     * le même lease que les autres passages. {@code OCCUPE} si un passage tourne : une passe complète en cours les traite
     * entre deux tranches, et l'appelant rejoue son signal.
     */
    public ReveilMoteur.Resultat avancerCiblees() {
        if (!runScheduler.aDesCibles()) {
            return ReveilMoteur.Resultat.RIEN;
        }
        if (!exclusion.entrerSansAttente()) {
            return ReveilMoteur.Resultat.OCCUPE;
        }
        long debut = 0;
        try {
            if (!leaseService.acquireEngineTick(properties.getLeaseTtlMs())) {
                return ReveilMoteur.Resultat.RIEN;
            }
            leaseService.debutDuTick();
            debut = System.nanoTime();
            avancerLesVoies();
            return ReveilMoteur.Resultat.AVANCE;
        } catch (LeasePerdu e) {
            leasePerdu(e);
            return ReveilMoteur.Resultat.RIEN;
        } catch (Exception e) {
            log.error("Echec de l'avancement ciblé", e);
            return ReveilMoteur.Resultat.RIEN;
        } finally {
            leaseService.finDuTick();
            exclusion.sortir();
            if (debut != 0 && metrics != null) {
                metrics.tickDuree("cible", System.nanoTime() - debut);
            }
        }
    }

    /** Fils des voies d'avancement (#148), créés au premier avancement en plusieurs voies. */
    private volatile java.util.concurrent.ExecutorService executeurDesVoies;

    /**
     * Avancement ciblé de toutes les voies (#148, {@code scheduler.avancement-voies}) : une seule voie = comme avant ; sinon les
     * voies qui ont des productions signalées avancent en parallèle (chacune ses productions, son état de passe), chacune dans
     * un passage de lease ouvert sur son fil (fencing vérifié dans ses écritures), et l'appelant attend la dernière. Un lease
     * perdu dans une voie est relevé après l'attente des autres.
     */
    private void avancerLesVoies() {
        java.util.List<RunScheduler> voies = runScheduler.voies();
        if (voies.size() == 1) {
            runScheduler.avancerCiblees();
            return;
        }
        java.util.concurrent.ExecutorService pool = executeurDesVoies(voies.size());
        java.util.List<java.util.concurrent.Future<?>> enCours = new java.util.ArrayList<>();
        for (RunScheduler voie : voies) {
            if (!voie.aDesCiblesDansLaVoie()) {
                continue;
            }
            enCours.add(pool.submit(() -> {
                leaseService.debutDuTick();
                try {
                    voie.avancerCiblees();
                } finally {
                    leaseService.finDuTick();
                }
            }));
        }
        LeasePerdu perdu = null;
        for (java.util.concurrent.Future<?> f : enCours) {
            try {
                f.get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (java.util.concurrent.ExecutionException e) {
                if (e.getCause() instanceof LeasePerdu lp) {
                    perdu = lp;
                } else {
                    log.error("Echec d'une voie d'avancement", e.getCause());
                }
            }
        }
        if (perdu != null) {
            throw perdu;
        }
    }

    private java.util.concurrent.ExecutorService executeurDesVoies(int n) {
        java.util.concurrent.ExecutorService pool = executeurDesVoies;
        if (pool == null) {
            synchronized (this) {
                pool = executeurDesVoies;
                if (pool == null) {
                    java.util.concurrent.atomic.AtomicInteger seq = new java.util.concurrent.atomic.AtomicInteger();
                    pool = java.util.concurrent.Executors.newFixedThreadPool(n, r -> {
                        Thread t = new Thread(r, "moteur-voie-" + seq.incrementAndGet());
                        t.setDaemon(true);
                        return t;
                    });
                    executeurDesVoies = pool;
                }
            }
        }
        return pool;
    }

    /** Lease repris par une autre réplique pendant le passage : il s'arrête là, sans erreur (la nouvelle porteuse prend la suite). */
    private void leasePerdu(LeasePerdu e) {
        log.warn("Passage moteur interrompu : {}", e.getMessage());
        if (metrics != null) {
            metrics.leasePerdu();
        }
    }

    /** Lancement manuel d'un déclencheur (contourne calendrier et créneaux). */
    @Transactional
    public Production fire(Long triggerId) {
        JobTrigger trigger = triggerRepository.findById(triggerId)
                .orElseThrow(() -> new com.homelab.app.web.ResourceNotFoundException(
                        "Déclencheur introuvable : " + triggerId));
        Production production = triggerScheduler.fireNow(trigger, clock.now());
        runScheduler.advanceAfterCommit();
        return production;
    }
}
