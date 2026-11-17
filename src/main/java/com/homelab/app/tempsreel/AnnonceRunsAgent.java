package com.homelab.app.tempsreel;

import com.homelab.app.scheduler.SchedulerProperties;
import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Annonce {@code AGENT_UPDATED} quand les runs d'un agent changent (remise, fin, abandon, maintien, orphelin...) : le
 * compteur {@code runsEnCours} et le détail de l'écran Agents se relisent sur cet événement.
 *
 * <p>Appelé depuis le thread de diffusion à chaque {@code RUN_UPDATED} d'un run figé sur un agent. Limitation de débit
 * par agent (fenêtre {@code scheduler.agents.evenement-runs-ms}) avec fin de fenêtre : le premier changement après une
 * période calme est annoncé tout de suite ; ceux qui suivent dans la fenêtre sont regroupés en UN événement émis à son
 * échéance, donc la dernière mise à jour n'est jamais perdue et le débit reste de ~1 par fenêtre et par agent.
 * Non bloquant : un verrou très court par agent, un seul planificateur léger (fil démon créé à la demande).
 * Les émissions d'état de l'agent (connexion, suspension...) restent immédiates et ne passent pas ici.
 */
@Component
class AnnonceRunsAgent {

    private static final class Etat {
        long dernierNanos;
        boolean emis;
        boolean planifie;
    }

    private final SchedulerProperties proprietes;
    private final ObjectProvider<PublicateurTempsReel> publicateur;
    private final Map<Long, Etat> etats = new ConcurrentHashMap<>();
    private ScheduledExecutorService planif;
    private boolean arrete;

    AnnonceRunsAgent(SchedulerProperties proprietes, ObjectProvider<PublicateurTempsReel> publicateur) {
        this.proprietes = proprietes;
        this.publicateur = publicateur;
    }

    /** Un run de cet agent vient de changer. Ne bloque jamais et ne lève jamais. */
    void signaler(long agentId) {
        try {
            long fenetre = TimeUnit.MILLISECONDS.toNanos(proprietes.getAgents().getEvenementRunsMs());
            if (fenetre <= 0) {
                emettre(agentId);
                return;
            }
            Etat e = etats.computeIfAbsent(agentId, k -> new Etat());
            boolean maintenant = false;
            synchronized (e) {
                long now = System.nanoTime();
                if (e.planifie) {
                    return; // un événement partira à la fin de la fenêtre : ce changement y sera inclus
                }
                if (!e.emis || now - e.dernierNanos >= fenetre) {
                    e.emis = true;
                    e.dernierNanos = now;
                    maintenant = true;
                } else {
                    e.planifie = true;
                    planifier(agentId, e, fenetre - (now - e.dernierNanos));
                }
            }
            if (maintenant) {
                emettre(agentId);
            }
        } catch (RuntimeException ex) {
            // le canal temps réel ne doit jamais gêner la diffusion
        }
    }

    private synchronized void planifier(long agentId, Etat e, long delaiNanos) {
        if (arrete) {
            e.planifie = false;
            return;
        }
        if (planif == null) {
            planif = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread t = new Thread(r, "temps-reel-agent-runs");
                t.setDaemon(true);
                return t;
            });
        }
        planif.schedule(() -> {
            synchronized (e) {
                e.planifie = false;
                e.dernierNanos = System.nanoTime();
            }
            emettre(agentId);
        }, delaiNanos, TimeUnit.NANOSECONDS);
    }

    private void emettre(long agentId) {
        try {
            publicateur.getObject().publier(EvenementTempsReel.agent(agentId));
        } catch (RuntimeException ex) {
            // jamais d'échec ici
        }
    }

    @PreDestroy
    synchronized void arreter() {
        arrete = true;
        if (planif != null) {
            planif.shutdownNow();
        }
    }
}
