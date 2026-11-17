package com.homelab.app.agent;

import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.Run;
import com.homelab.app.scheduler.SchedulerProperties;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * LANCER préparés à l'avance pour les runs de tête {@code AGENT} des productions anticipées (cache en mémoire, clé : id du run).
 *
 * <p>Il contient des secrets (variables résolues) : jamais persisté, jamais journalisé ({@link Prepare#toString()} ne montre
 * que l'identifiant du run), borné en nombre ({@code scheduler.agents.lancer-prepare-max}) et en âge
 * ({@code scheduler.agents.lancer-prepare-secondes}).
 *
 * <p>Une modification faite sur une AUTRE réplique (annulation de la production, publication, variable, job) ne peut pas
 * appeler ce cache : la validité est donc revérifiée contre la base à l'usage ({@link #prendre}) : le run lu à l'instant T
 * doit avoir la même production, le même créneau, la même version de chaîne, le même job (script, délai, nom), les mêmes noms
 * de chaîne et date de production, et la même empreinte de variables ({@code VariableService#empreintes}). Un run annulé ou
 * supprimé n'est plus candidat à la remise : son entrée n'est plus demandée et finit évincée. Tout écart ou dépassement de
 * durée de vie rend l'entrée inutilisable ; la remise reconstruit alors le LANCER comme avant. Le {@code lancementId} n'est
 * jamais préparé : il est généré à la remise.
 */
@Component
public class CacheLancers {

    /** Contenu préparé d'un LANCER (sans {@code lancementId}) et ce qui doit rester vrai pour qu'il serve. */
    record Prepare(long runId, Long productionId, Instant creneau, Long versionChaine, String nomChaine, String date,
                   String nomJob, String payloadJob, Integer delaiJob, String empreinteVariables,
                   String script, List<String> args, Map<String, String> variables, int timeoutSeconds,
                   Instant prepareA) {

        /** Ni script, ni arguments, ni variables : ces valeurs peuvent être secrètes. */
        @Override
        public String toString() {
            return "LancerPrepare[runId=" + runId + "]";
        }

        MessageAgent.Lancer versLancer(String lancementId) {
            return new MessageAgent.Lancer(lancementId, runId, script, args, variables, timeoutSeconds);
        }

        /** Vrai si le run lu en base correspond encore à ce qui a été préparé. */
        boolean correspond(Run run, String empreinte) {
            Job job = run.getJob();
            return run.getId() == runId
                    && Objects.equals(run.getProduction().getId(), productionId)
                    && Objects.equals(run.getProduction().getScheduledAt(), creneau)
                    && Objects.equals(run.getProduction().getChain().getVersion(), versionChaine)
                    && Objects.equals(run.getProduction().getChain().getName(), nomChaine)
                    && Objects.equals(run.getProduction().getDateProduction().toString(), date)
                    && Objects.equals(job.getName(), nomJob)
                    && Objects.equals(job.getTaskPayload(), payloadJob)
                    && Objects.equals(job.getTimeoutSeconds(), delaiJob)
                    && Objects.equals(empreinte, empreinteVariables);
        }
    }

    private final Map<Long, Prepare> entrees = new ConcurrentHashMap<>();
    private final SchedulerProperties.Agents proprietes;
    private final MetriquesRemise metriques;

    public CacheLancers(SchedulerProperties proprietes, MetriquesRemise metriques) {
        this.proprietes = proprietes.getAgents();
        this.metriques = metriques;
    }

    /** Construit l'entrée d'un run à partir de son LANCER ordinaire (celui du chemin normal, sans le lancementId). */
    static Prepare de(Run run, MessageAgent.Lancer lancer, String empreinteVariables, Instant maintenant) {
        Job job = run.getJob();
        return new Prepare(run.getId(), run.getProduction().getId(), run.getProduction().getScheduledAt(),
                run.getProduction().getChain().getVersion(), run.getProduction().getChain().getName(),
                run.getProduction().getDateProduction().toString(), job.getName(), job.getTaskPayload(),
                job.getTimeoutSeconds(), empreinteVariables, lancer.script(), lancer.args(),
                new LinkedHashMap<>(lancer.variables()), lancer.timeoutSeconds(), maintenant);
    }

    boolean contient(Long runId) {
        return entrees.containsKey(runId);
    }

    public int taille() {
        return entrees.size();
    }

    boolean vide() {
        return entrees.isEmpty();
    }

    /** Garde l'entrée ; au-delà du maximum, les plus anciennes sont évincées. */
    void mettre(Prepare p) {
        entrees.put(p.runId(), p);
        int max = proprietes.getLancerPrepareMax();
        if (entrees.size() > max) {
            entrees.values().stream().sorted(java.util.Comparator.comparing(Prepare::prepareA))
                    .limit(entrees.size() - max).forEach(e -> entrees.remove(e.runId(), e));
        }
    }

    /** Écarte les entrées périmées (appelé à chaque balayage) ; elles comptent comme {@code perime}. */
    void purger(Instant maintenant) {
        Instant limite = maintenant.minus(Duration.ofSeconds(proprietes.getLancerPrepareSecondes()));
        entrees.values().removeIf(e -> {
            if (e.prepareA().isBefore(limite)) {
                metriques.lancerPrepare(MetriquesRemise.PERIME);
                return true;
            }
            return false;
        });
    }

    /**
     * Retire et rend le LANCER préparé du run s'il est encore valable, sinon {@code null} (compté {@code perime} ou
     * {@code invalide}). Sans entrée pour ce run : {@code null}, rien n'est compté. L'entrée est retirée dans tous les cas :
     * un run n'est remis qu'une fois ; un renvoi reconstruit son LANCER avec le {@code lancementId} figé.
     *
     * @param empreinte empreinte des variables du run lue à l'instant T ({@code VariableService#empreintes})
     */
    MessageAgent.Lancer prendre(Run run, String lancementId, String empreinte, Instant maintenant) {
        Prepare p = entrees.remove(run.getId());
        if (p == null) {
            return null;
        }
        Instant limite = maintenant.minus(Duration.ofSeconds(proprietes.getLancerPrepareSecondes()));
        if (p.prepareA().isBefore(limite)) {
            metriques.lancerPrepare(MetriquesRemise.PERIME);
            return null;
        }
        if (!p.correspond(run, empreinte)) {
            metriques.lancerPrepare(MetriquesRemise.INVALIDE);
            return null;
        }
        return p.versLancer(lancementId);
    }

    /** Compte l'usage effectif d'un LANCER préparé (après le CAS de remise gagné ou non : il a servi à la préparation). */
    void compterUtilise() {
        metriques.lancerPrepare(MetriquesRemise.UTILISE);
    }

    /** Oublie le run (production disparue, run remis par un autre chemin). */
    void oublier(Long runId) {
        entrees.remove(runId);
    }

    /** Pour les tests : vide le cache. */
    public void vider() {
        entrees.clear();
    }
}
