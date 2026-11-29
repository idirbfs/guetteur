package com.homelab.app.scheduler;

import com.homelab.app.web.RequeteInvalide;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.repository.ConnexionRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.scheduler.message.ConnexionKafka;
import com.homelab.app.scheduler.run.email.ValidateurDeCourriel;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.regex.Pattern;

/** Règles des connexions : résolution par nom, validation des options, jobs qui les référencent. */
@Service
public class ConnexionService {

    public static final Pattern NAME_PATTERN = Pattern.compile("[A-Za-z0-9_.-]{1,128}");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ConnexionRepository repository;
    private final JobRepository jobRepository;

    public ConnexionService(ConnexionRepository repository, JobRepository jobRepository) {
        this.repository = repository;
        this.jobRepository = jobRepository;
    }

    /**
     * Connexion nommée dans l'environnement de la chaîne de la production du run (et non celle du job : un run en vol
     * garde l'environnement de l'application qui l'exécute).
     *
     * @throws IllegalArgumentException si l'environnement n'a pas de connexion de ce nom
     */
    @Transactional(readOnly = true)
    public Connexion resoudre(Run run, String name) {
        Long environnement = repository.environnementDeLaProduction(run.getProduction().getId())
                .orElseThrow(() -> new RequeteInvalide("Environnement du run introuvable : connexion " + name));
        return resoudre(environnement, name);
    }

    /** @throws IllegalArgumentException si l'environnement ne peut pas utiliser de connexion de ce nom (propriétaire, partage ou globale) */
    @Transactional(readOnly = true)
    public Connexion resoudre(Long environmentId, String name) {
        Connexion c = repository.utilisablePar(name, environmentId)
                .orElseThrow(() -> new RequeteInvalide("Connexion introuvable : " + name + " (inexistante, ou non utilisable par l'environnement)"));
        org.hibernate.Hibernate.initialize(c.getEnvironment()); // code de l'environnement lu hors transaction
        return c;
    }

    /** Vrai si l'environnement peut utiliser une connexion de ce nom (propriétaire, partage ou globale). */
    @Transactional(readOnly = true)
    public boolean utilisable(Long environmentId, String name) {
        return repository.utilisablePar(name, environmentId).isPresent();
    }

    /**
     * Charge la connexion et son environnement dans une courte transaction, pour que le test réseau qui suit
     * ne retienne aucune connexion à la base de l'ordonnanceur.
     */
    @Transactional(readOnly = true)
    public Connexion pourTest(Long id) {
        Connexion c = repository.findById(id).orElse(null);
        if (c != null) {
            org.hibernate.Hibernate.initialize(c.getEnvironment());
        }
        return c;
    }

    /** Pilotes JDBC acceptés (préfixes d'URL) ; {@code jdbc:h2:} n'a de pilote que dans les tests. */
    private static final List<String> PILOTES = List.of("jdbc:postgresql:", "jdbc:mysql:", "jdbc:oracle:", "jdbc:h2:");

    /** Noms d'options qui désignent un secret : il ne doit jamais être stocké dans {@code options}. */
    private static final Pattern NOM_SECRET =
            Pattern.compile("(?i)password|passwd|pwd|secret|token|private.?key|passphrase");

    /**
     * Options de pilote qui chargent une classe, lisent ou écrivent un fichier, ou désérialisent des objets
     * (en minuscules) : interdites, un serveur ou une URL hostile pourrait en abuser depuis le pod.
     */
    private static final List<String> OPTIONS_INTERDITES = List.of(
            "allowloadlocalinfile", "allowlocalinfileinpath", "allowurlinlocalinfile", "autodeserialize",
            "socketfactory", "socketfactoryarg", "sslfactory", "sslfactoryarg", "sslhostnameverifier",
            "authenticationpluginclass", "authenticationpluginclassname", "loggerfile", "loggerlevel",
            "queryinterceptors", "statementinterceptors", "exceptioninterceptors",
            "connectionlifecycleinterceptors", "init");

    private static final Pattern URL_SECRET = Pattern.compile("(?i)[?&;,]\\s*(password|passwd|pwd)\\s*=");
    private static final Pattern URL_IDENTIFIANTS = Pattern.compile("//[^/@\\s]*:[^/@\\s]*@");
    private static final Pattern URL_OPTION_INTERDITE = Pattern.compile(
            "(?i)(?<![a-z0-9_.])(" + String.join("|", OPTIONS_INTERDITES) + ")\\s*=");

    /** Message du problème de la connexion demandée (nom, options JSON), nul si elle est valide. */
    public static String probleme(String name, ConnexionType type, String options) {
        if (name == null || !NAME_PATTERN.matcher(name).matches()) {
            return "Nom de connexion invalide (attendu : [A-Za-z0-9_.-]{1,128}) : " + name;
        }
        return problemeDOptions(type, options);
    }

    /** Problème des options (JSON, champs obligatoires, pas de secret, pas d'option de pilote dangereuse). */
    public static String problemeDOptions(ConnexionType type, String options) {
        JsonNode opts;
        try {
            opts = options == null || options.isBlank() ? null : MAPPER.readTree(options);
        } catch (Exception e) {
            return "Options : JSON invalide";
        }
        if (opts == null || !opts.isObject()) {
            return "Options obligatoires (objet JSON) pour une connexion " + type;
        }
        String secret = champSecret(opts);
        if (secret == null && opts.path("driverProps").isObject()) {
            secret = champSecret(opts.path("driverProps"));
        }
        if (secret != null) {
            return "Options : un secret ne doit pas figurer dans les options (champ « " + secret
                    + " »), utiliser secretRef";
        }
        if (type == ConnexionType.JDBC) {
            String url = opts.path("url").asText("");
            if (!url.startsWith("jdbc:")) {
                return "Options JDBC : le champ « url » (jdbc:…) est obligatoire";
            }
            String lower = url.toLowerCase(java.util.Locale.ROOT);
            if (PILOTES.stream().noneMatch(lower::startsWith)) {
                return "Pilote JDBC non autorisé (PostgreSQL, MySQL ou Oracle attendus)";
            }
            if (URL_SECRET.matcher(url).find() || URL_IDENTIFIANTS.matcher(url).find()) {
                return "Options : un mot de passe ne doit pas figurer dans l'URL, utiliser secretRef";
            }
            java.util.regex.Matcher m = URL_OPTION_INTERDITE.matcher(url);
            if (m.find()) {
                return "Option de pilote interdite : " + m.group(1);
            }
            JsonNode props = opts.path("driverProps");
            if (props.isObject()) {
                for (java.util.Iterator<String> noms = props.fieldNames(); noms.hasNext(); ) {
                    String nom = noms.next();
                    if (OPTIONS_INTERDITES.contains(nom.toLowerCase(java.util.Locale.ROOT))) {
                        return "Option de pilote interdite : " + nom;
                    }
                }
            }
        } else if (type == ConnexionType.KAFKA) {
            return ConnexionKafka.problemeDOptions(opts); // liste blanche stricte (voir ConnexionKafka)
        } else if (type == ConnexionType.SSH) {
            if (opts.path("hostKeySha256").asText("").isBlank()) {
                return "Options SSH : le champ « hostKeySha256 » (empreinte de la clé d'hôte) est obligatoire";
            }
        } else if (type == ConnexionType.SMTP) {
            return problemeDOptionsSmtp(opts);
        }
        return null;
    }

    /** Clés d'options SMTP admises : toute autre (faute de frappe, propriété JavaMail) est refusée. */
    private static final List<String> OPTIONS_SMTP = List.of("starttls", "ssl", "from");

    private static final Pattern HOTE_SMTP = Pattern.compile("[A-Za-z0-9.-]{1,253}|[0-9A-Fa-f:]{2,45}");

    /** Options d'une connexion SMTP : {@code starttls} et {@code ssl} (booléens exclusifs), {@code from} (adresse nue). */
    private static String problemeDOptionsSmtp(JsonNode opts) {
        for (java.util.Iterator<String> noms = opts.fieldNames(); noms.hasNext(); ) {
            String nom = noms.next();
            if (!OPTIONS_SMTP.contains(nom)) {
                return "Option SMTP inconnue : " + nom + " (admises : starttls, ssl, from)";
            }
        }
        for (String booleen : List.of("starttls", "ssl")) {
            if (opts.has(booleen) && !opts.get(booleen).isBoolean()) {
                return "Options SMTP : « " + booleen + " » doit être un booléen (true ou false)";
            }
        }
        if (opts.path("starttls").asBoolean(false) && opts.path("ssl").asBoolean(false)) {
            return "Options SMTP : « ssl » (TLS implicite) et « starttls » sont exclusifs";
        }
        JsonNode from = opts.path("from");
        if (!from.isTextual()) {
            return "Options SMTP : le champ « from » (adresse de l'expéditeur) est obligatoire";
        }
        String probleme = ValidateurDeCourriel.problemeDAdresse(from.asText());
        return probleme == null ? null : "Options SMTP : « from » invalide : " + probleme;
    }

    /**
     * Règles propres à une connexion SMTP qui dépassent les options : hôte et port valides, utilisateur et
     * référence du secret ensemble, et TLS obligatoire dès qu'il y a un compte (le mot de passe ne circule jamais
     * en clair). Nul pour les autres types ou si tout est valide. À appeler après {@link #problemeDOptions}.
     */
    public static String problemeDeSmtp(ConnexionType type, String host, Integer port, String username,
                                        String secretRef, String options) {
        if (type != ConnexionType.SMTP) {
            return null;
        }
        if (host == null || !HOTE_SMTP.matcher(host).matches()) {
            return "Connexion SMTP : l'hôte (« host ») est obligatoire (nom DNS ou adresse IP, sans espace)";
        }
        if (port != null && (port < 1 || port > 65535)) {
            return "Connexion SMTP : port invalide (1 à 65535) : " + port;
        }
        boolean compte = username != null && !username.isBlank();
        boolean secret = secretRef != null && !secretRef.isBlank();
        if (compte != secret) {
            return "Connexion SMTP : l'utilisateur et la référence du secret (mot de passe) vont ensemble : "
                    + "les deux, ou aucun";
        }
        if (compte) {
            String enTete = ValidateurDeCourriel.problemeDEnTete("utilisateur", username);
            if (enTete != null) {
                return "Connexion SMTP : " + enTete;
            }
            try {
                JsonNode opts = MAPPER.readTree(options == null ? "" : options);
                if (!opts.path("starttls").asBoolean(false) && !opts.path("ssl").asBoolean(false)) {
                    return "Connexion SMTP : un compte exige TLS (« starttls » ou « ssl » dans les options) : "
                            + "le mot de passe ne circule jamais en clair";
                }
            } catch (Exception e) {
                return "Options : JSON invalide";
            }
        }
        return null;
    }

    /**
     * Contrôles qui croisent plusieurs champs de la connexion (aujourd'hui KAFKA : serveur d'amorçage,
     * identifiant, référence du secret) ; nul si elle est cohérente ou si le type n'en a pas.
     */
    public static String problemeDeChamps(ConnexionType type, String host, Integer port, String username,
                                          String secretRef, String options) {
        return type == ConnexionType.KAFKA
                ? ConnexionKafka.problemeDeChamps(host, port, username, secretRef, options)
                : null;
    }

    private static String champSecret(JsonNode objet) {
        for (java.util.Iterator<String> noms = objet.fieldNames(); noms.hasNext(); ) {
            String nom = noms.next();
            if (NOM_SECRET.matcher(nom).find()) {
                return nom;
            }
        }
        return null;
    }

    /** Préfixes de variables d'environnement du pod qui appartiennent à l'ordonnanceur (base, Spring, JVM, Kubernetes). */
    private static final java.util.List<String> PREFIXES_ENV_RESERVES = java.util.List.of(
            "DB_", "SPRING_", "SCHEDULER_", "KUBERNETES_", "JAVA_", "JDK_", "AWS_", "KEYCLOAK_");

    /**
     * Une référence de secret n'est valable que pour l'environnement de la connexion : le nom du secret
     * (variable d'environnement, ou partie avant « / » pour Kubernetes) commence par le code de l'environnement
     * suivi de « - » ou « _ », ou par le préfixe hérité de l'ancien regroupement (si la connexion en porte un).
     * Sans cela, un opérateur d'un environnement pourrait lire le secret d'un autre.
     */
    public static String problemeDeReference(String codeEnvironnement, String prefixeHerite, String secretRef) {
        if (secretRef == null || secretRef.isBlank()) {
            return null;
        }
        int barre = secretRef.indexOf('/');
        String nom = (barre < 0 ? secretRef : secretRef.substring(0, barre)).toLowerCase(java.util.Locale.ROOT);
        String code = codeEnvironnement.toLowerCase(java.util.Locale.ROOT);
        // référence de type « variable d'environnement » (sans « / ») : jamais une variable de l'ordonnanceur lui-même
        // (un environnement de code « DB » ne doit pas pouvoir lire DB_PASSWORD, ni « SPRING » les réglages Spring)
        String env = nom.replace('-', '_').toUpperCase(java.util.Locale.ROOT);
        if (barre < 0 && PREFIXES_ENV_RESERVES.stream().anyMatch(env::startsWith)) {
            return "Référence de secret refusée : « " + secretRef + " » désigne une variable de l'ordonnanceur lui-même";
        }
        if (nom.startsWith(code + "-") || nom.startsWith(code + "_")) {
            return null;
        }
        if (prefixeHerite != null && !prefixeHerite.isBlank()) {
            String herite = prefixeHerite.toLowerCase(java.util.Locale.ROOT);
            if (nom.startsWith(herite + "-") || nom.startsWith(herite + "_")) {
                return null;
            }
        }
        return "Référence de secret hors de l'environnement : le nom du secret doit commencer par « "
                + codeEnvironnement + "- » ou « " + codeEnvironnement + "_ » (" + secretRef + ")";
    }

    /**
     * Contrôle d'usage, refait à CHAQUE run et test (une connexion peut avoir été créée hors de l'API) :
     * options saines et référence de secret propre à l'environnement.
     *
     * @throws IllegalArgumentException avec le message du problème
     */
    public void verifierPourUsage(Connexion connexion) {
        String probleme = problemeDOptions(connexion.getType(), connexion.getOptions());
        if (probleme == null) {
            probleme = problemeDeSmtp(connexion.getType(), connexion.getHost(), connexion.getPort(),
                    connexion.getUsername(), connexion.getSecretRef(), connexion.getOptions());
        }
        if (probleme == null) {
            probleme = problemeDeReference(prefixeDeSecret(connexion), connexion.getPrefixeSecretHerite(),
                    connexion.getSecretRef());
        }
        if (probleme == null) {
            probleme = problemeDeChamps(connexion.getType(), connexion.getHost(), connexion.getPort(),
                    connexion.getUsername(), connexion.getSecretRef(), connexion.getOptions());
        }
        if (probleme != null) {
            throw new RequeteInvalide(probleme);
        }
    }

    /** Types de job dont le payload JSON désigne une connexion par son nom (FILE_WATCH : champ facultatif). */
    private static final java.util.Set<JobType> TYPES_A_CONNEXION = java.util.EnumSet.of(JobType.SQL_SCRIPT,
            JobType.SSH, JobType.MESSAGE, JobType.EMAIL, JobType.SFTP, JobType.FILE_WATCH);

    /**
     * Préfixe obligatoire du nom du secret : le code de l'environnement propriétaire ; une connexion globale ou partagée
     * (sans propriétaire) porte le sien, son nom (#281) : aucun environnement ne peut lire le secret d'un autre.
     */
    public static String prefixeDeSecret(Connexion connexion) {
        return connexion.getEnvironment() != null ? connexion.getEnvironment().getCode() : connexion.getName();
    }

    /** Noms des jobs à connexion (SQL_SCRIPT, SSH, MESSAGE, EMAIL, SFTP, FILE_WATCH), de tous les environnements, dont le payload JSON désigne cette connexion. */
    @Transactional(readOnly = true)
    public List<String> jobsReferencant(Connexion connexion) {
        return jobRepository.findByTypeIn(TYPES_A_CONNEXION).stream()
                .filter(j -> reference(j, connexion.getName()))
                .map(Job::getName)
                .toList();
    }

    private static boolean reference(Job job, String nomConnexion) {
        try {
            JsonNode payload = MAPPER.readTree(job.getTaskPayload() == null ? "" : job.getTaskPayload());
            return nomConnexion.equals(payload.path("connexion").asText(null));
        } catch (Exception e) {
            return false; // payload non JSON : ne référence rien
        }
    }
}
