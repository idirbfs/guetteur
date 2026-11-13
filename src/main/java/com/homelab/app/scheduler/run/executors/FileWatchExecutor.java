package com.homelab.app.scheduler.run.executors;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.ExecutorSupport;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.UnknownVariableException;
import com.homelab.app.scheduler.run.fichiers.AttenteFichier;
import com.homelab.app.scheduler.run.fichiers.AttenteFichier.Decision;
import com.homelab.app.scheduler.run.fichiers.AttenteFichier.Etat;
import com.homelab.app.scheduler.run.fichiers.AttenteFichier.Issue;
import com.homelab.app.scheduler.run.fichiers.AttenteFichier.Mode;
import com.homelab.app.scheduler.run.fichiers.AttenteFichier.Observation;
import com.homelab.app.scheduler.run.fichiers.ChampsPayload;
import com.homelab.app.scheduler.run.fichiers.CheminsLocaux;
import com.homelab.app.scheduler.run.ssh.AccesSsh;
import com.homelab.app.scheduler.run.ssh.EtatAnnulable;
import com.homelab.app.scheduler.run.ssh.OutilsSftp;
import jakarta.annotation.PreDestroy;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.regex.PatternSyntaxException;

/**
 * Jobs FILE_WATCH : attendent l'apparition ou la disparition d'un fichier, local (sous la racine confinée) ou distant
 * (connexion SSH de l'application, par SFTP). Payload : {@code {"connexion":"srv"(facultatif),"path":"…",
 * "pattern":"*.csv"(facultatif),"mode":"APPEARS|DISAPPEARS","stableSeconds":N}}.
 *
 * <p><b>Aucun thread n'attend.</b> Comme {@code K8sJobExecutor}, l'exécuteur s'appuie sur {@link #poll(Run)} : chaque
 * tick, le poll compare l'âge du run à son délai ({@code started_at + timeoutSeconds}) et, sinon, soumet UN contrôle
 * court au pool de workers (jamais deux à la fois pour un run) avant de rendre la main, sans aucune entrée-sortie. Le
 * contrôle observe le fichier, applique {@link AttenteFichier} et écrit l'état par un UPDATE ciblé
 * ({@link RunRepository#updateProgression}). L'état (empreinte de l'ensemble de fichiers, première observation,
 * dernière erreur) vit dans {@code run.output_ref} : l'attente survit à un redémarrage de l'ordonnanceur.
 *
 * <p>Erreurs : celles de configuration (connexion, secret, empreinte, authentification, chemin, variable, payload) font
 * échouer le run aussitôt ; celles du contrôle lui-même (réseau, serveur indisponible, délai du contrôle) sont
 * tolérées jusqu'au délai du job, la dernière étant reportée dans les détails. Une erreur n'est jamais une conclusion.
 * Les liens symboliques ne correspondent jamais à un fichier surveillé en local.
 */
@Component
@ConditionalOnProperty(name = "scheduler.filewatch.enabled", havingValue = "true")
public class FileWatchExecutor extends ExecutorSupport implements RunExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(FileWatchExecutor.class);

    private static final Set<String> CHAMPS = Set.of("connexion", "path", "pattern", "mode", "stableSeconds");

    /** Nombre maximal d'entrées lues dans un répertoire, et de fichiers correspondants retenus, par contrôle. */
    private static final int MAX_ENTREES = 200_000;
    private static final int MAX_CORRESPONDANTS = 10_000;

    /** Nombre de noms de fichiers cités dans les détails. */
    private static final int NOMS_CITES = 5;

    /** Longueur maximale d'un message d'erreur de contrôle conservé dans l'état. */
    private static final int MAX_ERREUR = 300;

    private static final String DEBUT = "Surveillance démarrée";

    /** Demande validée et rendue (variables substituées dans {@code path} et {@code pattern}). */
    private record Demande(String connexion, String path, String pattern, Mode mode, long stableSeconds) {

        String cible() {
            String base = (connexion == null ? "" : connexion + ":") + path;
            return pattern == null ? base : base + (path.endsWith("/") ? "" : "/") + pattern;
        }
    }

    private final SchedulerProperties properties;
    private final AccesSsh acces;
    private final RunRepository runRepository;
    private final ClockService clock;
    private final ExecutorService workers;
    private final ScheduledExecutorService gardeDuControle;
    /** Contrôles en cours (run id -> état annulable) : un seul par run, annulable par {@link #abort(Run)}. */
    private final Map<Long, EtatAnnulable> enCours = new ConcurrentHashMap<>();

    public FileWatchExecutor(RunStateService runState, SchedulerProperties properties, VariableService variableService,
                             AccesSsh acces, RunRepository runRepository, ClockService clock) {
        super(runState, variableService);
        this.properties = properties;
        this.acces = acces;
        this.runRepository = runRepository;
        this.clock = clock;
        this.workers = Executors.newFixedThreadPool(Math.max(1, properties.getWorkerThreads()), r -> {
            Thread t = new Thread(r, "filewatch-executor");
            t.setDaemon(true);
            return t;
        });
        ScheduledThreadPoolExecutor garde = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "filewatch-delai");
            t.setDaemon(true);
            return t;
        });
        garde.setRemoveOnCancelPolicy(true);
        this.gardeDuControle = garde;
    }

    @PreDestroy
    void arreter() {
        workers.shutdownNow();
        gardeDuControle.shutdownNow();
    }

    @Override
    public boolean sondeParPoll() {
        return true;
    }

    @Override
    public JobType type() {
        return JobType.FILE_WATCH;
    }

    /** Vrai tant qu'un contrôle de ce run est soumis ou en cours dans cette instance (tests, diagnostic). */
    public boolean estEnCours(Long runId) {
        return runId != null && enCours.containsKey(runId);
    }

    @Override
    public void dispatch(Run run) {
        if (!start(run)) {
            LOG.info("Run {} : CAS PENDING -> RUNNING perdu, aucune surveillance lancée", run.getId());
            return;
        }
        if (run.getId() == null) {
            return;
        }
        // nouvelle tentative : l'état de la précédente (fichier « déjà stable ») ne vaut plus rien
        runRepository.updateProgression(run.getId(), null, DEBUT);
        soumettre(run, null, DEBUT);
    }

    /**
     * Appelé à chaque tick pour un run RUNNING : sans entrée-sortie. Délai dépassé : échec. Sinon, un contrôle est
     * soumis s'il n'y en a pas déjà un en cours. Renvoie vrai quand l'état du run a changé (échec sur délai).
     */
    @Override
    public boolean poll(Run run) {
        if (run.getId() == null || enCours.containsKey(run.getId())) {
            return false;
        }
        int delai = delai(run);
        if (run.getStartedAt() != null && !clock.now().isBefore(run.getStartedAt().plusSeconds(delai))) {
            echouerSurDelai(run, delai);
            return true;
        }
        soumettre(run, run.getOutputRef(), run.getDetails());
        return false;
    }

    private boolean soumettre(Run run, String refActuelle, String detailsActuels) {
        EtatAnnulable etat = new EtatAnnulable();
        if (enCours.putIfAbsent(run.getId(), etat) != null) {
            return false;
        }
        try {
            workers.submit(() -> controler(run, refActuelle, detailsActuels, etat));
            return true;
        } catch (RejectedExecutionException e) {
            enCours.remove(run.getId()); // arrêt de l'application
            return false;
        }
    }

    private static int delai(Run run) {
        return Math.max(1, run.getJob().getTimeoutSeconds() != null ? run.getJob().getTimeoutSeconds() : 3600);
    }

    private void echouerSurDelai(Run run, int delai) {
        String cible = "(chemin non résolu)";
        Mode mode = Mode.APPEARS;
        try {
            Demande d = lireDemande(run.getJob().getTaskPayload(), variables(run), delai);
            cible = d.cible();
            mode = d.mode();
        } catch (RuntimeException e) {
            // payload devenu illisible : message générique
        }
        String message = (mode == Mode.APPEARS ? "Fichier non apparu avant le délai (" : "Fichier toujours présent après le délai (")
                + delai + " s) : " + cible;
        String erreur = AttenteFichier.lire(run.getOutputRef()).erreur();
        if (erreur != null) {
            message += " ; dernière erreur de contrôle : " + erreur;
        }
        fail(run, 124, message);
    }

    // ---- contrôle (thread worker) ----

    private void controler(Run run, String refActuelle, String detailsActuels, EtatAnnulable etat) {
        ScheduledFuture<?> garde = null;
        try {
            int delai = delai(run);
            Demande demande;
            CheminsLocaux racine = null;
            Path local = null;
            AccesSsh.Cible cible = null;
            try { // tout ce qui est préparation relève de la configuration : échec immédiat
                demande = lireDemande(run.getJob().getTaskPayload(), variables(run), delai);
                if (demande.connexion() == null) {
                    racine = CheminsLocaux.ouvrir(racineLocale());
                    local = racine.resoudre(demande.path());
                } else {
                    cible = acces.preparer(run.getJob().getApplication().getId(), demande.connexion());
                    if (cible.secret() != null) {
                        ajouterSecrets(run, Set.of(cible.secret())); // avant toute connexion
                    }
                }
            } catch (RuntimeException e) {
                echecDeConfiguration(run, e instanceof UnknownVariableException ? 400 : null, e);
                return;
            }

            int delaiControle = delaiDuControle(run, delai);
            garde = gardeDuControle.schedule(etat::expirer, delaiControle, TimeUnit.SECONDS);
            Map<String, Long> fichiers;
            try {
                fichiers = cible == null ? observerLocal(local, demande) : observerDistant(cible, demande, delaiControle, etat);
            } catch (AccesSsh.RefusPermanent e) {
                echecDeConfiguration(run, null, e);
                return;
            } catch (Exception e) {
                if (etat.annule()) {
                    LOG.info("Run {} : contrôle FILE_WATCH annulé", run.getId());
                    return;
                }
                String message = etat.delaiDepasse() || OutilsSftp.causeDeDelai(e)
                        ? "contrôle expiré (" + delaiControle + " s)"
                        : e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                enregistrerErreur(run, demande, refActuelle, detailsActuels, message);
                return;
            }
            if (etat.annule()) {
                return;
            }
            conclureOuContinuer(run, demande, refActuelle, detailsActuels, fichiers);
        } catch (RuntimeException e) {
            LOG.error("Run {} : contrôle FILE_WATCH en échec inattendu", run.getId(), e);
        } finally {
            if (garde != null) {
                garde.cancel(false);
            }
            oublierSecrets(run); // aucun secret en mémoire entre deux ticks
            enCours.remove(run.getId());
        }
    }

    private void echecDeConfiguration(Run run, Integer code, Exception e) {
        if (toujoursEnCours(run)) {
            fail(run, code, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        }
    }

    /** Le run a pu être terminé, annulé ou forcé pendant le contrôle : on ne rapporte alors plus rien. */
    private boolean toujoursEnCours(Run run) {
        return runRepository.findById(run.getId()).map(r -> r.getStatus() == RunStatus.RUNNING).orElse(false);
    }

    private void conclureOuContinuer(Run run, Demande d, String refActuelle, String detailsActuels,
                                     Map<String, Long> fichiers) {
        Observation observation = Observation.de(fichiers);
        Etat precedent = AttenteFichier.lire(refActuelle);
        Instant maintenant = clock.now();
        Decision decision = AttenteFichier.evaluer(d.mode(), d.stableSeconds(), precedent, observation,
                maintenant.toEpochMilli());
        if (decision.issue() == Issue.CONCLU) {
            if (toujoursEnCours(run)) {
                succeed(run, 0, "file-watch", conclusion(d, fichiers));
            }
            return;
        }
        enregistrer(run, refActuelle, detailsActuels, AttenteFichier.ecrire(decision.etat()),
                progression(d, fichiers.size()));
    }

    private void enregistrerErreur(Run run, Demande d, String refActuelle, String detailsActuels, String message) {
        String masque = redactForRun(run, message);
        if (masque != null && masque.length() > MAX_ERREUR) {
            masque = masque.substring(0, MAX_ERREUR) + "…";
        }
        Etat etat = AttenteFichier.lire(refActuelle).avecErreur(masque);
        enregistrer(run, refActuelle, detailsActuels, AttenteFichier.ecrire(etat),
                "En attente de " + d.cible() + " ; dernier contrôle en erreur : " + masque);
    }

    /** Écrit la progression seulement si elle a changé : pas d'écriture à chaque tick d'une attente qui n'évolue pas. */
    private void enregistrer(Run run, String refActuelle, String detailsActuels, String nouvelleRef, String details) {
        String masque = redactForRun(run, details);
        if (!Objects.equals(nouvelleRef, refActuelle) || !Objects.equals(masque, detailsActuels)) {
            runRepository.updateProgression(run.getId(), nouvelleRef, masque);
        }
    }

    private static String progression(Demande d, int nombre) {
        if (d.mode() == Mode.DISAPPEARS) {
            return "En attente de la disparition de " + d.cible() + " (" + nombre + " fichier(s) présent(s))";
        }
        if (nombre == 0) {
            return "En attente de l'apparition de " + d.cible() + " (aucun fichier correspondant)";
        }
        return "En attente de stabilité (" + d.stableSeconds() + " s) de " + d.cible() + " : " + nombre
                + " fichier(s) vu(s)";
    }

    private static String conclusion(Demande d, Map<String, Long> fichiers) {
        if (d.mode() == Mode.DISAPPEARS) {
            return "Fichier disparu : " + d.cible();
        }
        List<String> noms = new ArrayList<>();
        for (Map.Entry<String, Long> e : new TreeMap<>(fichiers).entrySet()) {
            if (noms.size() == NOMS_CITES) {
                noms.add("… (" + (fichiers.size() - NOMS_CITES) + " de plus)");
                break;
            }
            noms.add(OutilsSftp.assainir(e.getKey()) + " (" + e.getValue() + " octets)");
        }
        return "Fichier apparu : " + String.join(", ", noms)
                + (d.stableSeconds() > 0 ? ", stable depuis au moins " + d.stableSeconds() + " s" : "");
    }

    // ---- lecture de la demande ----

    private Demande lireDemande(String payload, Map<String, String> variables, int delai) {
        ChampsPayload champs = ChampsPayload.lire(payload, "FILE_WATCH", CHAMPS);
        String connexion = champs.texte("connexion");
        if (connexion != null && connexion.isBlank()) {
            throw champs.invalide("le champ « connexion » ne peut pas être vide (l'omettre pour une surveillance locale)");
        }
        champs.texteObligatoire("path");
        String path = ChampsPayload.rendre(champs.texte("path"), variables);
        if (path == null || path.isBlank() || ChampsPayload.contientCaractereDeControle(path) || path.length() > 4096) {
            throw champs.invalide("chemin vide, trop long ou avec caractère de contrôle");
        }
        String pattern = ChampsPayload.rendre(champs.texte("pattern"), variables);
        if (pattern != null) {
            if (pattern.isBlank() || pattern.contains("/") || ChampsPayload.contientCaractereDeControle(pattern)) {
                throw champs.invalide("motif invalide (nom de fichier glob attendu, sans « / »)");
            }
            try {
                FileSystems.getDefault().getPathMatcher("glob:" + pattern);
            } catch (PatternSyntaxException e) {
                throw champs.invalide("motif glob invalide");
            }
        }
        String nomMode = champs.texte("mode");
        Mode mode;
        try {
            mode = nomMode == null ? Mode.APPEARS : Mode.valueOf(nomMode);
        } catch (IllegalArgumentException e) {
            throw champs.invalide("mode inconnu « " + nomMode + " » (APPEARS ou DISAPPEARS attendus)");
        }
        Long stable = champs.entierPositifOuNul("stableSeconds");
        long stableSeconds = stable == null ? 0 : stable;
        if (stableSeconds >= delai) {
            throw champs.invalide("« stableSeconds » (" + stableSeconds + ") doit être inférieur au délai du job ("
                    + delai + " s)");
        }
        return new Demande(connexion, path, pattern, mode, stableSeconds);
    }

    private String racineLocale() {
        String propre = properties.getFilewatch().getLocalRoot();
        return propre == null || propre.isBlank() ? properties.getSftp().getLocalRoot() : propre;
    }

    /** Un contrôle dure au plus {@code check-timeout-seconds}, et jamais plus que ce qui reste du délai du job. */
    private int delaiDuControle(Run run, int delai) {
        long reste = run.getStartedAt() == null ? delai
                : Math.max(1, run.getStartedAt().plusSeconds(delai).getEpochSecond() - clock.now().getEpochSecond());
        return (int) Math.max(1, Math.min(properties.getFilewatch().getCheckTimeoutSeconds(), reste));
    }

    // ---- observation ----

    /** Fichiers ordinaires correspondants (nom -> taille) ; les liens symboliques ne comptent jamais. */
    private Map<String, Long> observerLocal(Path base, Demande d) throws IOException {
        Map<String, Long> trouves = new TreeMap<>();
        if (d.pattern() == null) {
            if (Files.isRegularFile(base, LinkOption.NOFOLLOW_LINKS)) {
                trouves.put(base.getFileName().toString(), Files.size(base));
            }
            return trouves;
        }
        if (!Files.isDirectory(base)) {
            return trouves; // le répertoire n'existe pas (encore)
        }
        int lues = 0;
        try (DirectoryStream<Path> flux = Files.newDirectoryStream(base, d.pattern())) {
            for (Path p : flux) {
                if (++lues > MAX_ENTREES) {
                    throw new IllegalStateException("répertoire trop volumineux (plus de " + MAX_ENTREES + " entrées)");
                }
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) {
                    trouves.put(p.getFileName().toString(), Files.size(p));
                    if (trouves.size() > MAX_CORRESPONDANTS) {
                        throw new IllegalStateException("trop de fichiers correspondent au motif (plus de "
                                + MAX_CORRESPONDANTS + ")");
                    }
                }
            }
        }
        return trouves;
    }

    private Map<String, Long> observerDistant(AccesSsh.Cible cible, Demande d, int delaiControle, EtatAnnulable etat)
            throws Exception {
        try (AccesSsh.Ouverte ouverte = AccesSsh.ouvrir(cible, delaiControle, etat::enregistrer)) {
            etat.controler();
            SftpClient sftp = SftpClientFactory.instance().createSftpClient(ouverte.session());
            try {
                etat.controler();
                return observerSftp(sftp, d);
            } finally {
                OutilsSftp.fermerSilencieusement(sftp);
            }
        }
    }

    private static Map<String, Long> observerSftp(SftpClient sftp, Demande d) throws IOException {
        Map<String, Long> trouves = new TreeMap<>();
        SftpClient.Attributes attributs = OutilsSftp.statOuNull(sftp, d.path());
        if (attributs == null) {
            return trouves;
        }
        if (d.pattern() == null) {
            if (attributs.isRegularFile()) {
                trouves.put(d.path().substring(d.path().lastIndexOf('/') + 1), attributs.getSize());
            }
            return trouves;
        }
        if (!attributs.isDirectory()) {
            return trouves;
        }
        var filtre = FileSystems.getDefault().getPathMatcher("glob:" + d.pattern());
        int lues = 0;
        for (SftpClient.DirEntry e : sftp.readDir(d.path())) {
            String nom = e.getFilename();
            if (nom.equals(".") || nom.equals("..")) {
                continue;
            }
            if (++lues > MAX_ENTREES) {
                throw new IllegalStateException("répertoire trop volumineux (plus de " + MAX_ENTREES + " entrées)");
            }
            if (e.getAttributes().isRegularFile() && filtre.matches(Path.of(OutilsSftp.assainir(nom)))) {
                trouves.put(nom, e.getAttributes().getSize());
                if (trouves.size() > MAX_CORRESPONDANTS) {
                    throw new IllegalStateException("trop de fichiers correspondent au motif (plus de "
                            + MAX_CORRESPONDANTS + ")");
                }
            }
        }
        return trouves;
    }

    /**
     * Annule le contrôle en cours : ferme sa session. Entre deux contrôles il n'y a rien à interrompre (renvoie faux) :
     * l'état du run est alors du ressort de l'opérateur ; un run ABORTED n'est plus interrogé par le tick.
     */
    @Override
    public boolean abort(Run run) {
        EtatAnnulable etat = run.getId() == null ? null : enCours.get(run.getId());
        if (etat == null) {
            return false;
        }
        etat.annuler();
        return true;
    }
}
