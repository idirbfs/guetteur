package com.homelab.app.agent;

import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.NotificationService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.tempsreel.EvenementTempsReel;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Supervision des agents (spec §7.2), toutes les 30 s et seulement sur l'instance qui détient le lease du moteur.
 * <ul>
 *   <li>Un agent hors ligne depuis au moins {@code scheduler.agents.alerte-hors-ligne-secondes} (120 s) qui a des runs
 *       RUNNING ou PENDING déclenche UNE notification par épisode de coupure : l'épisode est mémorisé jusqu'au retour en
 *       ligne de l'agent. La mémoire est locale : après un changement de détentrice du lease, une coupure en cours peut
 *       être signalée une seconde fois.</li>
 *   <li>Un agent qui passe hors ligne sans fermeture de session (silence) est annoncé aux clients par
 *       {@code AGENT_UPDATED}.</li>
 * </ul>
 * Rien n'est modifié en base : les runs d'un agent hors ligne attendent indéfiniment son retour.
 */
@Component
@ConditionalOnProperty(name = "scheduler.agents.enabled", havingValue = "true", matchIfMissing = true)
public class SurveillanceAgents {
    /** Runs AGENT du magasin (mode redis seulement) : ajoutés aux comptes de la table run. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.execution.moteur.GardeAgentsRedis redis;


    private static final Logger log = LoggerFactory.getLogger(SurveillanceAgents.class);

    private final AgentRepository agents;
    private final RunRepository runs;
    private final AgentService service;
    private final NotificationService notifications;
    private final PublicateurTempsReel tempsReel;
    private final ClockService horloge;
    private final LeaseService lease;
    private final SchedulerProperties proprietes;

    /** Agents déjà signalés pour leur coupure en cours. */
    private final Set<Long> alertes = new HashSet<>();
    /** Dernier état « en ligne » observé, pour détecter une coupure silencieuse. */
    private final Map<Long, Boolean> enLignePrecedent = new HashMap<>();

    public SurveillanceAgents(AgentRepository agents, RunRepository runs, AgentService service,
                              NotificationService notifications, PublicateurTempsReel tempsReel, ClockService horloge,
                              LeaseService lease, SchedulerProperties proprietes) {
        this.agents = agents;
        this.runs = runs;
        this.service = service;
        this.notifications = notifications;
        this.tempsReel = tempsReel;
        this.horloge = horloge;
        this.lease = lease;
        this.proprietes = proprietes;
    }

    /** Période : {@code scheduler.agents.surveillance-ms} (30 s par défaut). */
    @Scheduled(fixedDelayString = "${scheduler.agents.surveillance-ms:30000}", initialDelay = 30000)
    public void tick() {
        if (!proprietes.isEnabled() || !lease.acquireEngineTick(proprietes.getLeaseTtlMs())) {
            return;
        }
        surveiller();
    }

    /** Une passe de surveillance (appelable directement). Jamais d'exception vers l'appelant. */
    public synchronized void surveiller() {
        try {
            Map<Long, Long> enCours = compter(runs.compterRunningParAgent());
            Map<Long, Long> enAttente = compter(runs.compterPendingParAgent());
            Instant maintenant = horloge.now();
            long delai = proprietes.getAgents().getAlerteHorsLigneSecondes();
            List<Agent> tous = agents.findAll();
            Set<Long> presents = new HashSet<>();
            for (Agent a : tous) {
                presents.add(a.getId());
                boolean enLigne = service.enLigne(a);
                Boolean avant = enLignePrecedent.put(a.getId(), enLigne);
                if (enLigne) {
                    alertes.remove(a.getId());
                    continue;
                }
                if (Boolean.TRUE.equals(avant)) {
                    tempsReel.publier(EvenementTempsReel.agent(a.getId()));
                }
                Instant depuis = a.getDernierContact();
                long running = enCours.getOrDefault(a.getId(), 0L) + (redis == null ? 0 : redis.enCours(a.getId()));
                long pending = enAttente.getOrDefault(a.getId(), 0L) + (redis == null ? 0 : redis.enAttente(a.getId()));
                if (!a.isActifSouhaite() || a.isDesinstalle()) {
                    continue; // arrêt voulu : pas d'alerte de coupure
                }
                if (depuis == null || alertes.contains(a.getId()) || running + pending == 0
                        || depuis.plusSeconds(delai).isAfter(maintenant)) {
                    continue;
                }
                alertes.add(a.getId());
                notifications.agentHorsLigne(a.getNom(), running, pending, depuis);
                tempsReel.publier(EvenementTempsReel.agent(a.getId()));
                log.warn("Agent « {} » hors ligne depuis {} avec {} run(s) en cours et {} en attente",
                        a.getNom(), depuis, running, pending);
            }
            alertes.retainAll(presents);
            enLignePrecedent.keySet().retainAll(presents);
        } catch (RuntimeException e) {
            log.warn("Surveillance des agents interrompue : {}", e.getMessage());
        }
    }

    private static Map<Long, Long> compter(List<Object[]> lignes) {
        Map<Long, Long> par = new HashMap<>();
        for (Object[] l : lignes) {
            par.put((Long) l[0], (Long) l[1]);
        }
        return par;
    }
}
