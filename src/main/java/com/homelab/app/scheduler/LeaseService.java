package com.homelab.app.scheduler;

import com.homelab.app.repository.EngineLeaseRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.net.InetAddress;
import java.time.Duration;
import java.util.UUID;

/**
 * Lease de leader du tick (jalon 2) : une seule instance du moteur tick.
 * L'epoch est un token de fencing : il augmente à chaque (re)prise, les écritures
 * moteur et productions attendent d'être sous le holder courant.
 */
@Service
public class LeaseService {

    public static final String ENGINE_TICK = "engine-tick";

    private static final Logger log = LoggerFactory.getLogger(LeaseService.class);

    private final EngineLeaseRepository repository;
    private final ClockService clock;
    private final String instanceId;
    private boolean lastAcquired = false;
    /** Dernière acquisition réussie en base (nanoTime) et epoch lu à ce moment (#148). */
    private volatile long derniereAcquisitionNs;
    private volatile Long epochConnu;
    /** Réglages (absents dans les tests qui construisent le service à la main : pas de cache). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private SchedulerProperties properties;

    /**
     * Vrai si le lease a été acquis en base il y a moins de {@code scheduler.lease-cache-ms} : un avancement ciblé (plus de
     * cent par minute sous charge) ne refait pas alors trois allers-retours et un commit. Sans danger : le TTL est bien plus
     * long que cette fenêtre, et le fencing reste vérifié en base dans chaque transaction d'écriture du moteur.
     */
    private boolean acquisRecemment() {
        long fenetreMs = properties == null ? 0 : properties.getLeaseCacheMs();
        return fenetreMs > 0 && lastAcquired && epochConnu != null && !vidange
                && System.nanoTime() - derniereAcquisitionNs < java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(fenetreMs);
    }

    public LeaseService(EngineLeaseRepository repository, ClockService clock) {
        this.repository = repository;
        this.clock = clock;
        this.instanceId = instanceName() + "-" + UUID.randomUUID().toString().substring(0, 4);
    }

    /**
     * Identifiant de cette instance (réplique) : porteur du lease, et réplique qui tient la session d'un agent
     * ({@code agent.replique_connectee}). Stable pendant toute la vie du processus.
     */
    public String instanceId() {
        return instanceId;
    }

    /**
     * Jeton de fencing du passage moteur en cours (tick, créneaux, avancement) : epoch du lease lu à sa prise. Nul hors
     * d'un passage (appels directs des tests, API) : aucune vérification. Les passages d'une instance sont exclusifs
     * ({@code Engine.tickLock}) ; un renouvellement concurrent (surveillance des agents, purge) ne change pas l'epoch.
     */
    private volatile Long epochDuTick;
    /**
     * Passages moteur ouverts (#148) : la création des productions (verrou de création) et l'avancement (verrou du moteur)
     * peuvent tourner en même temps ; le jeton n'est effacé qu'à la fin du dernier. Chaque passage est ouvert et fermé sur
     * le même fil.
     */
    private final java.util.concurrent.atomic.AtomicInteger passagesOuverts = new java.util.concurrent.atomic.AtomicInteger();
    private final ThreadLocal<Boolean> passageDuFil = ThreadLocal.withInitial(() -> false);

    /**
     * Début d'un passage moteur, juste après {@link #acquireEngineTick} réussi : mémorise l'epoch du lease détenu (jeton
     * de fencing). Réservé à {@code Engine} : les autres preneurs du lease (surveillance des agents, purge) n'en posent pas.
     */
    @Transactional(readOnly = true)
    public void debutDuTick() {
        if (!passageDuFil.get()) {
            passageDuFil.set(true);
            passagesOuverts.incrementAndGet();
        }
        if (acquisRecemment()) {
            epochDuTick = epochConnu;
            return;
        }
        epochDuTick = repository.findByLeaseName(ENGINE_TICK)
                .filter(l -> instanceId.equals(l.getHolder()))
                .map(com.homelab.app.domain.EngineLease::getEpoch)
                .orElse(null);
    }

    /** Fin d'un passage moteur : plus de jeton ni de vérification quand le dernier passage ouvert se ferme. */
    public void finDuTick() {
        if (!passageDuFil.get()) {
            return; // ce fil n'avait pas ouvert de passage (lease non acquis)
        }
        passageDuFil.remove();
        if (passagesOuverts.decrementAndGet() <= 0) {
            passagesOuverts.set(0);
            epochDuTick = null;
        }
    }

    /**
     * Fencing : à appeler au début de chaque transaction d'écriture du moteur (et entre deux passes). Lève
     * {@link LeasePerdu} si une autre réplique a pris le lease depuis le début du passage en cours (porteur ou epoch
     * changé) : l'écriture est annulée et le passage s'arrête. Sans passage en cours, ne fait rien.
     */
    public void verifierFencing() {
        Long epoch = epochDuTick;
        if (epoch == null) {
            return;
        }
        if (repository.porteurAvecEpoch(ENGINE_TICK, instanceId, epoch) == 0) {
            throw new LeasePerdu("Lease moteur repris par une autre réplique (epoch " + epoch + " périmé pour "
                    + instanceId + ") : écriture refusée");
        }
    }

    /** Vidange (arrêt propre) : l'instance ne prend plus le lease moteur et ne lance donc plus aucun run. */
    private volatile boolean vidange;

    public boolean enVidange() {
        return vidange;
    }

    /**
     * Entrée en vidange : plus aucune prise du lease, et celui détenu est libéré tout de suite (expiré) pour que l'autre
     * réplique devienne leader à son prochain tick. Idempotent.
     */
    @Transactional
    public void entrerEnVidange() {
        vidange = true;
        try {
            if (repository.liberer(ENGINE_TICK, instanceId, clock.now()) > 0) {
                log.info("Lease moteur libéré par {} (vidange)", instanceId);
            }
        } catch (Exception e) {
            log.warn("Libération du lease impossible ({}) : il expirera de lui-même", e.getMessage());
        }
        lastAcquired = false;
        epochConnu = null;
    }

    /** Fin d'une vidange manuelle : l'instance peut de nouveau prendre le lease. */
    public void sortirDeVidange() {
        vidange = false;
    }

    private String instanceName() {
        try {
            return InetAddress.getLocalHost().getHostName();
        } catch (Exception e) {
            return "node";
        }
    }

    /**
     * Tente l'acquisition ou le renouvellement du lease.
     * @return true si cette instance est porteuse à l'instant du tick
     */
    @Transactional
    public boolean acquireEngineTick(long ttlMs) {
        if (acquisRecemment()) {
            return true;
        }
        boolean ok = !vidange && wasAcquired(ttlMs);
        if (ok != lastAcquired) {
            lastAcquired = ok;
            log.info(ok ? "Lease moteur acquis par {}"
                    : "Lease moteur perdu/recouvert par {}", instanceId);
        }
        return ok;
    }

    /**
     * Lecture SANS effet : cette instance détient-elle actuellement le lease moteur (ligne {@code engine-tick} à nous et
     * non expirée) ? N'acquiert ni ne renouvelle rien : pour les traitements annexes réservés au leader.
     */
    public boolean estPorteur() {
        try {
            java.time.Instant now = clock.now();
            return !vidange && repository.findByLeaseName(ENGINE_TICK)
                    .filter(l -> instanceId.equals(l.getHolder()) && l.getExpiresAt().isAfter(now))
                    .isPresent();
        } catch (Exception e) {
            log.warn("Lecture du lease impossible : {}", e.getMessage());
            return false;
        }
    }

    private boolean wasAcquired(long ttlMs) {
        java.time.Instant now = clock.now();
        java.time.Instant expiresAt = now.plus(Duration.ofMillis(ttlMs));
        try {
            // 1) prise/reprise atomique si le lease est périmé ou déjà à nous
            int rows = repository.acquireOrRenew(ENGINE_TICK, instanceId, expiresAt, now);
            if (rows == 0) {
                // 2) aucune ligne prise : soit le lease est détenu (et valide) par une autre instance, soit il n'existe pas
                // encore. Seul ce second cas crée la ligne ; jamais de save() ici, qui écraserait le porteur en place
                // (merge = UPDATE inconditionnel) et ferait tourner le moteur sur les deux répliques à la fois.
                try {
                    if (repository.creerSiAbsent(ENGINE_TICK, instanceId, expiresAt, now) == 0) {
                        return false;
                    }
                } catch (org.springframework.dao.DataIntegrityViolationException dupe) {
                    log.info("Lease #{}, déjà pris par une autre instance", ENGINE_TICK);
                    return false;
                }
            }
            java.util.Optional<com.homelab.app.domain.EngineLease> lease = repository.findByLeaseName(ENGINE_TICK)
                    .filter(l -> instanceId.equals(l.getHolder()) && l.getExpiresAt().isAfter(now));
            if (lease.isPresent()) {
                epochConnu = lease.get().getEpoch();
                derniereAcquisitionNs = System.nanoTime();
            } else {
                epochConnu = null;
            }
            return lease.isPresent();
        } catch (Exception e) {
            log.error("Lease indisponible : {}", e.getMessage());
            return false;
        }
    }
}
