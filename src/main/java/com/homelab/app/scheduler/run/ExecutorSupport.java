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

    /** Remplace une valeur secrète dans tout texte conservé (même masque que les variables secrètes). */
    public static final String MASQUE = com.homelab.app.scheduler.VariableService.MASQUE;

    /**
     * Taille maximale (caractères) de la sortie conservée d'un run, commune à SHELL, SSH, SQL_SCRIPT, SFTP et aux agents
     * (contrat d'affichage : ne pas la rendre réglable sans revoir la colonne et l'écran des détails).
     */
    public static final int SORTIE_MAX = 24_000;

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
     * Places d'exécution (#92) : une par thread du pool de l'exécuteur. Un run ne passe RUNNING que s'il en obtient une,
     * et la garde jusqu'à la fin de son exécution : aucun run RUNNING n'attend dans une file mémoire. Nul = sans limite
     * (exécuteurs qui ne tiennent pas un thread pendant le run : FILE_WATCH, K8S, sous-chaînes, agents).
     */
    private java.util.concurrent.Semaphore places;

    /** Tentative en cours de chaque run lancé par {@link #lancer} : seuls ses résultats concluent le run (#93). */
    private final Map<Long, Integer> tentatives = new ConcurrentHashMap<>();

    /** Fins écrites par lot (#159) ; absente (exécuteur construit à la main dans les tests) = une transaction par fin. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private FileDeFins fileDeFins;

    /** À appeler par le constructeur d'un exécuteur qui occupe un thread pendant tout le run : {@code n} places. */
    protected void limiterAuxThreads(int n) {
        this.places = new java.util.concurrent.Semaphore(Math.max(1, n));
    }

    /** Places libres (le moteur ne prépare pas plus de démarrages par lot) ; sans limite : {@link Integer#MAX_VALUE}. */
    public int placesLibres() {
        java.util.concurrent.Semaphore p = places;
        return p == null ? Integer.MAX_VALUE : p.availablePermits();
    }

    /** Voir {@link RunExecutor#occupeUnePlace(Run)} : vrai par défaut (le run tient un thread du pool). */
    public boolean occupeUnePlace(Run run) {
        return true;
    }

    private void rendrePlace() {
        java.util.concurrent.Semaphore p = places;
        if (p != null) {
            p.release();
        }
    }

    /**
     * Exécute {@code corps} sur {@code pool} pour un run que {@link #start} vient de passer RUNNING, en gardant sa place
     * jusqu'à la fin. Juste avant d'exécuter, le thread relit le run (#93) : s'il n'est plus RUNNING ou plus à cette
     * instance (abort, réconciliation, vidange pendant le lancement), RIEN n'est exécuté. La tentative lue est retenue :
     * {@link #succeed} et {@link #fail} ne concluent que cette tentative-là.
     */
    protected void lancer(java.util.concurrent.ExecutorService pool, Run run, Runnable corps) {
        lancer(pool, run, corps, () -> { });
    }

    /** Comme {@link #lancer(java.util.concurrent.ExecutorService, Run, Runnable)} ; {@code siNonLance} défait ce que
     * l'exécuteur a préparé avant le lancement quand le run n'est finalement pas exécuté. */
    protected void lancer(java.util.concurrent.ExecutorService pool, Run run, Runnable corps, Runnable siNonLance) {
        try {
            pool.submit(() -> {
                try {
                    Integer tentative = runState.tentativeLancable(run.getId());
                    if (tentative == null) {
                        LOG.warn("Run {} n'est plus RUNNING pour cette instance au moment de l'exécuter : rien n'est lancé",
                                run.getId());
                        siNonLance.run();
                        return;
                    }
                    if (run.getId() != null) {
                        tentatives.put(run.getId(), tentative);
                    }
                    corps.run();
                } catch (RuntimeException e) {
                    LOG.error("Run {} : erreur inattendue de l'exécuteur", run.getId(), e);
                    fail(run, null, "Erreur interne de l'exécuteur : " + e.getClass().getSimpleName());
                } finally {
                    if (run.getId() != null) {
                        tentatives.remove(run.getId());
                    }
                    rendrePlace();
                }
            });
        } catch (java.util.concurrent.RejectedExecutionException e) {
            // pool arrêté (fin du contexte) : le run n'a jamais été exécuté, il repart PENDING sans perdre de tentative
            rendrePlace();
            siNonLance.run();
            LOG.warn("Run {} : pool de l'exécuteur arrêté, run remis PENDING", run.getId());
            runState.remettreEnAttenteSansLancement(run.getId());
        }
    }

    /** Tentative lancée par {@link #lancer} (relue en base juste avant l'exécution), sur le thread qui l'exécute ; sinon nul. */
    protected Integer tentativeLancee(Run run) {
        return run.getId() == null ? null : tentatives.get(run.getId());
    }

    /** Le CAS PENDING -> RUNNING passe par {@link #start} : le moteur peut le regrouper par lot avant le lancement. */
    public boolean demarrageParLot() {
        return true;
    }

    /**
     * Passe le run en RUNNING (CAS PENDING -> RUNNING). Renvoie {@code false} si le CAS est perdu
     * (run annulé, mis en attente ou déjà pris par une autre instance) : l'exécuteur ne doit alors
     * RIEN lancer.
     */
    protected boolean start(Run run) {
        boolean preDemarre = RunStateService.consommerPreDemarre(run.getId());
        java.util.concurrent.Semaphore p = occupeUnePlace(run) ? places : null;
        if (p != null && !p.tryAcquire()) {
            // aucune place : le run ne doit pas être RUNNING sans thread (#92). Démarré par lot : tentative annulée.
            if (preDemarre) {
                runState.remettreEnAttenteSansLancement(run.getId());
            }
            LOG.debug("Run {} : aucune place d'exécution libre, reste PENDING", run.getId());
            return false;
        }
        boolean ok;
        try {
            // CAS déjà commité par lot (RunStateService#markRunningLot) juste avant ce lancement, sinon CAS unitaire
            ok = preDemarre || runState.markRunning(run);
        } catch (RuntimeException e) {
            if (p != null) {
                rendrePlace();
            }
            throw e;
        }
        if (!ok && p != null) {
            rendrePlace();
        }
        return ok;
    }

    /**
     * Enregistre la référence de sortie d'un run encore RUNNING, par un UPDATE ciblé ({@link
     * RunStateService#referencerSiRunning}). Un exécuteur ne sauvegarde JAMAIS l'entité {@code run} qu'il
     * a reçue : elle a été lue avant le CAS PENDING -> RUNNING et son statut est périmé.
     *
     * @return faux si le run n'est plus RUNNING (rien n'est écrit)
     */
    protected boolean referencerSiRunning(Run run, String outputRef) {
        return runState.referencerSiRunning(run.getId(), outputRef);
    }

    /** Variables à injecter dans le run (prédéfinies, application, chaîne) ; mémorise ses secrets. */
    protected Map<String, String> variables(Run run) {
        Map<String, String> vars = variableService.resolve(run);
        if (run.getId() != null) {
            // fusion (et non remplacement) : les secrets ajoutés par ajouterSecrets restent masqués
            secretsInjectes.computeIfAbsent(run.getId(), id -> ConcurrentHashMap.newKeySet())
                    .addAll(variableService.secretValues(run));
        }
        return vars;
    }

    /**
     * Ajoute des valeurs secrètes (ex. mot de passe d'une connexion, lu hors de la base) à masquer dans
     * tout ce que le run conserve. À appeler AVANT toute connexion qui pourrait les faire apparaître.
     */
    protected void ajouterSecrets(Run run, java.util.Collection<String> valeurs) {
        if (run.getId() == null || valeurs == null) {
            return;
        }
        secretsInjectes.computeIfAbsent(run.getId(), id -> ConcurrentHashMap.newKeySet())
                .addAll(valeurs.stream().filter(v -> v != null && !v.isEmpty()).toList());
    }

    /**
     * Oublie les secrets mémorisés d'un run dont l'exécution continue sans nous (attente par poll) : ils sont relus
     * au contrôle suivant, et aucun secret ne reste en mémoire entre deux ticks. Sans effet après un succès ou un échec.
     */
    protected void oublierSecrets(Run run) {
        if (run.getId() != null) {
            secretsInjectes.remove(run.getId());
        }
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
        succeed(run, exitCode, outputRef, details, Integer.MAX_VALUE, false);
    }

    /**
     * Succès dont les détails sont limités à {@code maxDetails} caractères : le masquage porte sur
     * le texte COMPLET, la troncature vient ensuite (un secret à cheval sur la limite ne laisse
     * jamais son début visible). {@code fluxDeborde} : les détails sont un tampon de lecture plein
     * dont la suite a été jetée ; un début de secret coupé en fin de tampon est alors retiré.
     */
    protected void succeed(Run run, Integer exitCode, String outputRef, String details, int maxDetails,
                           boolean fluxDeborde) {
        Set<String> secrets = secretsDuRun(run);
        Integer tentative = run.getId() == null ? null : tentatives.get(run.getId());
        if (tentative != null) {
            String sortie = masquer(outputRef, secrets);
            String protege = proteger(details, secrets, maxDetails, fluxDeborde);
            // fin venue d'un fil d'exécution : écrite par lot avec les autres (#159), sinon dans sa propre transaction
            if (fileDeFins == null || !fileDeFins.deposer(new RunStateService.FinDeRun(run, exitCode, sortie, protege, tentative))) {
                runState.markTerminalTentative(run, tentative, RunStatus.DONE_OK, exitCode, sortie, protege);
            }
            return;
        }
        CollecteurFins fins = CollecteurFins.courant();
        if (fins != null) {
            // succès conclu pendant une passe d'avancement (poll) : écrit avec les autres fins de la passe (#147)
            fins.ajouter(new RunStateService.FinDeRun(run, exitCode, masquer(outputRef, secrets),
                    proteger(details, secrets, maxDetails, fluxDeborde)));
            return;
        }
        String sortie = masquer(outputRef, secrets);
        String protege = proteger(details, secrets, maxDetails, fluxDeborde);
        // hors passe et sans tentative connue (minuteur des jobs SIMULE) : par lot aussi, le run RUNNING est conclu
        if (fileDeFins == null || !fileDeFins.deposer(new RunStateService.FinDeRun(run, exitCode, sortie, protege))) {
            runState.markTerminal(run, RunStatus.DONE_OK, exitCode, sortie, protege);
        }
    }

    /**
     * Succès qui publie des sorties : les valeurs sont masquées de tout secret du run, enregistrées AVANT la transition
     * DONE_OK (les étapes aval les voient), puis le run passe en DONE_OK. Enregistrement impossible : le run échoue
     * (jamais un succès dont les sorties manquent).
     */
    protected void succeed(Run run, Integer exitCode, String outputRef, String details, int maxDetails,
                           boolean fluxDeborde, Map<String, String> sorties) {
        if (sorties != null && !sorties.isEmpty()) {
            Map<String, String> masquees = new java.util.LinkedHashMap<>();
            sorties.forEach((nom, valeur) -> masquees.put(nom, redactForRun(run, valeur)));
            try {
                variableService.enregistrerSorties(run, masquees);
            } catch (RuntimeException e) {
                LOG.warn("Run {} : enregistrement des sorties impossible ({})", run.getId(), e.toString());
                fail(run, null, "Enregistrement des sorties impossible");
                return;
            }
        }
        succeed(run, exitCode, outputRef, details, maxDetails, fluxDeborde);
    }

    /** Échec : le RunStateService gère les retries (run repassé en PENDING différé) ou le KO. */
    protected void fail(Run run, Integer exitCode, String details) {
        fail(run, exitCode, details, Integer.MAX_VALUE, false);
    }

    /** Échec avec détails limités à {@code maxDetails} caractères : voir {@link #succeed(Run, Integer, String, String, int, boolean)}. */
    protected void fail(Run run, Integer exitCode, String details, int maxDetails, boolean fluxDeborde) {
        String protege = proteger(details, secretsDuRun(run), maxDetails, fluxDeborde);
        Integer tentative = run.getId() == null ? null : tentatives.get(run.getId());
        if (tentative != null) {
            runState.handleFailureTentative(run, tentative, exitCode, protege);
            return;
        }
        runState.handleFailure(run, exitCode, protege);
    }

    /**
     * Masquage du texte complet (voir {@link #masquerFluxTronque} si le flux a débordé), puis coupe à
     * {@code max}. L'ordre compte : chaque « *** » raccourcit le texte, la coupe finale ne suffit
     * donc pas à éliminer la marge de lecture.
     */
    private static String proteger(String details, Set<String> secrets, int max, boolean fluxDeborde) {
        String masque = fluxDeborde && secrets != null
                ? masquerFluxTronque(details, secrets)
                : masquer(details, secrets);
        return couper(masque, max);
    }

    /**
     * Masquage d'un tampon de lecture dont la suite a été jetée, en trois temps (une seule passe
     * chacun, donc retrait borné) :
     * <ol>
     *   <li>retrait sur le texte BRUT du début de secret coupé en fin de tampon — sinon un secret
     *       contenu dans un autre (mot de passe dans une URL) serait masqué au milieu et le reste de
     *       l'URL ne serait plus reconnaissable comme début de secret ;</li>
     *   <li>{@link #redact} ;</li>
     *   <li>nouveau retrait sur le texte masqué : la première coupe peut avoir entamé un secret
     *       complet précédent (« xxabc », secrets abc/bcd : xxa puis xx).</li>
     * </ol>
     */
    public static String masquerFluxTronque(String brut, Set<String> secrets) {
        return retirerPrefixeFinal(redact(retirerPrefixeFinal(brut, secrets), secrets), secrets);
    }

    /**
     * Marge à lire au-delà d'une limite de conservation pour que {@link #redact} voie en entier un
     * secret commencé avant la limite : longueur du plus long secret mémorisé (formes échappées
     * comprises) moins 1. À appeler après {@link #variables(Run)}.
     */
    protected int margeSecrets(Run run) {
        Set<String> memorises = run.getId() == null ? null : secretsInjectes.get(run.getId());
        if (memorises == null) {
            return 0;
        }
        return memorises.stream()
                .mapToInt(s -> Math.max(s.length(), TemplateRenderer.echapperJson(s).length()) - 1)
                .max().orElse(0);
    }

    /**
     * Pour un texte DÉJÀ masqué issu d'un flux tronqué : retire de sa fin le plus long suffixe qui est
     * un préfixe propre (longueur 1 à longueur − 1) d'un des secrets — le début d'un secret coupé par
     * la limite de lecture, que {@link #redact} ne peut pas reconnaître. Les formes à prendre en
     * compte (échappées JSON…) doivent figurer dans {@code secrets}. À ne PAS appliquer à une sortie
     * complète : une fin qui ressemble au début d'un secret y est du texte légitime.
     */
    public static String retirerPrefixeFinal(String texte, Set<String> secrets) {
        if (texte == null || texte.isEmpty() || secrets == null) {
            return texte;
        }
        int plusLong = 0;
        for (String secret : secrets) {
            if (secret == null) {
                continue;
            }
            for (int k = Math.min(secret.length() - 1, texte.length()); k > plusLong; k--) {
                if (texte.regionMatches(texte.length() - k, secret, 0, k)) {
                    plusLong = k;
                    break;
                }
            }
        }
        return texte.substring(0, texte.length() - plusLong);
    }

    private static String couper(String text, int max) {
        return text == null || text.length() <= max ? text : text.substring(0, max);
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
     * Seules les formes fournies sont masquées : une valeur réencodée par le job (encodage URL,
     * base64, découpage…) n'est pas reconnue et reste visible. Toujours masquer AVANT de tronquer.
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
