package com.homelab.app.scheduler.run.executors;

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
import com.homelab.app.scheduler.run.TemplateRenderer;
import com.homelab.app.scheduler.run.email.ConfianceTls;
import com.homelab.app.scheduler.run.email.SocketsSuivis;
import com.homelab.app.scheduler.run.email.ValidateurDeCourriel;
import com.homelab.app.scheduler.secrets.SecretProvider;
import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import org.eclipse.angus.mail.smtp.SMTPTransport;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLSocketFactory;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.UnaryOperator;

/**
 * Jobs EMAIL : envoie un courrier par le serveur SMTP d'une connexion de l'application du job.
 * Payload : {@code {"connexion":"nom","to":["a@x.fr"],"cc":[],"bcc":[],"subject":"…","body":"…","html":false}}.
 * Spécification : {@code docs/superpowers/specs/2026-11-09-email-design.md}.
 *
 * <ul>
 *   <li>L'expéditeur vient de la connexion ({@code from}), jamais du job.</li>
 *   <li>Les {@code {{NOM}}} sont rendus champ par champ APRÈS lecture du JSON ; en HTML, les valeurs sont
 *       échappées dans le corps. Adresses et sujet refusent tout caractère de contrôle (anti-injection d'en-têtes).</li>
 *   <li>Le masquage de la sortie du run ne protège pas un courrier parti : un courrier qui contiendrait la valeur
 *       d'un secret (variable secrète, mot de passe de la connexion) est REFUSÉ avant toute connexion.</li>
 *   <li>Livraison « au moins une fois » : un envoi dont l'issue est incertaine est vu comme un échec et rejoué par
 *       les retries du moteur ; le destinataire peut alors recevoir le courrier deux fois.</li>
 * </ul>
 */
@Component
@ConditionalOnProperty(name = "scheduler.email.enabled", havingValue = "true")
public class EmailExecutor extends ExecutorSupport implements RunExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(EmailExecutor.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Plafonds : destinataires (to + cc + bcc), longueur du sujet et du corps (après rendu). */
    static final int MAX_DESTINATAIRES = 50;
    static final int MAX_SUJET = 255;
    static final int MAX_CORPS = 100_000;
    /** Longueur minimale d'un secret pour être recherché DANS un texte (évite qu'un secret de 1 caractère bloque tout). */
    private static final int SEUIL_RECHERCHE_SECRET = 4;
    private static final Set<String> CHAMPS = Set.of("connexion", "to", "cc", "bcc", "subject", "body", "html");

    private final ConnexionService connexions;
    private final SecretProvider secrets;
    private final VariableService variableService;
    private final TemplateRenderer renderer = new TemplateRenderer();
    private final SSLSocketFactory tls;
    private final ExecutorService workers;
    private final ScheduledThreadPoolExecutor gardeDuDelai;
    /** État annulable par run (run id -> état), pour {@link #abort(Run)} : créé dès le début de l'exécution. */
    private final Map<Long, EtatRun> enCours = new ConcurrentHashMap<>();

    /** Annulation d'un run : drapeaux (abort, délai global) et sockets à fermer. */
    private static final class EtatRun {
        volatile boolean annule;
        volatile boolean delaiDepasse;
        final SocketsSuivis sockets = new SocketsSuivis();
    }

    /** Courrier rendu et validé ; {@code substituees} : valeurs de variables placées dans le texte (contrôle des secrets). */
    private record Courrier(List<String> to, List<String> cc, List<String> bcc, String sujet, String corps,
                            boolean html, Set<String> substituees) {

        List<String> textes() {
            List<String> textes = new ArrayList<>(to);
            textes.addAll(cc);
            textes.addAll(bcc);
            textes.add(sujet);
            textes.add(corps);
            return textes;
        }
    }

    private final SchedulerProperties properties;

    public EmailExecutor(RunStateService runState, SchedulerProperties properties, VariableService variableService,
                         ConnexionService connexions, SecretProvider secrets) {
        super(runState, variableService);
        this.properties = properties;
        this.variableService = variableService;
        this.connexions = connexions;
        this.secrets = secrets;
        this.tls = ConfianceTls.fabrique(properties.getEmail().getCaFile());
        this.workers = Executors.newFixedThreadPool(Math.max(1, properties.getWorkerThreads()), r -> {
            Thread t = new Thread(r, "email-executor");
            t.setDaemon(true);
            return t;
        });
        // une place par thread : un run ne passe RUNNING que s'il a un thread (#92)
        limiterAuxThreads(properties.getWorkerThreads());
        this.gardeDuDelai = new ScheduledThreadPoolExecutor(1, r -> {
            Thread t = new Thread(r, "email-delai");
            t.setDaemon(true);
            return t;
        });
        this.gardeDuDelai.setRemoveOnCancelPolicy(true);
    }

    @Override
    public JobType type() {
        return JobType.EMAIL;
    }

    @Override
    public void dispatch(Run run) {
        if (!start(run)) {
            LOG.info("Run {} : CAS PENDING -> RUNNING perdu, aucun courrier envoyé", run.getId());
            return;
        }
        lancer(workers, run, () -> executer(run));
    }

    private void executer(Run run) {
        EtatRun etat = new EtatRun();
        if (run.getId() != null) {
            enCours.put(run.getId(), etat);
        }
        int delai = Math.max(1, run.getJob().getTimeoutSeconds() != null
                ? run.getJob().getTimeoutSeconds() : properties.getEmail().getTimeoutDefautSecondes());
        ScheduledFuture<?> garde = gardeDuDelai.schedule(() -> {
            etat.delaiDepasse = true;
            etat.sockets.fermerTout();
        }, delai, TimeUnit.SECONDS);
        String resume;
        try {
            JsonNode spec = lirePayload(run.getJob().getTaskPayload());
            String nom = spec.path("connexion").asText("");
            if (nom.isBlank()) {
                throw new IllegalArgumentException("Payload EMAIL invalide : champ « connexion » obligatoire");
            }
            Map<String, String> variables = variables(run);
            Courrier courrier = composer(spec, variables);
            Connexion connexion = connexions.resoudre(run, nom);
            if (connexion.getType() != ConnexionType.SMTP) {
                throw new IllegalArgumentException("La connexion « " + nom + " » n'est pas de type SMTP");
            }
            connexions.verifierPourUsage(connexion); // options saines, secret propre à l'application, AVANT de le lire
            String motDePasse = lireMotDePasse(connexion);
            if (motDePasse != null) {
                ajouterSecrets(run, Set.of(motDePasse)); // avant toute connexion
            }
            Set<String> secretsConnus = new HashSet<>(variableService.secretValues(run));
            if (motDePasse != null && !motDePasse.isEmpty()) {
                secretsConnus.add(motDePasse);
            }
            refuserSecrets(courrier, secretsConnus);
            resume = envoyer(etat, connexion, motDePasse, courrier, delai);
        } catch (Exception e) {
            fail(run, null, motifDEchec(e, etat, delai));
            return;
        } finally {
            garde.cancel(false);
            if (run.getId() != null) {
                enCours.remove(run.getId());
            }
        }
        // Hors du try : si l'enregistrement du résultat échoue, le courrier est PARTI et n'est jamais rejoué
        // (le run reste RUNNING puis est réconcilié DONE_KO, voir la spécification, §3.5).
        succeed(run, 0, "smtp", resume);
    }

    // ---------- payload, rendu, validation ----------

    private static JsonNode lirePayload(String payload) {
        JsonNode spec = null;
        try {
            spec = MAPPER.readTree(payload == null ? "" : payload);
        } catch (Exception e) {
            // traité ci-dessous
        }
        if (spec == null || !spec.isObject()) {
            throw new IllegalArgumentException("Payload EMAIL invalide : JSON attendu "
                    + "{\"connexion\",\"to\":[…],\"subject\",\"body\"}");
        }
        for (java.util.Iterator<String> noms = spec.fieldNames(); noms.hasNext(); ) {
            String champ = noms.next();
            if (!CHAMPS.contains(champ)) {
                throw new IllegalArgumentException("Payload EMAIL invalide : champ inconnu « " + champ
                        + " » (admis : connexion, to, cc, bcc, subject, body, html ; l'expéditeur vient de la connexion)");
            }
        }
        return spec;
    }

    /** Lit puis rend chaque champ, vérifie les plafonds et les caractères interdits. Aucun secret n'est connu ici. */
    private Courrier composer(JsonNode spec, Map<String, String> variables) {
        Set<String> substituees = new HashSet<>();
        UnaryOperator<String> relever = valeur -> {
            substituees.add(valeur);
            return valeur;
        };
        boolean html = false;
        if (spec.has("html")) {
            if (!spec.get("html").isBoolean()) {
                throw payloadInvalide("« html » doit être un booléen (true ou false)");
            }
            html = spec.get("html").asBoolean();
        }
        List<String> to = adressesBrutes(spec, "to");
        List<String> cc = adressesBrutes(spec, "cc");
        List<String> bcc = adressesBrutes(spec, "bcc");
        if (to.isEmpty()) {
            throw payloadInvalide("au moins un destinataire est obligatoire dans « to »");
        }
        int total = to.size() + cc.size() + bcc.size();
        if (total > MAX_DESTINATAIRES) {
            throw refus("plus de " + MAX_DESTINATAIRES + " destinataires (to + cc + bcc : " + total + ")");
        }
        List<String> aTo = rendreAdresses("to", to, variables, relever);
        List<String> aCc = rendreAdresses("cc", cc, variables, relever);
        List<String> aBcc = rendreAdresses("bcc", bcc, variables, relever);

        String sujet = renderer.renderTexte(texteObligatoire(spec, "subject"), variables, relever);
        if (sujet.isBlank()) {
            throw payloadInvalide("champ « subject » obligatoire (vide après rendu)");
        }
        if (sujet.length() > MAX_SUJET) {
            throw refus("Sujet trop long (" + sujet.length() + " caractères, maximum " + MAX_SUJET + ")");
        }
        String enTete = ValidateurDeCourriel.problemeDEnTete("sujet", sujet);
        if (enTete != null) {
            throw refus(enTete);
        }
        String brutCorps = spec.has("body") && !spec.get("body").isNull() ? texte(spec, "body") : "";
        String corps = renderer.renderTexte(brutCorps, variables,
                html ? valeur -> echapperHtml(relever.apply(valeur)) : relever);
        if (corps.length() > MAX_CORPS) {
            throw refus("Corps trop long (" + corps.length() + " caractères, maximum " + MAX_CORPS + ")");
        }
        return new Courrier(aTo, aCc, aBcc, sujet, corps, html, substituees);
    }

    private static List<String> adressesBrutes(JsonNode spec, String champ) {
        List<String> liste = new ArrayList<>();
        JsonNode noeud = spec.get(champ);
        if (noeud == null || noeud.isNull()) {
            return liste;
        }
        if (!noeud.isArray()) {
            throw payloadInvalide("« " + champ + " » doit être une liste d'adresses (tableau JSON)");
        }
        for (JsonNode element : noeud) {
            if (!element.isTextual()) {
                throw payloadInvalide("« " + champ + " » doit être une liste de chaînes");
            }
            liste.add(element.asText());
        }
        return liste;
    }

    private List<String> rendreAdresses(String champ, List<String> bruts, Map<String, String> variables,
                                        UnaryOperator<String> relever) {
        List<String> rendues = new ArrayList<>();
        for (int i = 0; i < bruts.size(); i++) {
            String adresse = renderer.renderTexte(bruts.get(i), variables, relever);
            String probleme = ValidateurDeCourriel.problemeDAdresse(adresse);
            if (probleme != null) {
                throw refus(champ + "[" + i + "] : " + probleme);
            }
            rendues.add(adresse);
        }
        return rendues;
    }

    private static String texteObligatoire(JsonNode spec, String champ) {
        if (!spec.has(champ) || spec.get(champ).isNull()) {
            throw payloadInvalide("champ « " + champ + " » obligatoire");
        }
        return texte(spec, champ);
    }

    private static String texte(JsonNode spec, String champ) {
        if (!spec.get(champ).isTextual()) {
            throw payloadInvalide("« " + champ + " » doit être une chaîne");
        }
        return spec.get(champ).asText();
    }

    /**
     * Refuse le courrier si une valeur de variable substituée est un secret du run (égalité exacte, sans seuil), ou si
     * un texte rendu contient la valeur d'un secret de {@value #SEUIL_RECHERCHE_SECRET} caractères ou plus. Les
     * messages ne reprennent jamais de valeur.
     */
    private static void refuserSecrets(Courrier courrier, Set<String> secrets) {
        for (String valeur : courrier.substituees()) {
            if (secrets.contains(valeur)) {
                throw refus("une variable secrète ne peut pas figurer dans un courrier "
                        + "(le masquage ne protège que la sortie du run, pas le courrier envoyé)");
            }
        }
        for (String texte : courrier.textes()) {
            for (String secret : secrets) {
                if (secret.length() >= SEUIL_RECHERCHE_SECRET && texte.contains(secret)) {
                    throw refus("le texte contient la valeur d'un secret (le courrier n'est pas envoyé)");
                }
            }
        }
    }

    private static String echapperHtml(String valeur) {
        StringBuilder sb = new StringBuilder(valeur.length() + 16);
        for (int i = 0; i < valeur.length(); i++) {
            char c = valeur.charAt(i);
            switch (c) {
                case '&' -> sb.append("&amp;");
                case '<' -> sb.append("&lt;");
                case '>' -> sb.append("&gt;");
                case '"' -> sb.append("&quot;");
                case '\'' -> sb.append("&#39;");
                default -> sb.append(c);
            }
        }
        return sb.toString();
    }

    private static IllegalArgumentException payloadInvalide(String message) {
        return new IllegalArgumentException("Payload EMAIL invalide : " + message);
    }

    private static IllegalArgumentException refus(String message) {
        return new IllegalArgumentException("Courrier refusé : " + message);
    }

    // ---------- connexion SMTP et envoi ----------

    private String lireMotDePasse(Connexion connexion) {
        return connexion.getSecretRef() == null || connexion.getSecretRef().isBlank()
                ? null : secrets.resolve(connexion.getSecretRef());
    }

    /**
     * Ouvre la session SMTP (connexion, TLS, authentification). Les délais de connexion, de lecture et d'écriture
     * valent {@code delai} secondes. Jamais de {@code mail.debug} (il imprimerait le mot de passe) ni de
     * {@code ssl.trust} (aucune acceptation aveugle de certificat).
     */
    private SMTPTransport ouvrir(Session[] sessionOut, Connexion connexion, String motDePasse, EtatRun etat, int delai)
            throws Exception {
        JsonNode options = MAPPER.readTree(connexion.getOptions());
        boolean ssl = options.path("ssl").asBoolean(false);
        boolean starttls = options.path("starttls").asBoolean(false);
        boolean compte = connexion.getUsername() != null && !connexion.getUsername().isBlank();
        int port = portEffectif(connexion, options);
        String ms = String.valueOf(Math.min(delai * 1000L, Integer.MAX_VALUE));

        Properties p = new Properties();
        p.put("mail.smtp.connectiontimeout", ms);
        p.put("mail.smtp.timeout", ms);
        p.put("mail.smtp.writetimeout", ms);
        p.put("mail.smtp.auth", String.valueOf(compte));
        p.put("mail.smtp.auth.mechanisms", "PLAIN LOGIN"); // jamais XOAUTH2 (le mot de passe y serait pris pour un jeton)
        p.put("mail.smtp.starttls.enable", String.valueOf(starttls));
        p.put("mail.smtp.starttls.required", String.valueOf(starttls)); // pas de repli en clair
        p.put("mail.smtp.ssl.enable", String.valueOf(ssl));
        p.put("mail.smtp.ssl.checkserveridentity", "true");
        p.put("mail.smtp.ssl.protocols", "TLSv1.2 TLSv1.3");
        p.put("mail.smtp.sendpartial", "false"); // destinataire refusé : rien n'est envoyé, personne ne reçoit
        p.put("mail.smtp.quitwait", "false");
        p.put("mail.smtp.socketFactory", etat.sockets.fabriqueClaire());
        p.put("mail.smtp.socketFactory.fallback", "false");
        p.put("mail.smtp.ssl.socketFactory", etat.sockets.fabriqueTls(tls));
        Session session = Session.getInstance(p);
        session.setDebug(false);
        sessionOut[0] = session;
        SMTPTransport transport = (SMTPTransport) session.getTransport("smtp");
        try {
            transport.connect(connexion.getHost(), port, compte ? connexion.getUsername() : null,
                    compte ? motDePasse : null);
        } catch (Exception e) {
            fermerSansErreur(transport);
            throw e;
        }
        return transport;
    }

    /** Port de la connexion, ou celui par défaut : 465 en TLS implicite, 587 avec STARTTLS, sinon 25. */
    private static int portEffectif(Connexion connexion, JsonNode options) {
        if (connexion.getPort() != null) {
            return connexion.getPort();
        }
        return options.path("ssl").asBoolean(false) ? 465 : options.path("starttls").asBoolean(false) ? 587 : 25;
    }

    private String envoyer(EtatRun etat, Connexion connexion, String motDePasse, Courrier courrier, int delai)
            throws Exception {
        JsonNode options = MAPPER.readTree(connexion.getOptions());
        String de = options.path("from").asText();
        Session[] session = new Session[1];
        SMTPTransport transport = ouvrir(session, connexion, motDePasse, etat, delai);
        try {
            if (etat.annule) {
                throw new IllegalStateException("Run annulé"); // le courrier n'est jamais envoyé
            }
            MimeMessage message = new MimeMessage(session[0]);
            message.setFrom(new InternetAddress(de, true));
            message.setRecipients(Message.RecipientType.TO, adresses(courrier.to()));
            message.setRecipients(Message.RecipientType.CC, adresses(courrier.cc()));
            message.setRecipients(Message.RecipientType.BCC, adresses(courrier.bcc()));
            message.setSentDate(new Date());
            message.setSubject(courrier.sujet(), "UTF-8");
            if (courrier.html()) {
                message.setContent(courrier.corps(), "text/html; charset=UTF-8");
            } else {
                message.setText(courrier.corps(), "UTF-8");
            }
            message.saveChanges();
            transport.sendMessage(message, message.getAllRecipients());
            // Le message est ACCEPTÉ : ce qui suit (réponse, QUIT) ne peut plus le transformer en échec.
            return "Courrier accepté par " + connexion.getHost() + ":" + portEffectif(connexion, options)
                    + " (à : " + courrier.to().size() + ", cc : " + courrier.cc().size() + ", cci : "
                    + courrier.bcc().size() + ") — sujet : « " + courrier.sujet() + " »"
                    + reponse(transport.getLastServerResponse());
        } finally {
            fermerSansErreur(transport);
        }
    }

    private static InternetAddress[] adresses(List<String> liste) throws MessagingException {
        InternetAddress[] resultat = new InternetAddress[liste.size()];
        for (int i = 0; i < resultat.length; i++) {
            resultat[i] = new InternetAddress(liste.get(i), true);
        }
        return resultat;
    }

    private static String reponse(String reponseDuServeur) {
        if (reponseDuServeur == null || reponseDuServeur.isBlank()) {
            return "";
        }
        String propre = reponseDuServeur.replaceAll("\\s+", " ").strip();
        return " — réponse : " + (propre.length() > 200 ? propre.substring(0, 200) + "…" : propre);
    }

    private static void fermerSansErreur(SMTPTransport transport) {
        try {
            transport.close();
        } catch (Exception e) {
            // après acceptation (ou échec déjà signalé) une erreur de fermeture n'a pas d'importance
        }
    }

    /** Message d'échec du run : annulation, délai ou texte de l'exception (le masquage des secrets vient après). */
    private static String motifDEchec(Exception e, EtatRun etat, int delai) {
        if (etat.annule) {
            return "Run annulé";
        }
        if (etat.delaiDepasse || estUnDelai(e)) {
            return "Délai dépassé (" + delai + " s)";
        }
        return description(e);
    }

    private static boolean estUnDelai(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause() == t ? null : t.getCause()) {
            if (t instanceof SocketTimeoutException) {
                return true;
            }
        }
        return false;
    }

    /**
     * Texte de l'exception et de ses causes (JavaMail range la cause réelle — refus {@code 550}, erreur de certificat,
     * connexion refusée — dans une exception chaînée dont le message de tête ne dit rien), sans doublon, borné.
     */
    private static String description(Throwable e) {
        List<String> messages = new ArrayList<>();
        int profondeur = 0;
        for (Throwable t = e; t != null && profondeur < 6; t = t.getCause() == t ? null : t.getCause(), profondeur++) {
            String message = t.getMessage() == null || t.getMessage().isBlank()
                    ? t.getClass().getSimpleName() : t.getMessage().replaceAll("\\s+", " ").strip();
            if (messages.stream().noneMatch(m -> m.contains(message))) {
                messages.add(message);
            }
        }
        String texte = String.join(" : ", messages);
        return texte.length() > 600 ? texte.substring(0, 600) + "…" : texte;
    }

    // ---------- test de connexion et abort ----------

    /** Se connecte, négocie le TLS et s'authentifie SANS envoyer de courrier ; le message ne contient jamais le secret. */
    public ConnexionTester.Resultat tester(Connexion connexion) {
        String motDePasse = null;
        EtatRun etat = new EtatRun();
        ScheduledFuture<?> garde = gardeDuDelai.schedule(() -> {
            etat.delaiDepasse = true;
            etat.sockets.fermerTout();
        }, properties.getEmail().getDelaiTestSecondes(), TimeUnit.SECONDS);
        try {
            connexions.verifierPourUsage(connexion);
            motDePasse = lireMotDePasse(connexion);
            SMTPTransport transport = ouvrir(new Session[1], connexion, motDePasse, etat, properties.getEmail().getDelaiTestSecondes());
            fermerSansErreur(transport);
            return new ConnexionTester.Resultat(true, motDePasse == null
                    ? "Connexion SMTP établie (sans authentification)"
                    : "Connexion SMTP établie, authentification réussie");
        } catch (Exception e) {
            String message = motifDEchec(e, etat, properties.getEmail().getDelaiTestSecondes());
            return new ConnexionTester.Resultat(false,
                    redact(message, motDePasse == null ? Set.of() : Set.of(motDePasse)));
        } finally {
            garde.cancel(false);
        }
    }

    /**
     * Annule le run : drapeau (le courrier n'est pas envoyé si l'abort précède l'envoi) puis fermeture des sockets, qui
     * libère un envoi bloqué. Limite : un courrier dont le corps est déjà parti peut être livré malgré l'abort.
     */
    @Override
    public boolean abort(Run run) {
        EtatRun etat = run.getId() == null ? null : enCours.get(run.getId());
        if (etat == null) {
            return false;
        }
        etat.annule = true;
        etat.sockets.fermerTout();
        return true;
    }
}
