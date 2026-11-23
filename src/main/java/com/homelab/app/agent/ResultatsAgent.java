package com.homelab.app.agent;

import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.agent.protocole.MessageAgent.Fini;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.ExecutorSupport;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.TemplateRenderer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/**
 * Résultats remontés par les agents (spec §7, §7.3, §7.4) : {@code FINI} (reçu en direct ou rejoué dans
 * {@code Bonjour.resultats}) et {@code DEMARRE}.
 *
 * <p>Un {@code FINI} ne s'applique qu'à un run {@code RUNNING} sous le MÊME {@code lancementId} (CAS SQL sur les deux,
 * {@link RunStateService#terminerAgent} / {@link RunStateService#echecAgent}) : un résultat rejoué, celui d'une
 * tentative précédente après une relance, ou celui d'un run arrêté par l'opérateur ne change rien. Un {@code ACQUITTE}
 * est TOUJOURS renvoyé ensuite, que le résultat ait changé quelque chose ou non : l'agent peut l'oublier. Si
 * l'application échoue (base indisponible), l'exception remonte sans acquittement : la session est fermée, l'agent se
 * reconnecte et rejoue le résultat dans son {@code BONJOUR} (aucun résultat perdu).
 *
 * <p>Motifs ({@link Fini.Motif}) : aucun et code 0 ⇒ {@code DONE_OK} ; aucun et code ≠ 0, ou {@code DELAI} ⇒ chemin
 * des relances ({@code job.retryCount}) ; {@code REFUSE}, {@code INTERROMPU} ⇒ {@code DONE_KO} sans relance, motif en
 * tête des détails ; {@code ARRETE} ⇒ rien (le run est déjà {@code ABORTED}).
 *
 * <p>Horodatages ramenés à l'heure du serveur par {@link DecalageHorloge} ; {@code ts} absent ⇒ heure du serveur. La
 * sortie ({@code finSortie}) est masquée avec les secrets du run puis bornée à {@value #SORTIE_MAX} caractères ; elle
 * n'est jamais journalisée.
 */
@Component
@ConditionalOnProperty(prefix = "scheduler.agents", name = "enabled", havingValue = "true", matchIfMissing = true)
public class ResultatsAgent {

    private static final Logger log = LoggerFactory.getLogger(ResultatsAgent.class);

    /** Taille maximale conservée de la sortie remontée (caractères), comme SHELL. */
    static final int SORTIE_MAX = com.homelab.app.scheduler.run.ExecutorSupport.SORTIE_MAX;
    static final String PREFIXE_REFUSE = "script refusé par l'agent";
    static final String PREFIXE_INTERROMPU = "interrompu par l'arrêt de l'agent ou de la machine";
    static final String PREFIXE_DELAI = "délai du job dépassé";

    private final RunRepository runs;
    private final RunStateService runState;
    private final VariableService variables;
    private final DecalageHorloge decalage;
    private final ClockService horloge;
    private final AgentRegistry registre;
    private final RemiseDesRuns remise;
    /** Runs AGENT du magasin (mode redis seulement). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.execution.moteur.GardeAgentsRedis redis;

    public ResultatsAgent(RunRepository runs, RunStateService runState, VariableService variables,
                          DecalageHorloge decalage, ClockService horloge, AgentRegistry registre,
                          RemiseDesRuns remise) {
        this.runs = runs;
        this.runState = runState;
        this.variables = variables;
        this.decalage = decalage;
        this.horloge = horloge;
        this.registre = registre;
        this.remise = remise;
    }

    /**
     * Applique un {@code FINI} de l'agent puis lui renvoie {@code ACQUITTE} (toujours, même si rien n'a changé). Après
     * un résultat appliqué, une remise est signalée pour l'agent : la place libérée (ou la relance immédiate) est
     * reprise sans attendre la relecture.
     *
     * @return vrai si le résultat a changé l'état du run
     */
    public boolean appliquer(Long agentId, Fini f) {
        boolean applique = appliquerSansAcquitter(agentId, f);
        registre.envoyer(agentId, new MessageAgent.Acquitte(f.lancementId()));
        if (applique) {
            remise.signaler(agentId);
        }
        return applique;
    }

    private boolean appliquerSansAcquitter(Long agentId, Fini f) {
        Optional<Run> lu = redis != null ? lireDuMagasin(f.lancementId()) : runs.findByLancementId(f.lancementId());
        if (lu.isEmpty()) {
            log.info("FINI de l'agent {} pour un lancement inconnu {} : acquitté sans effet", agentId, f.lancementId());
            return false;
        }
        Run run = lu.get();
        Long agentDuRun = redis != null
                ? redis.lancement(run.getProduction().getId(), run.getId()).map(l -> l.agentId()).orElse(null)
                : run.getAgentId();
        if (run.getStatus() != RunStatus.RUNNING || !agentId.equals(agentDuRun)) {
            log.info("FINI de l'agent {} (lancement {}) pour le run {} en {} : acquitté sans effet", agentId,
                    f.lancementId(), run.getId(), run.getStatus());
            return false;
        }
        if (f.motif() == Fini.Motif.ARRETE) {
            log.info("FINI motif ARRETE du run {} (lancement {}) : acquitté sans effet", run.getId(), f.lancementId());
            return false;
        }
        Instant fin = heureDeFin(agentId, f.ts(), run.getStartedAt());
        String sortie = sortieMasquee(run, f.finSortie());
        boolean change;
        if (f.motif() == null && f.code() == 0) {
            change = runState.terminerAgent(run.getId(), f.lancementId(), RunStatus.DONE_OK, 0, sortie, fin);
        } else if (f.motif() == Fini.Motif.REFUSE) {
            change = runState.terminerAgent(run.getId(), f.lancementId(), RunStatus.DONE_KO, f.code(),
                    prefixer(PREFIXE_REFUSE, sortie), fin);
        } else if (f.motif() == Fini.Motif.INTERROMPU) {
            change = runState.terminerAgent(run.getId(), f.lancementId(), RunStatus.DONE_KO, f.code(),
                    prefixer(PREFIXE_INTERROMPU, sortie), fin);
        } else if (f.motif() == Fini.Motif.DELAI) {
            change = runState.echecAgent(run.getId(), f.lancementId(), f.code(),
                    prefixer(PREFIXE_DELAI, sortie), fin);
        } else {
            change = runState.echecAgent(run.getId(), f.lancementId(), f.code(),
                    vide(sortie) ? "exit code " + f.code() : sortie, fin);
        }
        if (change) {
            log.info("FINI de l'agent {} appliqué au run {} (lancement {}, code {}, motif {})", agentId, run.getId(),
                    f.lancementId(), f.code(), f.motif());
        }
        return change;
    }

    /**
     * Run du magasin remis sous ce lancement, sous forme d'entité non persistée (statut, agent et début du lancement courant) ;
     * vide si le lancement est inconnu. Seul le magasin sait si le résultat est périmé : {@code RunStateService} le re-vérifie.
     */
    private Optional<Run> lireDuMagasin(String lancementId) {
        var ref = redis.runDuLancement(lancementId);
        if (ref.isEmpty()) {
            return Optional.empty();
        }
        var etat = redis.run(ref.get());
        var lancement = redis.lancement(ref.get().productionId(), ref.get().runId());
        if (etat.isEmpty() || lancement.isEmpty() || !lancement.get().lancementId().equals(lancementId)) {
            return Optional.empty(); // lancement remplacé par une nouvelle tentative : résultat périmé
        }
        Optional<Run> run = redis.construireRun(ref.get());
        run.ifPresent(r -> r.setStartedAt(etat.get().debut()));
        return run;
    }

    /**
     * {@code DEMARRE} : début réel de la tentative (corrigé du décalage, jamais dans le futur) et PID, si le run est
     * encore {@code RUNNING} sous ce lancement. Aucun changement de statut, aucune réponse à l'agent.
     */
    public boolean demarrage(Long agentId, MessageAgent.Demarre d) {
        Instant maintenant = horloge.now();
        Instant debut = d.ts() == null ? maintenant : decalage.corriger(agentId, d.ts());
        if (debut.isAfter(maintenant)) {
            debut = maintenant;
        }
        return runState.demarrageAgent(d.lancementId(), debut, d.pid() == null ? null : String.valueOf(d.pid()));
    }

    /**
     * Heure de fin à l'heure du serveur : {@code ts} de l'agent corrigé de son décalage (heure du serveur si absent),
     * bornée entre le début de la tentative et maintenant (un reste d'erreur de mesure ne donne ni une durée négative
     * ni une fin future).
     */
    private Instant heureDeFin(Long agentId, Instant ts, Instant debut) {
        Instant maintenant = horloge.now();
        Instant fin = ts == null ? maintenant : decalage.corriger(agentId, ts);
        if (fin.isAfter(maintenant)) {
            fin = maintenant;
        }
        if (debut != null && fin.isBefore(debut)) {
            fin = debut;
        }
        return fin;
    }

    /**
     * Sortie masquée avec les secrets du run (et leur forme échappée JSON, comme les autres exécuteurs), puis bornée à
     * {@link #SORTIE_MAX} caractères (fin conservée : c'est là que se trouve le message d'erreur). Secrets illisibles : la sortie n'est pas conservée.
     */
    private String sortieMasquee(Run run, String sortie) {
        if (vide(sortie)) {
            return sortie;
        }
        Set<String> secrets;
        try {
            Set<String> bruts = variables.secretValues(run);
            secrets = new HashSet<>(bruts);
            bruts.forEach(s -> secrets.add(TemplateRenderer.echapperJson(s)));
        } catch (RuntimeException e) {
            log.warn("Run {} : lecture des secrets impossible ({}), sortie de l'agent non conservée", run.getId(),
                    e.getClass().getSimpleName());
            return "[sortie non conservée : secrets du run indisponibles]";
        }
        String masquee = ExecutorSupport.redact(sortie, secrets);
        return masquee.length() <= SORTIE_MAX ? masquee : masquee.substring(masquee.length() - SORTIE_MAX);
    }

    /** Motif lisible en tête des détails, suivi de la sortie s'il y en a une. */
    private static String prefixer(String motif, String sortie) {
        return vide(sortie) ? motif : motif + " : " + sortie;
    }

    private static boolean vide(String s) {
        return s == null || s.isEmpty();
    }
}
