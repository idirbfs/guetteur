package com.homelab.app.scheduler.run.executors;

import com.homelab.app.web.RequeteInvalide;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.scheduler.ConnexionService;
import com.homelab.app.scheduler.ConnexionTester;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.ExecutorSupport;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.sorties.DeclarationDeSorties;
import com.homelab.app.scheduler.run.sql.SqlScriptParser;
import com.homelab.app.scheduler.run.sql.SqlStatement;
import com.homelab.app.scheduler.secrets.SecretProvider;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * Jobs SQL_SCRIPT : exécute un script sur la base d'une connexion JDBC de l'application du job.
 * Payload : {@code {"connexion":"nom","sql":"…","maxRows":100}}. Les variables sont liées en paramètres
 * ({@code :NOM}), jamais substituées dans le texte ; le mot de passe est lu par le {@link SecretProvider}
 * et masqué dans tout ce que le run conserve. Une transaction pour tout le script.
 */
@Component
@ConditionalOnProperty(name = "scheduler.sql.enabled", havingValue = "true")
public class SqlScriptExecutor extends ExecutorSupport implements RunExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(SqlScriptExecutor.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Taille maximale de sortie conservée par run (caractères). */
    private static final int MAX_OUTPUT = ExecutorSupport.SORTIE_MAX;
    private static final int MAX_ROWS_DEFAUT = 100;

    private final ConnexionService connexions;
    private final SecretProvider secrets;
    private final ExecutorService workers;
    /** État annulable par run (run id -> état), pour {@link #abort(Run)} : créé dès le début de l'exécution. */
    private final Map<Long, EtatRun> enCours = new ConcurrentHashMap<>();

    /** Annulation d'un run : drapeau (vérifié avant chaque instruction et avant le commit), instruction et connexion. */
    private static final class EtatRun {
        volatile boolean annule;
        volatile Statement instruction;
        volatile Connection connexion;
    }

    private final SchedulerProperties properties;

    public SqlScriptExecutor(RunStateService runState, SchedulerProperties properties,
                             VariableService variableService, ConnexionService connexions, SecretProvider secrets) {
        super(runState, variableService);
        this.properties = properties;
        this.connexions = connexions;
        this.secrets = secrets;
        // un hôte qui accepte la connexion TCP sans répondre ne doit pas bloquer un worker indéfiniment
        // (scheduler.sql.login-timeout-secondes)
        DriverManager.setLoginTimeout(properties.getSql().getLoginTimeoutSecondes());
        this.workers = Executors.newFixedThreadPool(Math.max(1, properties.getWorkerThreads()), r -> {
            Thread t = new Thread(r, "sql-executor");
            t.setDaemon(true);
            return t;
        });
        // une place par thread : un run ne passe RUNNING que s'il a un thread (#92)
        limiterAuxThreads(properties.getWorkerThreads());
    }

    @Override
    public JobType type() {
        return JobType.SQL_SCRIPT;
    }

    @Override
    public void dispatch(Run run) {
        if (!start(run)) {
            LOG.info("Run {} : CAS PENDING -> RUNNING perdu, aucun script SQL lancé", run.getId());
            return;
        }
        lancer(workers, run, () -> executer(run));
    }

    private void executer(Run run) {
        EtatRun etat = new EtatRun();
        if (run.getId() != null) {
            enCours.put(run.getId(), etat);
        }
        try {
            JsonNode spec = lirePayload(run.getJob().getTaskPayload());
            String nom = spec.path("connexion").asText("");
            String sql = spec.path("sql").asText("");
            if (nom.isBlank() || sql.isBlank()) {
                fail(run, null, "Payload SQL_SCRIPT invalide : champs « connexion » et « sql » obligatoires");
                return;
            }
            int maxRows = Math.max(1, spec.path("maxRows").asInt(MAX_ROWS_DEFAUT));
            Map<String, String> variables = variables(run);
            List<SqlStatement> instructions = SqlScriptParser.analyser(sql);
            // tout est vérifié AVANT de se connecter : un lien inconnu n'exécute rien
            for (SqlStatement instruction : instructions) {
                for (String param : instruction.params()) {
                    if (!variables.containsKey(param)) {
                        fail(run, null, "Variable inconnue : " + param);
                        return;
                    }
                }
            }
            Connexion connexion = connexions.resoudre(run, nom);
            if (connexion.getType() != ConnexionType.JDBC) {
                fail(run, null, "La connexion « " + nom + " » n'est pas de type JDBC");
                return;
            }
            Properties props = proprietes(connexion, mdp -> ajouterSecrets(run, Set.of(mdp)));
            String url = MAPPER.readTree(connexion.getOptions()).path("url").asText();
            int delai = properties.timeoutDe(run.getJob().getTimeoutSeconds());

            // échéance globale du script : le délai du job porte sur l'ensemble, pas sur chaque instruction
            long echeance = System.nanoTime() + TimeUnit.SECONDS.toNanos(delai);
            try (Connection conn = DriverManager.getConnection(url, props)) {
                etat.connexion = conn;
                verifierEtat(etat, echeance, delai);
                conn.setAutoCommit(false);
                StringBuilder sortie = new StringBuilder();
                boolean[] deborde = {false};
                java.util.List<String[]> premiere = new java.util.ArrayList<>(); // [libellés, valeurs] de la 1re ligne
                int capacite = MAX_OUTPUT + margeSecrets(run);
                Map<String, String> sorties = new java.util.LinkedHashMap<>();
                try {
                    for (SqlStatement instruction : instructions) {
                        verifierEtat(etat, echeance, delai);
                        executerInstruction(etat, conn, instruction, variables, echeance, maxRows, sortie, capacite,
                                deborde, premiere);
                    }
                    // sorties déclarées introuvables : le script est annulé (rollback) plutôt que validé à moitié
                    String manque = sortiesDeclarees(run.getJob().getSorties(), premiere, sorties);
                    if (manque != null) {
                        throw new SQLException(manque);
                    }
                    verifierEtat(etat, echeance, delai); // jamais de commit après un abort ou un délai dépassé
                    conn.commit();
                } catch (SQLException | RuntimeException e) {
                    annuler(conn);
                    throw e;
                }
                succeed(run, 0, "sql", sortie.toString(), MAX_OUTPUT, deborde[0], sorties);
            }
        } catch (Exception e) {
            fail(run, null, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
        } finally {
            if (run.getId() != null) {
                enCours.remove(run.getId());
            }
        }
    }

    private static JsonNode lirePayload(String payload) {
        try {
            JsonNode spec = MAPPER.readTree(payload == null ? "" : payload);
            if (spec != null && spec.isObject()) {
                return spec;
            }
        } catch (Exception e) {
            // traité ci-dessous
        }
        throw new RequeteInvalide("Payload SQL_SCRIPT invalide : JSON attendu {\"connexion\",\"sql\"}");
    }

    /**
     * Utilisateur, mot de passe (lu hors de la base) et propriétés du pilote. {@code surSecret} reçoit le mot
     * de passe AVANT toute connexion : un message d'erreur du pilote peut le reprendre, il doit rester masquable.
     */
    private Properties proprietes(Connexion connexion, Consumer<String> surSecret) throws Exception {
        connexions.verifierPourUsage(connexion); // options saines, secret propre à l'application, AVANT de le lire
        Properties props = new Properties();
        JsonNode driverProps = MAPPER.readTree(connexion.getOptions()).path("driverProps");
        driverProps.fields().forEachRemaining(e -> props.setProperty(e.getKey(), e.getValue().asText()));
        if (connexion.getUsername() != null) {
            props.setProperty("user", connexion.getUsername());
        }
        if (connexion.getSecretRef() != null && !connexion.getSecretRef().isBlank()) {
            String mdp = secrets.resolve(connexion.getSecretRef());
            surSecret.accept(mdp);
            props.setProperty("password", mdp);
        }
        return props;
    }

    /** Lève une SQLException si le run a été annulé ou si l'échéance globale est passée. */
    private static void verifierEtat(EtatRun etat, long echeance, int delai) throws SQLException {
        if (etat.annule) {
            throw new SQLException("Run annulé");
        }
        if (System.nanoTime() - echeance >= 0) {
            throw new SQLException("Délai dépassé (" + delai + " s)");
        }
    }

    private void executerInstruction(EtatRun etat, Connection conn, SqlStatement instruction,
                                     Map<String, String> variables, long echeance, int maxRows, StringBuilder sortie,
                                     int capacite, boolean[] deborde, java.util.List<String[]> premiere)
            throws SQLException {
        try (PreparedStatement ps = conn.prepareStatement(instruction.sql())) {
            long restantNs = echeance - System.nanoTime();
            ps.setQueryTimeout((int) Math.max(1, TimeUnit.NANOSECONDS.toSeconds(restantNs + 999_999_999L)));
            ps.setMaxRows(maxRows); // limite aussi ce que le pilote charge en mémoire
            etat.instruction = ps;
            if (etat.annule) {
                throw new SQLException("Run annulé");
            }
            for (int i = 0; i < instruction.params().size(); i++) {
                ps.setString(i + 1, variables.get(instruction.params().get(i)));
            }
            if (ps.execute()) {
                try (ResultSet rs = ps.getResultSet()) {
                    ecrireLignes(rs, maxRows, sortie, capacite, deborde, premiere);
                }
            } else {
                ajouter(sortie, ps.getUpdateCount() + " ligne(s) modifiée(s)\n", capacite, deborde);
            }
        }
    }

    /** En-tête puis au plus {@code maxRows} lignes, valeurs séparées par des tabulations. */
    private static void ecrireLignes(ResultSet rs, int maxRows, StringBuilder sortie, int capacite, boolean[] deborde,
                                     java.util.List<String[]> premiere) throws SQLException {
        ResultSetMetaData meta = rs.getMetaData();
        int colonnes = meta.getColumnCount();
        StringBuilder ligne = new StringBuilder();
        for (int c = 1; c <= colonnes; c++) {
            ligne.append(c > 1 ? "\t" : "").append(meta.getColumnLabel(c));
        }
        boolean capturer = premiere.isEmpty();
        String[] libelles = new String[colonnes];
        for (int c = 1; c <= colonnes; c++) {
            libelles[c - 1] = meta.getColumnLabel(c);
        }
        ajouter(sortie, ligne.append('\n').toString(), capacite, deborde);
        int n = 0;
        String[] valeursPremiere = new String[colonnes];
        while (n < maxRows && rs.next()) {
            ligne.setLength(0);
            for (int c = 1; c <= colonnes; c++) {
                String valeur = rs.getString(c);
                ligne.append(c > 1 ? "\t" : "").append(valeur == null ? "NULL" : valeur);
                if (capturer && n == 0) {
                    valeursPremiere[c - 1] = valeur == null ? "" : valeur;
                }
            }
            if (capturer && n == 0) {
                premiere.add(libelles);
                premiere.add(valeursPremiere);
            }
            ajouter(sortie, ligne.append('\n').toString(), capacite, deborde);
            n++;
        }
    }

    /**
     * Sorties déclarées ({@code NOM=colonne}, libellé sans casse ou rang 1-based) lues sur la première ligne du premier
     * résultat. Message d'échec si aucune ligne ou colonne introuvable (la déclaration est un contrat), nul sinon.
     */
    static String sortiesDeclarees(String declaration, java.util.List<String[]> premiere, Map<String, String> sorties) {
        Map<String, String> declarees = DeclarationDeSorties.analyser(declaration).variables();
        if (declarees.isEmpty()) {
            return null;
        }
        if (premiere.isEmpty()) {
            return "Sorties déclarées mais le script n'a retourné aucune ligne";
        }
        String[] libelles = premiere.get(0);
        String[] valeurs = premiere.get(1);
        for (Map.Entry<String, String> e : declarees.entrySet()) {
            int index = -1;
            String colonne = e.getValue();
            if (colonne.matches("[0-9]{1,3}")) {
                index = Integer.parseInt(colonne) - 1;
            } else {
                for (int i = 0; i < libelles.length; i++) {
                    if (libelles[i] != null && libelles[i].equalsIgnoreCase(colonne)) {
                        index = i;
                        break;
                    }
                }
            }
            if (index < 0 || index >= valeurs.length) {
                return "Sortie « " + e.getKey() + " » : colonne « " + colonne + " » introuvable dans le résultat";
            }
            sorties.put(e.getKey(), valeurs[index]);
        }
        return null;
    }

    /** Ajoute au tampon borné ; {@code deborde} passe à vrai si du texte est jeté. */
    private static void ajouter(StringBuilder sortie, String texte, int capacite, boolean[] deborde) {
        int place = capacite - sortie.length();
        if (place > 0) {
            sortie.append(texte, 0, Math.min(texte.length(), place));
        }
        if (texte.length() > place) {
            deborde[0] = true;
        }
    }

    private static void annuler(Connection conn) {
        try {
            conn.rollback();
        } catch (SQLException e) {
            LOG.warn("Rollback impossible : {}", e.toString());
        }
    }

    /** Ouvre la connexion JDBC et la valide ({@code isValid(5)}) ; le message ne contient jamais le secret. */
    public ConnexionTester.Resultat tester(Connexion connexion) {
        Set<String> lus = ConcurrentHashMap.newKeySet();
        try {
            Properties props = proprietes(connexion, lus::add);
            String url = MAPPER.readTree(connexion.getOptions()).path("url").asText();
            try (Connection conn = DriverManager.getConnection(url, props)) {
                return conn.isValid(5)
                        ? new ConnexionTester.Resultat(true, "Connexion JDBC établie")
                        : new ConnexionTester.Resultat(false, "La connexion JDBC n'est pas valide");
            }
        } catch (Exception e) {
            String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
            return new ConnexionTester.Resultat(false, redact(message, lus));
        }
    }

    /**
     * Annule le run : drapeau (le script ne démarre plus d'instruction et ne valide pas), annulation de
     * l'instruction en cours puis fermeture de la connexion (rollback par le serveur). Valable aussi avant
     * l'ouverture de la connexion.
     */
    @Override
    public boolean abort(Run run) {
        EtatRun etat = run.getId() == null ? null : enCours.get(run.getId());
        if (etat == null) {
            return false;
        }
        etat.annule = true;
        try {
            Statement instruction = etat.instruction;
            if (instruction != null) {
                instruction.cancel();
            }
        } catch (SQLException e) {
            LOG.warn("Run {} : annulation SQL impossible ({})", run.getId(), e.toString());
        }
        try {
            Connection connexion = etat.connexion;
            if (connexion != null) {
                connexion.close();
            }
        } catch (SQLException e) {
            LOG.warn("Run {} : fermeture de la connexion impossible ({})", run.getId(), e.toString());
        }
        return true;
    }
}
