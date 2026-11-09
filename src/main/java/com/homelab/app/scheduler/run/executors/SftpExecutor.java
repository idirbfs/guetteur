package com.homelab.app.scheduler.run.executors;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.ExecutorSupport;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.UnknownVariableException;
import com.homelab.app.scheduler.run.fichiers.ChampsPayload;
import com.homelab.app.scheduler.run.fichiers.CheminsLocaux;
import com.homelab.app.scheduler.run.ssh.AccesSsh;
import jakarta.annotation.PreDestroy;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.client.SftpClientFactory;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Jobs SFTP : transfert de fichiers vers/depuis une machine distante (connexion SSH de l'application du job).
 * Payload : {@code {"connexion":"srv","operation":"UPLOAD|DOWNLOAD|DELETE|LIST|MKDIR","local":"…","remote":"…",
 * "overwrite":false,"maxBytes":N,"maxEntries":N,"pattern":"*.csv","parents":false,"ignoreMissing":false}}.
 *
 * <p>Tout accès au système de fichiers LOCAL est confiné à {@code scheduler.sftp.local-root}
 * ({@link CheminsLocaux}) ; racine vide = type refusé. Les chemins distants sont des chaînes littérales du protocole
 * SFTP (aucun shell). {@code {{NOM}}} n'est rendu que dans {@code local}, {@code remote} et {@code pattern}, et la
 * validation des chemins a lieu APRÈS le rendu. Le délai global ({@code timeoutSeconds}) couvre connexion,
 * authentification et transfert : à son échéance, comme sur abort, la session est fermée.
 */
@Component
@ConditionalOnProperty(name = "scheduler.sftp.enabled", havingValue = "true")
public class SftpExecutor extends ExecutorSupport implements RunExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(SftpExecutor.class);

    /** Taille maximale de sortie conservée par run (caractères). */
    private static final int MAX_OUTPUT = 24_000;

    /** Nombre maximal d'entrées lues dans un répertoire pour un LIST (au-delà : échec, utiliser un motif). */
    private static final int MAX_LECTURE_REPERTOIRE = 200_000;

    private static final int TAILLE_TAMPON = 32 * 1024;

    private static final Set<String> CHAMPS = Set.of("connexion", "operation", "local", "remote", "overwrite",
            "maxBytes", "maxEntries", "pattern", "parents", "ignoreMissing");

    enum Operation { UPLOAD, DOWNLOAD, DELETE, LIST, MKDIR }

    /** Demande validée et rendue (variables substituées dans les chemins et le motif). */
    private record Demande(Operation operation, String connexion, String local, String remote, boolean overwrite,
                           Long maxBytes, Long maxEntries, String pattern, boolean parents, boolean ignoreMissing) {
    }

    /** Annulation et délai d'un run : drapeaux et session ouverte (fermée par abort comme par le délai). */
    private static final class EtatRun {
        volatile boolean annule;
        volatile boolean delaiDepasse;
        private volatile ClientSession session;

        void enregistrer(ClientSession s) {
            session = s;
            if (annule || delaiDepasse) {
                s.close(true); // abort ou délai arrivé avant que la session soit connue
            }
        }

        void fermer() {
            ClientSession s = session;
            if (s != null) {
                s.close(true);
            }
        }

        void controler() {
            if (annule) {
                throw new IllegalStateException("Run annulé");
            }
            if (delaiDepasse) {
                throw new IllegalStateException("Délai dépassé");
            }
        }
    }

    private final SchedulerProperties properties;
    private final AccesSsh acces;
    private final ExecutorService workers;
    private final ScheduledExecutorService gardeDuDelai;
    /** État annulable par run (run id -> état), pour {@link #abort(Run)} : créé dès le début de l'exécution. */
    private final Map<Long, EtatRun> enCours = new ConcurrentHashMap<>();

    public SftpExecutor(RunStateService runState, SchedulerProperties properties, VariableService variableService,
                        AccesSsh acces) {
        super(runState, variableService);
        this.properties = properties;
        this.acces = acces;
        this.workers = Executors.newFixedThreadPool(Math.max(1, properties.getWorkerThreads()), r -> {
            Thread t = new Thread(r, "sftp-executor");
            t.setDaemon(true);
            return t;
        });
        ScheduledThreadPoolExecutor garde = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "sftp-delai");
            t.setDaemon(true);
            return t;
        });
        garde.setRemoveOnCancelPolicy(true);
        this.gardeDuDelai = garde;
    }

    @PreDestroy
    void arreter() {
        workers.shutdownNow();
        gardeDuDelai.shutdownNow();
    }

    @Override
    public JobType type() {
        return JobType.SFTP;
    }

    /** Vrai tant que le run a une exécution en cours dans cette instance (tests, diagnostic). */
    public boolean estEnCours(Long runId) {
        return runId != null && enCours.containsKey(runId);
    }

    @Override
    public void dispatch(Run run) {
        if (!start(run)) {
            LOG.info("Run {} : CAS PENDING -> RUNNING perdu, aucun transfert SFTP lancé", run.getId());
            return;
        }
        // l'état est créé ici : un abort qui précède le démarrage du thread le trouve déjà
        EtatRun etat = new EtatRun();
        if (run.getId() != null) {
            enCours.put(run.getId(), etat);
        }
        workers.submit(() -> executer(run, etat));
    }

    private void executer(Run run, EtatRun etat) {
        int delai = Math.max(1, run.getJob().getTimeoutSeconds() != null ? run.getJob().getTimeoutSeconds() : 3600);
        ScheduledFuture<?> garde = null;
        try {
            Map<String, String> variables = variables(run);
            Demande demande = lireDemande(run.getJob().getTaskPayload(), variables);
            CheminsLocaux racine = CheminsLocaux.ouvrir(properties.getSftp().getLocalRoot());
            Path local = demande.local() == null ? null : racine.resoudre(demande.local()); // avant toute connexion
            AccesSsh.Cible cible = acces.preparer(run.getJob().getApplication().getId(), demande.connexion());
            if (cible.secret() != null) {
                ajouterSecrets(run, Set.of(cible.secret())); // avant toute connexion
            }
            garde = gardeDuDelai.schedule(() -> {
                etat.delaiDepasse = true;
                etat.fermer();
            }, delai, TimeUnit.SECONDS);
            String sortie;
            try (AccesSsh.Ouverte ouverte = AccesSsh.ouvrir(cible, delai, etat::enregistrer)) {
                etat.controler();
                SftpClient sftp = ouvrirSftp(ouverte.session());
                try {
                    etat.controler();
                    sortie = operer(demande, local, racine, sftp, etat);
                } finally {
                    fermerSilencieusement(sftp);
                }
            }
            etat.controler();
            succeed(run, 0, "sftp", sortie, MAX_OUTPUT, false);
        } catch (UnknownVariableException e) {
            rapporter(run, etat, 400, e, delai);
        } catch (Exception e) {
            rapporter(run, etat, null, e, delai);
        } finally {
            if (garde != null) {
                garde.cancel(false);
            }
            if (run.getId() != null) {
                enCours.remove(run.getId());
            }
        }
    }

    /**
     * Échec du run. Annulé par un opérateur : aucun rapport (le run est ABORTED par l'opérateur ; une tentative de
     * relance ici le ferait repartir). Délai : code 124, comme SSH.
     */
    private void rapporter(Run run, EtatRun etat, Integer code, Exception e, int delai) {
        try {
            if (etat.annule) {
                LOG.info("Run {} SFTP annulé", run.getId());
                return;
            }
            if (etat.delaiDepasse || causeDeDelai(e)) {
                fail(run, 124, "Délai dépassé (" + delai + " s)");
                return;
            }
            fail(run, code, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } catch (RuntimeException suite) {
            LOG.error("Run {} : échec du rapport d'erreur SFTP", run.getId(), suite);
        }
    }

    private static boolean causeDeDelai(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof TimeoutException) {
                return true;
            }
        }
        return false;
    }

    /** Ouvre le sous-système SFTP (version la plus haute négociée) ; surchargeable pour forcer une version en test. */
    protected SftpClient ouvrirSftp(ClientSession session) throws IOException {
        return SftpClientFactory.instance().createSftpClient(session);
    }

    private static void fermerSilencieusement(SftpClient sftp) {
        try {
            sftp.close();
        } catch (Exception e) {
            // la session est fermée juste après : une fermeture en échec ne change pas l'issue de l'opération
        }
    }

    // ---- lecture de la demande ----

    private static Demande lireDemande(String payload, Map<String, String> variables) {
        ChampsPayload champs = ChampsPayload.lire(payload, "SFTP", CHAMPS);
        String connexion = champs.texteObligatoire("connexion");
        String nomOperation = champs.texteObligatoire("operation");
        Operation operation;
        try {
            operation = Operation.valueOf(nomOperation);
        } catch (IllegalArgumentException e) {
            throw champs.invalide("opération inconnue « " + nomOperation
                    + " » (UPLOAD, DOWNLOAD, DELETE, LIST ou MKDIR attendus)");
        }
        String local = ChampsPayload.rendre(champs.texte("local"), variables);
        String remote = ChampsPayload.rendre(champs.texte("remote"), variables);
        String pattern = ChampsPayload.rendre(champs.texte("pattern"), variables);
        boolean aLocal = operation == Operation.UPLOAD || operation == Operation.DOWNLOAD;
        if (aLocal && (local == null || local.isBlank())) {
            throw champs.invalide("le champ « local » est obligatoire pour " + operation);
        }
        if (remote == null || remote.isBlank()) {
            throw champs.invalide("le champ « remote » est obligatoire pour " + operation);
        }
        if (ChampsPayload.contientCaractereDeControle(remote) || remote.length() > 4096) {
            throw champs.invalide("chemin distant avec caractère de contrôle ou trop long");
        }
        if (pattern != null) {
            if (operation != Operation.LIST) {
                throw champs.invalide("le champ « pattern » ne s'applique qu'à LIST");
            }
            if (pattern.isBlank() || pattern.contains("/") || ChampsPayload.contientCaractereDeControle(pattern)) {
                throw champs.invalide("motif invalide (nom de fichier glob attendu, sans « / »)");
            }
        }
        return new Demande(operation, connexion, aLocal ? local : null, remote,
                champs.booleen("overwrite", false), champs.entierPositif("maxBytes"),
                champs.entierPositif("maxEntries"), pattern, champs.booleen("parents", false),
                champs.booleen("ignoreMissing", false));
    }

    // ---- opérations ----

    private String operer(Demande d, Path local, CheminsLocaux racine, SftpClient sftp, EtatRun etat)
            throws IOException {
        return switch (d.operation()) {
            case UPLOAD -> televerser(d, local, sftp, etat);
            case DOWNLOAD -> telecharger(d, local, racine, sftp, etat);
            case DELETE -> supprimer(d, sftp);
            case LIST -> lister(d, sftp);
            case MKDIR -> creerRepertoire(d, sftp);
        };
    }

    private long plafond(Demande d) {
        long global = properties.getSftp().getMaxFileBytes();
        return d.maxBytes() == null ? global : Math.min(d.maxBytes(), global);
    }

    private String televerser(Demande d, Path local, SftpClient sftp, EtatRun etat) throws IOException {
        if (!Files.isRegularFile(local)) {
            throw new IllegalStateException("Fichier local introuvable : " + d.local());
        }
        long max = plafond(d);
        long taille = Files.size(local);
        if (taille > max) {
            throw new IllegalStateException("La taille du fichier local (" + taille + " octets) dépasse le maximum ("
                    + max + " octets)");
        }
        SftpClient.Attributes existant = statOuNull(sftp, d.remote());
        if (existant != null) {
            if (existant.isDirectory()) {
                throw new IllegalStateException("Le chemin distant est un répertoire : " + d.remote());
            }
            if (!d.overwrite()) {
                throw new IllegalStateException("Le fichier distant existe déjà : " + d.remote()
                        + " (« overwrite »: true pour l'écraser)");
            }
        }
        String partiel = d.remote() + ".part";
        long copies;
        try {
            try (InputStream in = Files.newInputStream(local);
                 OutputStream out = sftp.write(partiel, SftpClient.OpenMode.Write, SftpClient.OpenMode.Create,
                         SftpClient.OpenMode.Truncate)) {
                copies = copier(in, out, max, etat);
            }
            etat.controler();
            if (existant != null) {
                remplacer(sftp, partiel, d.remote());
            } else {
                sftp.rename(partiel, d.remote());
            }
        } catch (IOException | RuntimeException e) {
            try {
                sftp.remove(partiel);
            } catch (Exception ignore) {
                // meilleur effort : la session est peut-être déjà fermée
            }
            throw e;
        }
        return "UPLOAD " + d.local() + " -> " + d.remote() + " : " + copies + " octet(s)";
    }

    /** Remplace la cible : renommage avec écrasement (protocole v5+), sinon suppression puis renommage. */
    private static void remplacer(SftpClient sftp, String partiel, String cible) throws IOException {
        if (sftp.getVersion() >= 5) {
            sftp.rename(partiel, cible, SftpClient.CopyMode.Overwrite);
        } else {
            sftp.remove(cible); // non atomique : le protocole v3 n'écrase pas (limite documentée)
            sftp.rename(partiel, cible);
        }
    }

    private String telecharger(Demande d, Path local, CheminsLocaux racine, SftpClient sftp, EtatRun etat)
            throws IOException {
        SftpClient.Attributes distant = statOuNull(sftp, d.remote());
        if (distant == null) {
            throw new IllegalStateException("Fichier distant introuvable : " + d.remote());
        }
        if (distant.isDirectory()) {
            throw new IllegalStateException("Le chemin distant est un répertoire : " + d.remote());
        }
        long max = plafond(d);
        if (distant.getSize() > max) {
            throw new IllegalStateException("La taille du fichier distant (" + distant.getSize()
                    + " octets) dépasse le maximum (" + max + " octets)");
        }
        if (Files.exists(local, LinkOption.NOFOLLOW_LINKS)) {
            if (Files.isDirectory(local, LinkOption.NOFOLLOW_LINKS)) {
                throw new IllegalStateException("Le chemin local est un répertoire : " + d.local());
            }
            if (!d.overwrite()) {
                throw new IllegalStateException("Le fichier local existe déjà : " + d.local()
                        + " (« overwrite »: true pour l'écraser)");
            }
        }
        Files.createDirectories(local.getParent());
        Path cible = racine.resoudre(d.local()); // contrôle refait une fois les répertoires créés
        Path temporaire = cible.resolveSibling(".sftp-" + UUID.randomUUID() + ".part");
        long copies;
        try {
            try (InputStream in = sftp.read(d.remote());
                 OutputStream out = Files.newOutputStream(temporaire, StandardOpenOption.CREATE_NEW,
                         StandardOpenOption.WRITE)) {
                copies = copier(in, out, max, etat);
            }
            etat.controler();
            deplacer(temporaire, cible, d.overwrite());
        } finally {
            Files.deleteIfExists(temporaire);
        }
        return "DOWNLOAD " + d.remote() + " -> " + d.local() + " : " + copies + " octet(s)";
    }

    private static void deplacer(Path source, Path cible, boolean ecraser) throws IOException {
        if (!ecraser) {
            Files.move(source, cible); // échoue si la cible existe
            return;
        }
        try {
            Files.move(source, cible, StandardCopyOption.ATOMIC_MOVE);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, cible, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Copie bornée : s'arrête sur dépassement de {@code max}, d'abort ou de délai. */
    private static long copier(InputStream in, OutputStream out, long max, EtatRun etat) throws IOException {
        byte[] tampon = new byte[TAILLE_TAMPON];
        long total = 0;
        int lu;
        while ((lu = in.read(tampon)) >= 0) {
            etat.controler();
            total += lu;
            if (total > max) {
                throw new IllegalStateException("La taille du transfert dépasse le maximum (" + max + " octets)");
            }
            out.write(tampon, 0, lu);
        }
        return total;
    }

    private String supprimer(Demande d, SftpClient sftp) throws IOException {
        SftpClient.Attributes distant = statOuNull(sftp, d.remote());
        if (distant == null) {
            if (d.ignoreMissing()) {
                return "DELETE " + d.remote() + " : absent (ignoré)";
            }
            throw new IllegalStateException("Fichier distant introuvable : " + d.remote());
        }
        if (distant.isDirectory()) {
            throw new IllegalStateException("Le chemin distant est un répertoire (DELETE ne supprime que des fichiers) : "
                    + d.remote());
        }
        sftp.remove(d.remote());
        return "DELETE " + d.remote() + " : supprimé";
    }

    private String lister(Demande d, SftpClient sftp) throws IOException {
        PathMatcher filtre = d.pattern() == null ? null
                : FileSystems.getDefault().getPathMatcher("glob:" + d.pattern());
        long plafond = properties.getSftp().getMaxEntries();
        long max = Math.max(1, d.maxEntries() == null ? plafond : Math.min(d.maxEntries(), plafond));
        List<SftpClient.DirEntry> entrees = new ArrayList<>();
        int lues = 0;
        for (SftpClient.DirEntry e : sftp.readDir(d.remote())) {
            String nom = e.getFilename();
            if (nom.equals(".") || nom.equals("..")) {
                continue;
            }
            if (++lues > MAX_LECTURE_REPERTOIRE) {
                throw new IllegalStateException("Répertoire trop volumineux (plus de " + MAX_LECTURE_REPERTOIRE
                        + " entrées) : utiliser un motif ou un sous-répertoire");
            }
            if (filtre == null || filtre.matches(Path.of(assainir(nom)))) {
                entrees.add(e);
            }
        }
        entrees.sort(Comparator.comparing(SftpClient.DirEntry::getFilename));
        StringBuilder s = new StringBuilder(d.remote()).append(" : ").append(entrees.size()).append(" entrée(s)");
        if (entrees.size() > max) {
            s.append(", ").append(max).append(" affichée(s) (liste tronquée à ").append(max).append(')');
        }
        for (SftpClient.DirEntry e : entrees.subList(0, (int) Math.min(entrees.size(), max))) {
            SftpClient.Attributes a = e.getAttributes();
            char type = a.isDirectory() ? 'd' : a.isSymbolicLink() ? 'l' : '-';
            String date = a.getModifyTime() == null ? "-"
                    : a.getModifyTime().toInstant().truncatedTo(ChronoUnit.SECONDS).toString();
            s.append('\n').append(type).append(' ').append(a.getSize()).append(' ').append(date).append(' ')
                    .append(assainir(e.getFilename()));
        }
        return s.toString();
    }

    private String creerRepertoire(Demande d, SftpClient sftp) throws IOException {
        if (!d.parents()) {
            if (statOuNull(sftp, d.remote()) != null) {
                throw new IllegalStateException("Le chemin distant existe déjà : " + d.remote());
            }
            sftp.mkdir(d.remote());
            return "MKDIR " + d.remote() + " : créé";
        }
        boolean absolu = d.remote().startsWith("/");
        StringBuilder courant = new StringBuilder(absolu ? "/" : "");
        boolean cree = false;
        for (String segment : d.remote().split("/")) {
            if (segment.isEmpty()) {
                continue;
            }
            if (courant.length() > 0 && courant.charAt(courant.length() - 1) != '/') {
                courant.append('/');
            }
            courant.append(segment);
            SftpClient.Attributes existant = statOuNull(sftp, courant.toString());
            if (existant == null) {
                sftp.mkdir(courant.toString());
                cree = true;
            } else if (!existant.isDirectory()) {
                throw new IllegalStateException("« " + courant + " » n'est pas un répertoire");
            }
        }
        return "MKDIR " + d.remote() + (cree ? " : créé" : " : déjà présent");
    }

    /** Attributs du chemin distant, {@code null} s'il n'existe pas ; toute autre erreur est propagée. */
    private static SftpClient.Attributes statOuNull(SftpClient sftp, String chemin) throws IOException {
        try {
            return sftp.stat(chemin);
        } catch (SftpException e) {
            if (e.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE
                    || e.getStatus() == SftpConstants.SSH_FX_NO_SUCH_PATH) {
                return null;
            }
            throw e;
        }
    }

    /** Un nom de fichier distant est une donnée non fiable : pas de caractère de contrôle dans la sortie. */
    private static String assainir(String nom) {
        StringBuilder s = new StringBuilder(nom.length());
        nom.chars().forEach(c -> s.append(c < 0x20 || c == 0x7f ? '?' : (char) c));
        return s.toString();
    }

    /**
     * Annule le run : drapeau (aucune opération ne démarre ensuite) puis fermeture de la session. Limite : une
     * opération déjà acceptée par le serveur peut s'achever côté serveur ; seule la liaison est coupée, et un
     * fichier partiel côté distant ({@code .part}) est supprimé au mieux.
     */
    @Override
    public boolean abort(Run run) {
        EtatRun etat = run.getId() == null ? null : enCours.get(run.getId());
        if (etat == null) {
            return false;
        }
        etat.annule = true;
        etat.fermer();
        return true;
    }
}
