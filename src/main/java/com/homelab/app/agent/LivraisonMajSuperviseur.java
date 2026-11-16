package com.homelab.app.agent;

import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentPaquetRepository;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.tempsreel.AbonneEvenements;
import com.homelab.app.tempsreel.EvenementTempsReel;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Livraison de l'ordre {@code MAJ_SUPERVISEUR} à la session de l'agent, quelle que soit la réplique qui a reçu la
 * demande de l'administrateur.
 *
 * <p><b>Mécanisme</b> (aucune table nouvelle ; même chemin que le réveil de la remise, {@link ReveilRemiseParEvenement}) :
 * l'état voulu est en base ({@code superviseur_maj_*}) et {@link SupervisionSuperviseur} publie {@code AGENT_UPDATED}
 * après commit (diffusion locale + outbox {@code realtime_event} lue par les autres répliques). Cet abonné, appelé sur
 * le thread de diffusion ou le lecteur d'outbox, ne fait que déposer un travail sur son fil : si l'agent a sa session
 * ICI, l'ordre est reconstruit depuis la base (état {@code DEMANDEE}) et envoyé ; sinon rien (la réplique qui tient la
 * session le fera de son côté). Filets : relecture périodique (même période que la remise) et renvoi à la reconnexion
 * ({@link #livrerALaReconnexion}, états {@code DEMANDEE} à {@code VERIFICATION}).
 *
 * <p>« Une seule fois » : par réplique, le dernier {@code ordreId} envoyé à l'agent est retenu et un ordre déjà envoyé
 * n'est pas renvoyé par événement ou filet ; seule une nouvelle session (reconnexion) renvoie l'ordre courant, ce que
 * l'agent traite de façon idempotente. Une course entre la reconnexion et un événement peut doubler l'envoi : sans effet.
 */
@Component
@ConditionalOnProperty(prefix = "scheduler.agents", name = "enabled", havingValue = "true", matchIfMissing = true)
public class LivraisonMajSuperviseur implements AbonneEvenements {

    private static final Logger log = LoggerFactory.getLogger(LivraisonMajSuperviseur.class);
    private static final Set<MajEtat> A_RENVOYER =
            Set.of(MajEtat.DEMANDEE, MajEtat.TELECHARGEMENT, MajEtat.INSTALLATION, MajEtat.VERIFICATION);

    private final AgentRegistry registre;
    private final AgentRepository agents;
    private final AgentPaquetRepository paquets;
    private final SchedulerProperties.Agents proprietes;
    /** Dernier ordre envoyé à chaque agent par cette réplique. */
    private final Map<Long, Long> envoyes = new ConcurrentHashMap<>();
    private volatile ScheduledExecutorService fil;

    public LivraisonMajSuperviseur(AgentRegistry registre, AgentRepository agents, AgentPaquetRepository paquets,
                                   SchedulerProperties proprietes) {
        this.registre = registre;
        this.agents = agents;
        this.paquets = paquets;
        this.proprietes = proprietes.getAgents();
    }

    @Override
    public void surEvenement(EvenementTempsReel evenement) {
        if (evenement.type() == EvenementTempsReel.Type.AGENT_UPDATED && evenement.agentId() != null
                && registre.estConnecteIci(evenement.agentId())) {
            signaler(evenement.agentId());
        }
    }

    private void signaler(Long agentId) {
        ScheduledExecutorService f = fil;
        if (f == null) {
            return;
        }
        try {
            f.execute(() -> livrerSansLever(agentId, false));
        } catch (RejectedExecutionException e) {
            // arrêt en cours
        }
    }

    /** Appelé après le {@code BIENVENUE} d'une nouvelle session : renvoie l'ordre courant s'il est en cours. */
    void livrerALaReconnexion(Long agentId) {
        livrerSansLever(agentId, true);
    }

    private void livrerSansLever(Long agentId, boolean reconnexion) {
        try {
            livrer(agentId, reconnexion);
        } catch (RuntimeException e) {
            log.warn("Livraison de MAJ_SUPERVISEUR à l'agent {} en échec ({})", agentId, e.getClass().getSimpleName());
        }
    }

    /** Vrai si un ordre a été envoyé. {@code reconnexion} : états en cours et sans tenir compte du dernier ordre envoyé. */
    public synchronized boolean livrer(Long agentId, boolean reconnexion) {
        if (!registre.estConnecteIci(agentId)) {
            return false;
        }
        Agent a = agents.findById(agentId).orElse(null);
        if (a == null) {
            return false;
        }
        if (a.isDesinstallationDemandee() || a.isDesinstalle() || !a.isActifSouhaite()) {
            return false; // plus d'ordre à un agent à retirer ou désactivé
        }
        MajEtat etat = a.getSuperviseurMajEtat();
        if (reconnexion ? !A_RENVOYER.contains(etat) : etat != MajEtat.DEMANDEE) {
            return false;
        }
        long ordre = a.getSuperviseurMajOrdreId();
        if (!reconnexion && Long.valueOf(ordre).equals(envoyes.get(agentId))) {
            return false;
        }
        Optional<MessageAgent.MajSuperviseur> m = construire(a);
        if (m.isEmpty() || !registre.envoyerMajSuperviseur(agentId, m.get())) {
            return false; // pas de capacité, session perdue ou paquet supprimé : le filet ou la reconnexion reprendra
        }
        envoyes.put(agentId, ordre);
        log.info("MAJ_SUPERVISEUR (ordre {}, version {}) envoyé à l'agent {}", ordre, m.get().version(), agentId);
        return true;
    }

    private Optional<MessageAgent.MajSuperviseur> construire(Agent a) {
        if (a.getSuperviseurVersionCible() == null) {
            return Optional.empty();
        }
        return paquets.findByVersion(a.getSuperviseurVersionCible())
                .map(p -> new MessageAgent.MajSuperviseur(a.getSuperviseurMajOrdreId(), p.getVersion(), p.getSha256(),
                        p.getTaille(), p.getJavaMinimum()));
    }

    @PostConstruct
    void demarrer() {
        fil = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "agents-maj-superviseur");
            t.setDaemon(true);
            return t;
        });
        long periode = Math.max(100, proprietes.getRelectureMs());
        fil.scheduleWithFixedDelay(() -> {
            for (Long id : registre.agentsConnectesIci()) {
                livrerSansLever(id, false);
            }
        }, periode, periode, TimeUnit.MILLISECONDS);
    }

    @PreDestroy
    void arreter() {
        if (fil != null) {
            fil.shutdownNow();
        }
    }
}
