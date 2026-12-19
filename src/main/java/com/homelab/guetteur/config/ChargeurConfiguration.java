package com.homelab.guetteur.config;

import static java.util.Map.entry;

import java.io.IOException;
import java.util.function.BiConsumer;
import java.util.Locale;
import java.util.LinkedHashSet;
import java.util.IdentityHashMap;
import java.util.EnumMap;
import java.util.Arrays;
import java.time.MonthDay;
import java.time.LocalDate;
import java.time.DayOfWeek;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/** Lit des fichiers d'objets Nagios/Shinken. Tout ce qui n'est pas géré est refusé et nommé, jamais ignoré. */
public final class ChargeurConfiguration {
    private static final String REGISTER = "register";
    private static final String HOST_NAME = "host_name";
    private static final String HOSTGROUP_NAME = "hostgroup_name";
    private static final String SERVICE_DESCRIPTION = "service_description";
    private static final String CONTACTS = "contacts";
    private static final String CONTACT_GROUPS = "contact_groups";
    private static final String NOTIFICATION_INTERVAL = "notification_interval";
    private static final String NOTIFICATION_PERIOD = "notification_period";
    private static final String POLLER_TAG = "poller_tag";
    private static final String ALIAS = "alias";
    private static final String SERVICE = "service";
    private static final String HOSTGROUP = "hostgroup";
    private static final String MEMBERS = "members";
    private static final String SERVICEGROUP = "servicegroup";
    private static final String SERVICEGROUP_NAME = "servicegroup_name";
    private static final String CONTACT = "contact";
    private static final String HOST_NOTIFICATION_COMMANDS = "host_notification_commands";
    private static final String SERVICE_NOTIFICATION_COMMANDS = "service_notification_commands";
    private static final String CONTACTGROUP = "contactgroup";
    private static final String CONTACTGROUP_NAME = "contactgroup_name";
    private static final String TIMEPERIOD = "timeperiod";
    private static final String GROUPE_DE_CONTACTS = "groupe de contacts";


    private static final Set<String> COMMUNES = Set.of("use", "name", REGISTER);
    private static final Set<String> ESCALADE = Set.of(HOST_NAME, HOSTGROUP_NAME, SERVICE_DESCRIPTION,
            CONTACTS, CONTACT_GROUPS, "first_notification", "last_notification", NOTIFICATION_INTERVAL,
            "escalation_period", "escalation_options");
    private static final Set<String> DEPENDANCE = Set.of(HOST_NAME, HOSTGROUP_NAME, SERVICE_DESCRIPTION,
            "dependent_host_name", "dependent_hostgroup_name", "dependent_service_description",
            "execution_failure_criteria", "notification_failure_criteria", "inherits_parent");
    private static final Set<String> SUPERVISION = Set.of(HOST_NAME, "check_command", "check_interval",
            "retry_interval", "max_check_attempts", "check_period", CONTACTS, CONTACT_GROUPS,
            NOTIFICATION_INTERVAL, "first_notification_delay", NOTIFICATION_PERIOD, "notification_options",
            "notifications_enabled", "flap_detection_enabled", "low_flap_threshold", "high_flap_threshold",
            "check_freshness", "freshness_threshold", "active_checks_enabled", "passive_checks_enabled", "notes",
            "notes_url", "action_url", POLLER_TAG);
    private static final List<String> JOURS = List.of("monday", "tuesday", "wednesday", "thursday", "friday",
            "saturday", "sunday");
    private static final Map<String, Set<String>> DIRECTIVES = Map.ofEntries(
            entry("command", Set.of("command_name", "command_line")),
            entry("host", union(SUPERVISION, Set.of(ALIAS, "address", "hostgroups", "parents"))),
            entry(SERVICE, union(SUPERVISION, Set.of(SERVICE_DESCRIPTION, HOSTGROUP_NAME, "servicegroups"))),
            entry(HOSTGROUP, Set.of(HOSTGROUP_NAME, ALIAS, MEMBERS, "hostgroup_members")),
            entry(SERVICEGROUP, Set.of(SERVICEGROUP_NAME, ALIAS, MEMBERS, "servicegroup_members")),
            entry(CONTACT, Set.of("contact_name", ALIAS, "email", "pager", "contactgroups",
                    "host_notification_period", "service_notification_period", "host_notification_options",
                    "service_notification_options", HOST_NOTIFICATION_COMMANDS, SERVICE_NOTIFICATION_COMMANDS,
                    "host_notifications_enabled", "service_notifications_enabled", "can_submit_commands")),
            entry(CONTACTGROUP, Set.of(CONTACTGROUP_NAME, ALIAS, MEMBERS, "contactgroup_members")),
            // les directives d'une période sont des jours et des dates, contrôlés à l'assemblage
            entry(TIMEPERIOD, Set.<String>of()),
            entry("hostescalation", ESCALADE), entry("serviceescalation", ESCALADE),
            entry("hostdependency", DEPENDANCE), entry("servicedependency", DEPENDANCE));

    private static Set<String> union(Set<String> a, Set<String> b) {
        var u = new HashSet<>(a);
        u.addAll(b);
        return Set.copyOf(u);
    }

    private static final Pattern DEFINITION = Pattern.compile("define\\s+(\\w+)\\s*\\{");
    private static final Pattern RESSOURCE = Pattern.compile("(\\$USER\\d+\\$)\\s*=\\s*(.*)");
    private static final Pattern MACRO = Pattern.compile("\\$([A-Z0-9_]*)\\$");

    private static final List<String> MOIS = List.of("january", "february", "march", "april", "may", "june", "july",
            "august", "september", "october", "november", "december");
    private static final Pattern PLAGE = Pattern.compile("(\\d{1,2}):(\\d{2})-(\\d{1,2}):(\\d{2})");

    private record Objet(String type, String origine, Map<String, String> directives) {
    }

    private record Brouillon(String nom, String alias, Set<String> membres) {
    }

    private final List<Objet> objets = new ArrayList<>();
    private final Map<String, String> ressources = new HashMap<>();
    private final Map<String, Objet> modeles = new HashMap<>();
    private final Map<String, List<String>> commandes = new HashMap<>();
    private final Map<String, PeriodeHoraire> periodes = new LinkedHashMap<>();
    private final Map<String, Brouillon> groupesHotes = new LinkedHashMap<>();
    private final Map<String, Brouillon> groupesServices = new LinkedHashMap<>();
    private final Map<String, Brouillon> groupesContacts = new LinkedHashMap<>();
    private final Map<String, Configuration.Contact> contacts = new LinkedHashMap<>();
    private final Map<String, Configuration.Supervise> hotes = new LinkedHashMap<>();
    private final Map<String, Configuration.Supervise> services = new LinkedHashMap<>();
    private final Map<String, Map<String, String>> variablesHotes = new HashMap<>();
    private final Map<Configuration.Supervise, Objet> origines = new IdentityHashMap<>();
    private final List<Configuration.Escalade> escalades = new ArrayList<>();
    private final List<Configuration.Dependance> dependances = new ArrayList<>();

    public static Configuration charger(Path racine) {
        var chargeur = new ChargeurConfiguration();
        try (Stream<Path> fichiers = Files.walk(racine)) {
            for (Path fichier : fichiers.filter(f -> f.toString().endsWith(".cfg")).sorted().toList()) {
                chargeur.lire(fichier);
            }
        } catch (IOException e) {
            throw new UncheckedIOException("configuration illisible : " + racine, e);
        }
        return chargeur.assembler();
    }

    private void lire(Path fichier) throws IOException {
        Objet courant = null;
        int numero = 0;
        for (String brute : Files.readAllLines(fichier)) {
            String origine = fichier + ":" + ++numero;
            String ligne = nettoyer(brute);
            if (ligne.isEmpty()) {
                continue;
            }
            if (courant == null) {
                courant = ouvrir(ligne, origine);
            } else if ("}".equals(ligne)) {
                objets.add(courant);
                courant = null;
            } else {
                ajouterDirective(courant, ligne, origine);
            }
        }
        if (courant != null) {
            throw new ErreurConfiguration(courant.origine() + " : définition non fermée");
        }
    }

    /** La ligne sans commentaire ; vide pour une ligne vide ou un commentaire. */
    public static String nettoyer(String brute) {
        String ligne = brute.strip();
        if (ligne.isEmpty() || ligne.startsWith("#") || ligne.startsWith(";")) {
            return "";
        }
        return ligne.split("(?<!\\\\);", 2)[0].strip();
    }

    /** Hors d'un objet : une ressource (rendue : {@code null}) ou le début d'un {@code define}. */
    private Objet ouvrir(String ligne, String origine) {
        Matcher ressource = RESSOURCE.matcher(ligne);
        if (ressource.matches()) {
            ressources.put(ressource.group(1), ressource.group(2).strip());
            return null;
        }
        Matcher definition = DEFINITION.matcher(ligne);
        if (definition.matches() && DIRECTIVES.containsKey(definition.group(1))) {
            return new Objet(definition.group(1), origine, new LinkedHashMap<>());
        }
        throw new ErreurConfiguration(origine + " : non pris en charge : " + ligne);
    }

    private static void ajouterDirective(Objet courant, String ligne, String origine) {
        String[] mots = ligne.split("\\s+", 2);
        boolean periode = courant.type().equals(TIMEPERIOD);
        boolean variable = mots[0].startsWith("_") && Set.of("host", SERVICE, CONTACT).contains(courant.type());
        if (!periode && !variable && !COMMUNES.contains(mots[0]) && !DIRECTIVES.get(courant.type()).contains(mots[0])) {
            throw new ErreurConfiguration(origine + " : directive non prise en charge : " + mots[0]);
        }
        courant.directives().put(mots[0], mots.length > 1 ? mots[1].strip() : "");
    }

    private Configuration assembler() {
        for (Objet o : objets) {
            if ("command".equals(o.type())) {
                String nom = exiger(o, o.directives(), "command_name");
                if (commandes.put(nom, decouper(o, exiger(o, o.directives(), "command_line"))) != null) {
                    throw new ErreurConfiguration(o.origine() + " : commande en double : " + nom);
                }
            } else if (o.directives().containsKey("name")) {
                modeles.put(o.type() + ":" + o.directives().get("name"), o);
            }
        }
        periodes.put("24x7", PeriodeHoraire.TOUJOURS);
        pour(TIMEPERIOD, this::periode);
        pour(HOSTGROUP, (o, d) -> declarer(groupesHotes, o, d, HOSTGROUP_NAME));
        pour(SERVICEGROUP, (o, d) -> declarer(groupesServices, o, d, SERVICEGROUP_NAME));
        pour(CONTACTGROUP, (o, d) -> declarer(groupesContacts, o, d, CONTACTGROUP_NAME));
        pour(CONTACT, this::contact);
        pour("host", this::hote);
        // les membres cités par les groupes eux-mêmes, avant les services qui visent un groupe d'hôtes
        pour(HOSTGROUP, (o, d) -> membres(groupesHotes, o, d, HOSTGROUP_NAME, "hostgroup_members", hotes.keySet()));
        pour(SERVICE, this::service);
        pour(SERVICEGROUP, this::membresServices);
        pour(CONTACTGROUP,
                (o, d) -> membres(groupesContacts, o, d, CONTACTGROUP_NAME, "contactgroup_members", contacts.keySet()));
        pour("hostescalation", (o, d) -> escalade(o, d, false));
        pour("serviceescalation", (o, d) -> escalade(o, d, true));
        pour("hostdependency", (o, d) -> dependance(o, d, false));
        pour("servicedependency", (o, d) -> dependance(o, d, true));
        for (var h : hotes.values()) {
            h.options().parents().forEach(p -> connu(origines.get(h), "hôte parent", p, hotes.keySet()));
        }
        return new Configuration(List.copyOf(hotes.values()), List.copyOf(services.values()), figer(groupesHotes),
                figer(groupesServices), Map.copyOf(contacts), figer(groupesContacts), Map.copyOf(periodes),
                Map.copyOf(commandes), Map.copyOf(ressources), List.copyOf(escalades), List.copyOf(dependances));
    }

    private void pour(String type, BiConsumer<Objet, Map<String, String>> action) {
        for (Objet o : objets) {
            if (o.type().equals(type) && !"0".equals(o.directives().get(REGISTER))) {
                action.accept(o, heriter(o, new HashSet<>()));
            }
        }
    }

    /** Valeurs propres, puis celles des modèles de « use » dans l'ordre cité. « +a » ajoute à l'héritage. */
    private Map<String, String> heriter(Objet o, Set<Objet> vus) {
        if (!vus.add(o)) {
            throw new ErreurConfiguration(o.origine() + " : héritage circulaire");
        }
        var herite = heriterDesModeles(o, vus);
        var resultat = new LinkedHashMap<>(herite);
        o.directives().forEach((cle, valeur) -> {
            boolean ajout = valeur.startsWith("+");
            String propre = ajout ? valeur.substring(1) : valeur;
            resultat.put(cle, ajout && herite.containsKey(cle) ? herite.get(cle) + "," + propre : propre);
        });
        return resultat;
    }

    /** Ce que les modèles cités par « use » apportent, le premier cité l'emportant ; ni le nom ni « register » ne se transmettent. */
    private Map<String, String> heriterDesModeles(Objet o, Set<Objet> vus) {
        var herite = new LinkedHashMap<String, String>();
        String use = o.directives().get("use");
        if (use == null) {
            return herite;
        }
        for (String nom : liste(use)) {
            Objet modele = modeles.get(o.type() + ":" + nom);
            if (modele == null) {
                throw new ErreurConfiguration(o.origine() + " : modèle inconnu : " + nom);
            }
            heriter(modele, new HashSet<>(vus)).forEach((cle, valeur) -> {
                if (!"name".equals(cle) && !cle.equals(REGISTER)) {
                    herite.putIfAbsent(cle, valeur);
                }
            });
        }
        return herite;
    }

    private void periode(Objet o, Map<String, String> d) {
        var jours = new EnumMap<DayOfWeek, List<PeriodeHoraire.Plage>>(DayOfWeek.class);
        var dates = new HashMap<LocalDate, List<PeriodeHoraire.Plage>>();
        var anniversaires = new HashMap<MonthDay, List<PeriodeHoraire.Plage>>();
        String nom = exiger(o, d, "timeperiod_name");
        for (var e : d.entrySet()) {
            String cle = e.getKey();
            if ("timeperiod_name".equals(cle) || cle.equals(ALIAS) || COMMUNES.contains(cle)) {
                continue;
            }
            // « monday 3 09:00-10:00 » : la clé n'est que le premier mot, le reste dit s'il s'agit d'une autre forme
            if (JOURS.contains(cle)) {
                jours.put(DayOfWeek.of(JOURS.indexOf(cle) + 1), plages(o, cle, e.getValue()));
            } else if (cle.matches("\\d{4}-\\d{2}-\\d{2}")) {
                dates.put(LocalDate.parse(cle), plages(o, cle, e.getValue()));
            } else if (MOIS.contains(cle) && e.getValue().matches("\\d{1,2}\\s+.*")) {
                String[] mots = e.getValue().split("\\s+", 2);
                anniversaires.put(MonthDay.of(MOIS.indexOf(cle) + 1, Integer.parseInt(mots[0])),
                        plages(o, cle, mots[1]));
            } else {
                throw new ErreurConfiguration(o.origine() + " : forme de période non prise en charge : " + cle);
            }
        }
        periodes.put(nom, new PeriodeHoraire(nom, d.getOrDefault(ALIAS, nom), jours, dates, anniversaires));
    }

    private static List<PeriodeHoraire.Plage> plages(Objet o, String cle, String valeur) {
        var plages = new ArrayList<PeriodeHoraire.Plage>();
        for (String plage : liste(valeur)) {
            Matcher m = PLAGE.matcher(plage);
            if (!m.matches()) {
                throw new ErreurConfiguration(o.origine() + " : plage horaire non prise en charge : " + cle + " " + valeur);
            }
            plages.add(new PeriodeHoraire.Plage(Integer.parseInt(m.group(1)) * 60 + Integer.parseInt(m.group(2)),
                    Integer.parseInt(m.group(3)) * 60 + Integer.parseInt(m.group(4))));
        }
        return plages;
    }

    private void declarer(Map<String, Brouillon> groupes, Objet o, Map<String, String> d, String directive) {
        String nom = exiger(o, d, directive);
        if (groupes.put(nom, new Brouillon(nom, d.getOrDefault(ALIAS, nom), new LinkedHashSet<>())) != null) {
            throw new ErreurConfiguration(o.origine() + " : groupe en double : " + nom);
        }
    }

    private void membres(Map<String, Brouillon> groupes, Objet o, Map<String, String> d, String directive,
            String sousGroupes, Set<String> connus) {
        var groupe = groupes.get(d.get(directive));
        for (String m : liste(d.get(MEMBERS))) {
            connu(o, "membre", m, connus);
            groupe.membres().add(m);
        }
        for (String g : liste(d.get(sousGroupes))) {
            connu(o, "sous-groupe", g, groupes.keySet());
            groupe.membres().addAll(groupes.get(g).membres());
        }
    }

    private void membresServices(Objet o, Map<String, String> d) {
        var groupe = groupesServices.get(d.get(SERVICEGROUP_NAME));
        var paires = liste(d.get(MEMBERS));
        if (paires.size() % 2 != 0) {
            throw new ErreurConfiguration(o.origine() + " : members attend des paires « hôte,service »");
        }
        for (int i = 0; i < paires.size(); i += 2) {
            String cle = paires.get(i) + "\n" + paires.get(i + 1);
            connu(o, SERVICE, paires.get(i) + "," + paires.get(i + 1),
                    services.containsKey(cle) ? Set.of(paires.get(i) + "," + paires.get(i + 1)) : Set.of());
            groupe.membres().add(cle);
        }
        for (String g : liste(d.get("servicegroup_members"))) {
            connu(o, "sous-groupe", g, groupesServices.keySet());
            groupe.membres().addAll(groupesServices.get(g).membres());
        }
    }

    private void contact(Objet o, Map<String, String> d) {
        String nom = exiger(o, d, "contact_name");
        for (String directive : List.of(HOST_NOTIFICATION_COMMANDS, SERVICE_NOTIFICATION_COMMANDS)) {
            liste(d.get(directive)).forEach(c -> connu(o, "commande", c.split("!")[0], commandes.keySet()));
        }
        var contact = new Configuration.Contact(nom, d.getOrDefault(ALIAS, nom), d.getOrDefault("email", ""),
                d.getOrDefault("pager", ""), periodeConnue(o, d, "host_notification_period"),
                periodeConnue(o, d, "service_notification_period"), lettres(d, "host_notification_options", "d,u,r,f,s"),
                lettres(d, "service_notification_options", "w,u,c,r,f,s"), liste(d.get(HOST_NOTIFICATION_COMMANDS)),
                liste(d.get(SERVICE_NOTIFICATION_COMMANDS)), drapeau(d, "host_notifications_enabled", true),
                drapeau(d, "service_notifications_enabled", true), drapeau(d, "can_submit_commands", true));
        if (contacts.put(nom, contact) != null) {
            throw new ErreurConfiguration(o.origine() + " : contact en double : " + nom);
        }
        for (String g : liste(d.get("contactgroups"))) {
            connu(o, GROUPE_DE_CONTACTS, g, groupesContacts.keySet());
            groupesContacts.get(g).membres().add(nom);
        }
    }

    private void hote(Objet o, Map<String, String> d) {
        String nom = exiger(o, d, HOST_NAME);
        var hote = superviser(o, d, nom, null, d.getOrDefault(ALIAS, nom), d.getOrDefault("address", nom),
                groupes(o, d, "hostgroups", groupesHotes));
        if (hotes.put(nom, hote) != null) {
            throw new ErreurConfiguration(o.origine() + " : hôte en double : " + nom);
        }
        // un groupe déclaré liste ses membres, et un hôte peut citer ses groupes : les deux comptent
        hote.options().groupes().forEach(g -> groupesHotes.get(g).membres().add(nom));
        variablesHotes.put(nom, variables(d));
        origines.put(hote, o);
    }

    private void service(Objet o, Map<String, String> d) {
        String description = exiger(o, d, SERVICE_DESCRIPTION);
        for (String nom : cibles(o, d, HOST_NAME, HOSTGROUP_NAME)) {
            var hote = hotes.get(nom);
            // héritage implicite de Nagios : ce que le service tait vient de son hôte
            var origine = heriter(origines.get(hote), new HashSet<>());
            var complet = new LinkedHashMap<>(d);
            for (String cle : List.of(CONTACTS, CONTACT_GROUPS, NOTIFICATION_INTERVAL, NOTIFICATION_PERIOD,
                    POLLER_TAG)) {
                if (!d.containsKey(CONTACTS) && !d.containsKey(CONTACT_GROUPS) || !cle.startsWith(CONTACT)) {
                    if (origine.containsKey(cle)) {
                        complet.putIfAbsent(cle, origine.get(cle));
                    }
                }
            }
            var service = superviser(o, complet, nom, description, hote.alias(), hote.adresse(),
                    groupes(o, complet, "servicegroups", groupesServices));
            if (services.put(nom + "\n" + description, service) != null) {
                throw new ErreurConfiguration(o.origine() + " : service en double : " + nom + " / " + description);
            }
            service.options().groupes().forEach(g -> groupesServices.get(g).membres().add(nom + "\n" + description));
        }
    }

    /** Hôtes désignés par nom et par groupe. */
    private List<String> cibles(Objet o, Map<String, String> d, String parNom, String parGroupe) {
        var noms = new LinkedHashSet<String>();
        for (String nom : liste(d.get(parNom))) {
            connu(o, "hôte", nom, hotes.keySet());
            noms.add(nom);
        }
        for (String g : liste(d.get(parGroupe))) {
            connu(o, "groupe d'hôtes", g, groupesHotes.keySet());
            noms.addAll(groupesHotes.get(g).membres());
        }
        if (noms.isEmpty() && !d.containsKey(parGroupe)) {
            throw new ErreurConfiguration(o.origine() + " : directive obligatoire absente : " + parNom);
        }
        return List.copyOf(noms);
    }

    private Set<String> groupes(Objet o, Map<String, String> d, String directive, Map<String, Brouillon> connus) {
        var noms = new LinkedHashSet<>(liste(d.get(directive)));
        noms.forEach(g -> connu(o, "groupe", g, connus.keySet()));
        return noms;
    }

    private Configuration.Supervise superviser(Objet o, Map<String, String> d, String hote, String service,
            String alias, String adresse, Set<String> groupes) {
        String commande = exiger(o, d, "check_command");
        String[] parties = commande.split("(?<!\\\\)!", -1);
        var modele = commandes.get(parties[0]);
        if (modele == null) {
            throw new ErreurConfiguration(o.origine() + " : commande inconnue : " + parties[0]);
        }
        var macros = new HashMap<String, String>();
        macros.put("$HOSTNAME$", hote);
        macros.put("$HOSTALIAS$", alias);
        macros.put("$HOSTADDRESS$", adresse);
        macros.put("$SERVICEDESC$", service == null ? "" : service);
        for (int i = 1; i <= 32; i++) {
            macros.put("$ARG" + i + "$", i < parties.length ? parties[i].replace("\\!", "!") : "");
        }
        (service == null ? variables(d) : variablesHotes.get(hote))
                .forEach((nom, valeur) -> macros.put("$_HOST" + nom + "$", valeur));
        if (service != null) {
            variables(d).forEach((nom, valeur) -> macros.put("$_SERVICE" + nom + "$", valeur));
        }
        macros.putAll(ressources);
        // shortcut: un $ARGn$ contenant des espaces reste UN argument (le shell de Nagios le découperait) ;
        // à revoir si la configuration réelle compte dessus.
        var arguments = modele.stream()
                .map(a -> MACRO.matcher(a).replaceAll(m -> {
                    String valeur = macros.get(m.group());
                    if (valeur == null) {
                        throw new ErreurConfiguration(o.origine() + " : macro inconnue : " + m.group());
                    }
                    return Matcher.quoteReplacement(valeur);
                }))
                .toList();
        return new Configuration.Supervise(hote, service, alias, adresse, commande, arguments,
                minutes(o, d, "check_interval", 5), minutes(o, d, "retry_interval", 1),
                (int) nombre(o, d, "max_check_attempts", 3), options(o, d, service, groupes));
    }

    private Configuration.Options options(Objet o, Map<String, String> d, String service, Set<String> groupes) {
        var contactsCites = new LinkedHashSet<>(liste(d.get(CONTACTS)));
        contactsCites.forEach(c -> connu(o, CONTACT, c, contacts.keySet()));
        var groupesCites = new LinkedHashSet<>(liste(d.get(CONTACT_GROUPS)));
        groupesCites.forEach(g -> connu(o, GROUPE_DE_CONTACTS, g, groupesContacts.keySet()));
        return new Configuration.Options(contactsCites, groupesCites, groupes,
                duree(o, d, NOTIFICATION_INTERVAL, 60), duree(o, d, "first_notification_delay", 0),
                periodeConnue(o, d, NOTIFICATION_PERIOD),
                lettres(d, "notification_options", service == null ? "d,u,r,f,s" : "w,u,c,r,f,s"),
                drapeau(d, "notifications_enabled", true), drapeau(d, "flap_detection_enabled", true),
                seuil(o, d, "low_flap_threshold", 25), seuil(o, d, "high_flap_threshold", 50),
                liste(d.get("parents")), drapeau(d, "check_freshness", false),
                Duration.ofSeconds((long) positifOuNul(o, d, "freshness_threshold", 0)),
                drapeau(d, "active_checks_enabled", true), drapeau(d, "passive_checks_enabled", true),
                periodeConnue(o, d, "check_period"), variables(d), d.getOrDefault("notes", ""),
                d.getOrDefault("notes_url", ""), d.getOrDefault("action_url", ""),
                // « None » est la valeur de Shinken pour « aucune zone »
                d.getOrDefault(POLLER_TAG, "").equals("None") ? "" : d.getOrDefault(POLLER_TAG, ""));
    }

    private void escalade(Objet o, Map<String, String> d, boolean surService) {
        var contactsCites = new LinkedHashSet<>(liste(d.get(CONTACTS)));
        contactsCites.forEach(c -> connu(o, CONTACT, c, contacts.keySet()));
        var groupesCites = new LinkedHashSet<>(liste(d.get(CONTACT_GROUPS)));
        groupesCites.forEach(g -> connu(o, GROUPE_DE_CONTACTS, g, groupesContacts.keySet()));
        for (String hote : cibles(o, d, HOST_NAME, HOSTGROUP_NAME)) {
            String service = surService ? exiger(o, d, SERVICE_DESCRIPTION) : "";
            if (surService) {
                connu(o, SERVICE, service, services.containsKey(hote + "\n" + service) ? Set.of(service) : Set.of());
            }
            escalades.add(new Configuration.Escalade(hote, service, (int) nombre(o, d, "first_notification", 1),
                    (int) positifOuNul(o, d, "last_notification", 0), duree(o, d, NOTIFICATION_INTERVAL, 60),
                    periodeConnue(o, d, "escalation_period"),
                    lettres(d, "escalation_options", surService ? "w,u,c,r" : "d,u,r"), contactsCites, groupesCites));
        }
    }

    private void dependance(Objet o, Map<String, String> d, boolean surService) {
        var maitres = objetsCites(o, d, HOST_NAME, HOSTGROUP_NAME, surService ? SERVICE_DESCRIPTION : null);
        var dependants = objetsCites(o, d, "dependent_host_name", "dependent_hostgroup_name",
                surService ? "dependent_service_description" : null);
        if (drapeau(d, "inherits_parent", false)) {
            throw new ErreurConfiguration(o.origine() + " : inherits_parent 1 non pris en charge");
        }
        for (String maitre : maitres) {
            for (String dependant : dependants) {
                dependances.add(new Configuration.Dependance(maitre, dependant,
                        lettres(d, "execution_failure_criteria", "n"), lettres(d, "notification_failure_criteria", "n")));
            }
        }
    }

    private List<String> objetsCites(Objet o, Map<String, String> d, String parNom, String parGroupe, String service) {
        var cles = new ArrayList<String>();
        for (String hote : cibles(o, d, parNom, parGroupe)) {
            if (service == null) {
                cles.add(hote + "\n");
                continue;
            }
            for (String s : liste(exiger(o, d, service))) {
                connu(o, SERVICE, s, services.containsKey(hote + "\n" + s) ? Set.of(s) : Set.of());
                cles.add(hote + "\n" + s);
            }
        }
        return cles;
    }

    private String periodeConnue(Objet o, Map<String, String> d, String directive) {
        String nom = d.getOrDefault(directive, "24x7");
        connu(o, "période", nom, periodes.keySet());
        return nom;
    }

    private static void connu(Objet o, String genre, String nom, Set<String> connus) {
        if (!connus.contains(nom)) {
            throw new ErreurConfiguration(o.origine() + " : " + genre + " inconnu : " + nom);
        }
    }

    private static Map<String, String> variables(Map<String, String> d) {
        var variables = new LinkedHashMap<String, String>();
        d.forEach((cle, valeur) -> {
            if (cle.startsWith("_")) {
                variables.put(cle.substring(1).toUpperCase(Locale.ROOT), valeur);
            }
        });
        return variables;
    }

    private static List<String> liste(String valeur) {
        return valeur == null || valeur.isBlank() ? List.of()
                : Arrays.stream(valeur.split(",")).map(String::strip).filter(v -> !v.isEmpty()).toList();
    }

    private static Set<Character> lettres(Map<String, String> d, String directive, String defaut) {
        var lettres = new LinkedHashSet<Character>();
        liste(d.getOrDefault(directive, defaut)).forEach(l -> lettres.add(l.charAt(0)));
        return lettres;
    }

    private static boolean drapeau(Map<String, String> d, String directive, boolean defaut) {
        return d.containsKey(directive) ? "1".equals(d.get(directive)) : defaut;
    }

    private static Map<String, Configuration.Groupe> figer(Map<String, Brouillon> groupes) {
        var figes = new LinkedHashMap<String, Configuration.Groupe>();
        groupes.forEach((nom, g) -> figes.put(nom, new Configuration.Groupe(nom, g.alias(),
                g.membres().stream().sorted().toList())));
        return figes;
    }

    /** Découpe une ligne de commande en arguments, sans shell : guillemets permis, tube et redirections refusés. */
    private static List<String> decouper(Objet o, String ligne) {
        var mots = new Mots(o);
        for (char c : ligne.toCharArray()) {
            mots.accepter(c);
        }
        return mots.fin();
    }

    private static final class Mots {
        private final Objet objet;
        private final List<String> arguments = new ArrayList<>();
        private final StringBuilder courant = new StringBuilder();
        private char guillemet;
        private boolean commence;

        Mots(Objet objet) {
            this.objet = objet;
        }

        void accepter(char c) {
            if (guillemet != 0) {
                if (c == guillemet) {
                    guillemet = 0;
                } else {
                    courant.append(c);
                }
            } else if (c == '"' || c == '\'') {
                guillemet = c;
                commence = true;
            } else if (Character.isWhitespace(c)) {
                terminer();
            } else if ("|;&<>`".indexOf(c) >= 0) {
                throw new ErreurConfiguration(objet.origine() + " : syntaxe shell non prise en charge : " + c
                        + " (en faire un script)");
            } else {
                courant.append(c);
                commence = true;
            }
        }

        private void terminer() {
            if (commence) {
                arguments.add(courant.toString());
                courant.setLength(0);
                commence = false;
            }
        }

        List<String> fin() {
            if (guillemet != 0) {
                throw new ErreurConfiguration(objet.origine() + " : guillemet non fermé");
            }
            terminer();
            return arguments;
        }
    }

    private static String exiger(Objet o, Map<String, String> d, String directive) {
        String valeur = d.get(directive);
        if (valeur == null || valeur.isBlank()) {
            throw new ErreurConfiguration(o.origine() + " : directive obligatoire absente : " + directive);
        }
        return valeur;
    }

    private static double nombre(Objet o, Map<String, String> d, String directive, double defaut) {
        try {
            double n = d.containsKey(directive) ? Double.parseDouble(d.get(directive)) : defaut;
            if (n > 0) {
                return n;
            }
        } catch (NumberFormatException e) {
            // message commun ci-dessous
        }
        throw new ErreurConfiguration(o.origine() + " : " + directive + " doit être un nombre positif");
    }

    private static Duration minutes(Objet o, Map<String, String> d, String directive, double defaut) {
        return Duration.ofMillis(Math.round(nombre(o, d, directive, defaut) * 60_000));
    }

    /** Comme {@link #minutes}, mais zéro est permis. */
    private static Duration duree(Objet o, Map<String, String> d, String directive, double defaut) {
        return Duration.ofMillis(Math.round(positifOuNul(o, d, directive, defaut) * 60_000));
    }

    private static double seuil(Objet o, Map<String, String> d, String directive, double defaut) {
        double n = positifOuNul(o, d, directive, defaut);
        return n == 0 ? defaut : n;
    }

    private static double positifOuNul(Objet o, Map<String, String> d, String directive, double defaut) {
        try {
            double n = d.containsKey(directive) ? Double.parseDouble(d.get(directive)) : defaut;
            if (n >= 0) {
                return n;
            }
        } catch (NumberFormatException e) {
            // message commun ci-dessous
        }
        throw new ErreurConfiguration(o.origine() + " : " + directive + " doit être un nombre positif ou nul");
    }
}
