package com.homelab.app.scheduler.run;

import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.scheduler.VariableService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Utilitaires partagés des exécuteurs : passage en RUNNING, variables du run,
 * aboutissement OK / KO avec gestion des tentatives (retries) et masquage des secrets.
 */
public abstract class ExecutorSupport {

    private static final Logger LOG = LoggerFactory.getLogger(ExecutorSupport.class);

    /** Remplace une valeur secrète dans tout texte conservé. */
    public static final String MASQUE = "***";

    /** Détails conservés quand les secrets du run n'ont pas pu être déterminés (on ne prend aucun risque). */
    static final String SORTIE_NON_CONSERVEE = "[sortie non conservée : secrets du run indisponibles]";

    private final RunStateService runState;
    private final VariableService variableService;
    private final TemplateRenderer renderer = new TemplateRenderer();

    /**
     * Secrets effectivement injectés, mémorisés au lancement (run id -> valeurs) : si une variable
     * est modifiée ou supprimée pendant l'exécution, l'ancienne valeur reste masquée.
     */
    private final Map<Long, Set<String>> secretsInjectes = new ConcurrentHashMap<>();

    protected ExecutorSupport(RunStateService runState, VariableService variableService) {
        this.runState = runState;
        this.variableService = variableService;
    }

    /**
     * Passe le run en RUNNING (CAS PENDING -> RUNNING). Renvoie {@code false} si le CAS est perdu
     * (run annulé, mis en attente ou déjà pris par une autre instance) : l'exécuteur ne doit alors
     * RIEN lancer.
     */
    protected boolean start(Run run) {
        return runState.markRunning(run);
    }

    /** Variables à injecter dans le run (prédéfinies, application, chaîne) ; mémorise ses secrets. */
    protected Map<String, String> variables(Run run) {
        Map<String, String> vars = variableService.resolve(run);
        if (run.getId() != null) {
            secretsInjectes.put(run.getId(), variableService.secretValues(run));
        }
        return vars;
    }

    /**
     * Payload du job rendu avec les variables du run ({@code {{NOM}}}).
     *
     * @throws UnknownVariableException si le payload référence une variable inexistante
     */
    protected String renderPayload(Run run) {
        // variables() est toujours appelé : il mémorise les secrets (masquage d'un écho éventuel)
        Map<String, String> vars = variables(run);
        return renderer.render(run.getJob().getTaskPayload(), vars);
    }

    protected void succeed(Run run, Integer exitCode, String outputRef, String details) {
        Set<String> secrets = secretsDuRun(run);
        runState.markTerminal(run, RunStatus.DONE_OK, exitCode,
                masquer(outputRef, secrets), masquer(details, secrets));
    }

    /** Échec : le RunStateService gère les retries (run repassé en PENDING différé) ou le KO. */
    protected void fail(Run run, Integer exitCode, String details) {
        runState.handleFailure(run, exitCode, masquer(details, secretsDuRun(run)));
    }

    /** Masque les secrets du run dans un texte qui va être conservé (hors succeed/fail). */
    protected String redactForRun(Run run, String text) {
        Set<String> secrets = secretsDuRun(run);
        if (run.getId() != null) {
            secretsInjectes.put(run.getId(), secrets); // pas de fin de run ici : on garde la mémoire
        }
        return masquer(text, secrets);
    }

    /**
     * Remplace chaque occurrence de chaque secret par {@code ***}, les plus longs d'abord (un secret
     * contenu dans un autre ne laisse pas de reste visible). Texte ou secrets null/vides : sans effet.
     */
    public static String redact(String text, Set<String> secrets) {
        if (text == null || text.isEmpty() || secrets == null || secrets.isEmpty()) {
            return text;
        }
        List<String> parLongueur = secrets.stream()
                .filter(s -> s != null && !s.isEmpty())
                .sorted(Comparator.comparingInt(String::length).reversed())
                .toList();
        String result = text;
        for (String secret : parLongueur) {
            result = result.replace(secret, MASQUE);
        }
        return result;
    }

    /** {@code null} = secrets inconnus : rien n'est conservé plutôt que de risquer une fuite. */
    private static String masquer(String text, Set<String> secrets) {
        if (secrets == null) {
            return text == null || text.isEmpty() ? text : SORTIE_NON_CONSERVEE;
        }
        return redact(text, secrets);
    }

    /**
     * Secrets à masquer : ceux mémorisés au lancement et ceux en vigueur maintenant, chacun aussi
     * sous sa forme échappée JSON (un service qui renvoie la valeur dans du JSON l'échappe).
     * Renvoie {@code null} si aucun n'a pu être déterminé.
     */
    private Set<String> secretsDuRun(Run run) {
        Set<String> bruts = new HashSet<>();
        boolean connus = false;
        if (run.getId() != null) {
            Set<String> memorises = secretsInjectes.remove(run.getId());
            if (memorises != null) {
                bruts.addAll(memorises);
                connus = true;
            }
        }
        try {
            bruts.addAll(variableService.secretValues(run));
            connus = true;
        } catch (RuntimeException e) {
            LOG.warn("Run {} : lecture des secrets impossible ({})", run.getId(), e.toString());
        }
        if (!connus) {
            return null;
        }
        Set<String> secrets = new HashSet<>(bruts);
        bruts.forEach(s -> secrets.add(TemplateRenderer.echapperJson(s)));
        return secrets;
    }
}
