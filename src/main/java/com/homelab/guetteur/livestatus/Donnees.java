package com.homelab.guetteur.livestatus;

import com.homelab.guetteur.config.Configuration;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Tables servies par Livestatus, construites depuis la configuration ; les états y sont mis à jour en place. */
public class Donnees {

    /** Un hôte ou un service à contrôler, avec la ligne qui porte son état. */
    public record Surveille(Configuration.Supervise definition, Ligne ligne) {

        // identité : la ligne est une Map dont le contenu, donc l'empreinte, change à chaque résultat
        @Override
        public boolean equals(Object autre) {
            return this == autre;
        }

        @Override
        public int hashCode() {
            return System.identityHashCode(this);
        }
    }

    private final Configuration configuration;
    private final Map<String, Table> tables = new LinkedHashMap<>();
    private final List<Surveille> surveilles = new ArrayList<>();
    private final Map<String, Surveille> parNom = new HashMap<>();
    private final Map<String, List<Surveille>> servicesDe = new HashMap<>();
    private final Map<String, Function<Periode, List<Map<String, Object>>>> vives = new ConcurrentHashMap<>();
    private final Map<String, Map<String, Object>> defautsPar = new HashMap<>();

    /** Démonstration : un hôte et un service fictifs, déjà OK, sans exécution. */
    public Donnees() {
        this(demonstration());
        long maintenant = Instant.now().getEpochSecond();
        surveilles.forEach(s -> s.ligne().maj(Map.of("has_been_checked", 1, "plugin_output",
                "PING OK - démonstration", "last_check", maintenant, "next_check", maintenant + 60,
                "last_state_change", maintenant)));
    }

    public Donnees(Configuration configuration) {
        this.configuration = configuration;
        Map<String, LinkedHashMap<String, String>> colonnes = lire("colonnes.json", new TypeReference<>() { });
        long maintenant = Instant.now().getEpochSecond();
        var defautsHotes = defauts(colonnes.get("hosts"));
        var defautsServices = defauts(colonnes.get("services"));

        var hotes = new LinkedHashMap<String, Ligne>();
        var servicesParHote = new HashMap<String, List<Ligne>>();
        var nomsParHote = new HashMap<String, List<String>>();
        configuration.services().forEach(s -> nomsParHote.computeIfAbsent(s.hote(), h -> new ArrayList<>())
                .add(s.service()));
        for (var d : configuration.hotes()) {
            var valeurs = valeurs(d);
            valeurs.put("name", d.hote());
            valeurs.put("display_name", d.hote());
            valeurs.put("alias", d.alias());
            valeurs.put("address", d.adresse());
            valeurs.put("services", nomsParHote.getOrDefault(d.hote(), List.of()));
            var ligne = new Ligne(defautsHotes, valeurs, null,
                    servicesParHote.computeIfAbsent(d.hote(), h -> new ArrayList<>()));
            hotes.put(d.hote(), ligne);
            surveilles.add(new Surveille(d, ligne));
        }
        var services = new ArrayList<Ligne>();
        for (var d : configuration.services()) {
            var valeurs = valeurs(d);
            valeurs.put("description", d.service());
            valeurs.put("display_name", d.service());
            var ligne = new Ligne(defautsServices, valeurs, hotes.get(d.hote()), null);
            servicesParHote.get(d.hote()).add(ligne);
            services.add(ligne);
            surveilles.add(new Surveille(d, ligne));
        }

        var statut = new LinkedHashMap<String, Object>(lire("statut-reference.json", new TypeReference<>() { }));
        statut.put("program_start", maintenant);
        statut.put("enable_notifications", 1);
        statut.put("enable_flap_detection", 1);
        statut.put("last_command_check", maintenant);

        var descriptions = new ArrayList<Map<String, Object>>();
        colonnes.forEach((table, types) -> types.forEach((nom, type) -> descriptions
                .add(Map.of("table", table, "name", nom, "type", type, "description", ""))));

        for (var s : surveilles) {
            var d = s.definition();
            parNom.put(d.hote() + "\n" + (d.service() == null ? "" : d.service()), s);
            if (d.service() != null) {
                servicesDe.computeIfAbsent(d.hote(), h -> new ArrayList<>()).add(s);
            }
        }
        colonnes.forEach((table, types) -> defautsPar.put(table, defauts(types)));

        decrireLesObjets();

        var commandes = surveilles.stream().map(s -> s.definition().commande().split("!")[0]).distinct()
                .map(nom -> Map.<String, Object>of("name", nom, "line", nom)).toList();

        var contacts = new ArrayList<Map<String, Object>>();
        for (var c : configuration.contacts().values()) {
            contacts.add(Map.of("name", c.nom(), "alias", c.alias(), "email", c.email(), "pager", c.pager(),
                    "groups", groupesDe(configuration.groupesContacts(), c.nom()), "can_submit_commands",
                    c.commandes() ? 1 : 0,
                    "in_host_notification_period", 1, "in_service_notification_period", 1));
        }
        var groupesContacts = configuration.groupesContacts().values().stream()
                .map(g -> Map.<String, Object>of("name", g.nom(), "alias", g.alias(), "members", g.membres())).toList();

        Map<String, List<Map<String, Object>>> autres = Map.of("status", List.of(statut), "columns", descriptions,
                "commands", commandes, "contacts", contacts, "contactgroups", groupesContacts);
        colonnes.forEach((nom, types) -> {
            List<Map<String, Object>> lignes = switch (nom) {
                case "hosts" -> List.copyOf(hotes.values());
                case "services" -> Collections.unmodifiableList(services);
                default -> {
                    var defauts = defauts(types);
                    yield autres.getOrDefault(nom, List.of()).stream()
                            .<Map<String, Object>>map(l -> new Ligne(defauts, l, null, null)).toList();
                }
            };
            tables.put(nom, new Table(nom, types.keySet(), lignes));
        });
        actualiserPeriodes(LocalDateTime.now());
        fournir("hostgroups", p -> groupesHotes());
        fournir("servicegroups", p -> groupesServices());
        fournir("timeperiods", p -> periodes(LocalDateTime.now()));
    }

    /**
     * Droits d'un utilisateur non administrateur, comme Naemon par défaut : contact d'un hôte, il voit ses services ;
     * un groupe n'est visible que si tous ses membres le sont. Une table non prévue ici ne rend rien.
     */
    public boolean visible(String table, Map<String, Object> ligne, String utilisateur) {
        return switch (table) {
            case "hosts" -> contient(ligne.get("contacts"), utilisateur);
            case "services" -> contient(ligne.get("contacts"), utilisateur)
                    || contient(ligne.get("host_contacts"), utilisateur);
            case "comments", "downtimes", "log" -> objetVisible((String) ligne.get("host_name"),
                    (String) ligne.get("service_description"), utilisateur);
            case "hostgroups" -> ((List<?>) ligne.get("members")).stream()
                    .allMatch(m -> objetVisible((String) m, "", utilisateur));
            case "servicegroups" -> ((List<?>) ligne.get("members")).stream().map(m -> (List<?>) m)
                    .allMatch(m -> objetVisible((String) m.get(0), (String) m.get(1), utilisateur));
            case "contacts" -> utilisateur.equals(ligne.get("name"));
            case "contactgroups" -> contient(ligne.get("members"), utilisateur);
            case "status", "columns", "commands", "timeperiods" -> true;
            default -> false;
        };
    }

    private boolean objetVisible(String hote, String service, String utilisateur) {
        return trouver(hote, service)
                .map(s -> visible(s.definition().service() == null ? "hosts" : "services", s.ligne(), utilisateur))
                .orElse(false);
    }

    private static boolean contient(Object liste, String valeur) {
        return liste instanceof List<?> l && l.contains(valeur);
    }

    public Configuration configuration() {
        return configuration;
    }

    public boolean dansLaPeriode(String nom, LocalDateTime instant) {
        var periode = configuration.periodes().get(nom);
        return periode == null || periode.contient(instant);
    }

    public void actualiserPeriodes(LocalDateTime instant) {
        for (var s : surveilles) {
            var o = s.definition().options();
            int controle = dansLaPeriode(o.periodeControle(), instant) ? 1 : 0;
            int notification = dansLaPeriode(o.periodeNotification(), instant) ? 1 : 0;
            if (!Integer.valueOf(controle).equals(s.ligne().get("in_check_period"))
                    || !Integer.valueOf(notification).equals(s.ligne().get("in_notification_period"))) {
                s.ligne().maj(Map.of("in_check_period", controle, "in_notification_period", notification));
            }
        }
    }

    /** Ce qui ne change pas après le chargement : groupes, contacts, parenté. */
    private void decrireLesObjets() {
        var groupesHotesDe = appartenances(configuration.groupesHotes());
        var groupesServicesDe = appartenances(configuration.groupesServices());
        var enfants = new HashMap<String, List<String>>();
        configuration.hotes().forEach(h -> h.options().parents()
                .forEach(p -> enfants.computeIfAbsent(p, x -> new ArrayList<>()).add(h.hote())));
        for (var s : surveilles) {
            var d = s.definition();
            var o = d.options();
            var contacts = new LinkedHashSet<>(o.contacts());
            o.groupesContacts().forEach(g -> {
                var groupe = configuration.groupesContacts().get(g);
                if (groupe != null) {
                    contacts.addAll(groupe.membres());
                }
            });
            var v = new HashMap<String, Object>();
            v.put("contacts", List.copyOf(contacts));
            v.put("contact_groups", List.copyOf(o.groupesContacts()));
            v.put("groups", d.service() == null ? groupesHotesDe.getOrDefault(d.hote(), List.of())
                    : groupesServicesDe.getOrDefault(d.hote() + "\n" + d.service(), List.of()));
            if (d.service() == null) {
                v.put("parents", o.parents());
                v.put("childs", enfants.getOrDefault(d.hote(), List.of()));
            }
            // les variables « _X » ne sont pas exposées : elles portent souvent des mots de passe
            v.put("notes", o.notes());
            v.put("notes_url", o.urlNotes());
            v.put("action_url", o.urlAction());
            v.put("notes_expanded", o.notes());
            v.put("notes_url_expanded", o.urlNotes());
            v.put("action_url_expanded", o.urlAction());
            v.put("notification_interval", o.intervalleNotification().toMillis() / 60_000.0);
            v.put("first_notification_delay", o.delaiNotification().toMillis() / 60_000.0);
            v.put("notification_period", o.periodeNotification());
            v.put("notifications_enabled", o.notifications() ? 1 : 0);
            v.put("flap_detection_enabled", o.flapping() ? 1 : 0);
            v.put("low_flap_threshold", o.seuilBas());
            v.put("high_flap_threshold", o.seuilHaut());
            v.put("check_freshness", o.fraicheur() ? 1 : 0);
            v.put("active_checks_enabled", o.actifs() ? 1 : 0);
            v.put("accept_passive_checks", o.passifs() ? 1 : 0);
            v.put("check_period", o.periodeControle());
            v.keySet().retainAll(defautsPar.get(d.service() == null ? "hosts" : "services").keySet());
            s.ligne().maj(v);
        }
    }

    private static Map<String, List<String>> appartenances(Map<String, Configuration.Groupe> groupes) {
        var de = new HashMap<String, List<String>>();
        groupes.values().forEach(g -> g.membres()
                .forEach(m -> de.computeIfAbsent(m, x -> new ArrayList<>()).add(g.nom())));
        return de;
    }

    private static List<String> groupesDe(Map<String, Configuration.Groupe> groupes, String membre) {
        return groupes.values().stream().filter(g -> g.membres().contains(membre)).map(Configuration.Groupe::nom)
                .toList();
    }

    private List<Map<String, Object>> groupesHotes() {
        var lignes = new ArrayList<Map<String, Object>>();
        for (var g : configuration.groupesHotes().values()) {
            var hotes = g.membres().stream().map(m -> trouver(m, "").orElseThrow().ligne()).toList();
            var services = g.membres().stream().flatMap(m -> services(m).stream()).map(Surveille::ligne).toList();
            var v = compteurs(services);
            v.put("name", g.nom());
            v.put("alias", g.alias());
            v.put("members", g.membres());
            v.put("members_with_state", hotes.stream()
                    .map(h -> List.of(h.get("name"), h.get("state"), h.get("has_been_checked"))).toList());
            v.put("num_hosts", hotes.size());
            v.put("num_hosts_up", compter(hotes, 0));
            v.put("num_hosts_down", compter(hotes, 1));
            v.put("num_hosts_unreach", compter(hotes, 2));
            v.put("num_hosts_pending", attente(hotes));
            v.put("worst_host_state", pire(hotes, "state", List.of(1, 2, 0)));
            lignes.add(new Ligne(defautsPar.get("hostgroups"), v, null, null));
        }
        return lignes;
    }

    private List<Map<String, Object>> groupesServices() {
        var lignes = new ArrayList<Map<String, Object>>();
        for (var g : configuration.groupesServices().values()) {
            var paires = g.membres().stream().map(m -> List.of((Object[]) m.split("\n", 2))).toList();
            var services = paires.stream()
                    .map(p -> trouver((String) p.get(0), (String) p.get(1)).orElseThrow().ligne()).toList();
            var v = compteurs(services);
            v.put("name", g.nom());
            v.put("alias", g.alias());
            v.put("members", paires);
            v.put("members_with_state", services.stream().map(s -> List.of(s.get("host_name"), s.get("description"),
                    s.get("state"), s.get("has_been_checked"))).toList());
            lignes.add(new Ligne(defautsPar.get("servicegroups"), v, null, null));
        }
        return lignes;
    }

    private static HashMap<String, Object> compteurs(List<Ligne> services) {
        var v = new HashMap<String, Object>();
        var durs = services.stream().filter(s -> Integer.valueOf(1).equals(s.get("state_type"))).toList();
        List<String> noms = List.of("ok", "warn", "crit", "unknown");
        for (int etat = 0; etat < noms.size(); etat++) {
            v.put("num_services_" + noms.get(etat), compter(services, etat));
            v.put("num_services_hard_" + noms.get(etat), compter(durs, etat));
        }
        v.put("num_services", services.size());
        v.put("num_services_pending", attente(services));
        v.put("worst_service_state", pire(services, "state", List.of(2, 3, 1, 0)));
        v.put("worst_service_hard_state", pire(services, "last_hard_state", List.of(2, 3, 1, 0)));
        return v;
    }

    private static int compter(List<Ligne> lignes, int etat) {
        return (int) lignes.stream().filter(l -> Integer.valueOf(1).equals(l.get("has_been_checked"))
                && Integer.valueOf(etat).equals(l.get("state"))).count();
    }

    private static int attente(List<Ligne> lignes) {
        return (int) lignes.stream().filter(l -> !Integer.valueOf(1).equals(l.get("has_been_checked"))).count();
    }

    private static int pire(List<Ligne> lignes, String colonne, List<Integer> duPireAuMeilleur) {
        return duPireAuMeilleur.stream()
                .filter(etat -> lignes.stream().anyMatch(l -> etat.equals(l.get(colonne)))).findFirst().orElse(0);
    }

    private List<Map<String, Object>> periodes(LocalDateTime instant) {
        return configuration.periodes().values().stream().<Map<String, Object>>map(p -> new Ligne(
                defautsPar.get("timeperiods"),
                Map.of("name", p.nom(), "alias", p.alias(), "in", p.contient(instant) ? 1 : 0), null, null)).toList();
    }

    public Optional<Table> table(String nom) {
        return table(nom, Periode.TOUT);
    }

    public Optional<Table> table(String nom, Periode periode) {
        var fixe = tables.get(nom);
        var vive = vives.get(nom);
        return vive == null || fixe == null ? Optional.ofNullable(fixe)
                : Optional.of(new Table(nom, fixe.colonnes(), vive.apply(periode)));
    }

    /** Une table dont le contenu change : ses lignes sont demandées à chaque requête. */
    public void fournir(String nom, Function<Periode, List<Map<String, Object>>> lignes) {
        vives.put(nom, lignes);
    }

    /** {@code service} vide : l'hôte. */
    public Optional<Surveille> trouver(String hote, String service) {
        return Optional.ofNullable(parNom.get(hote + "\n" + (service == null ? "" : service)));
    }

    public List<Surveille> services(String hote) {
        return servicesDe.getOrDefault(hote, List.of());
    }

    public Ligne statut() {
        return (Ligne) tables.get("status").lignes().getFirst();
    }

    /** Ligne d'une table annexe, qui donne aussi les colonnes {@code host_*} et {@code service_*} de son objet. */
    public Map<String, Object> annexe(String table, Map<String, Object> valeurs, String hote, String service) {
        return new Ligne(defautsPar.get(table), valeurs, trouver(hote, "").map(Surveille::ligne).orElse(null), null,
                service.isEmpty() ? null : trouver(hote, service).map(Surveille::ligne).orElse(null));
    }

    public List<Surveille> surveilles() {
        return surveilles;
    }

    /**
     * Le nom de la commande, ses arguments remplacés par « *** » : un argument peut être une communauté SNMP ou un mot de
     * passe, que Livestatus n'expose jamais (conception, section 9). Rien ne distingue un argument secret d'un autre.
     */
    static String sansArguments(String commande) {
        var morceaux = commande.split("!", -1);
        for (int i = 1; i < morceaux.length; i++) {
            morceaux[i] = "***";
        }
        return String.join("!", morceaux);
    }

    private static Map<String, Object> valeurs(Configuration.Supervise d) {
        var v = new HashMap<String, Object>();
        v.put("check_command", sansArguments(d.commande()));
        v.put("max_check_attempts", d.essaisMax());
        v.put("current_attempt", 1);
        v.put("state_type", 1);
        v.put("checks_enabled", 1);
        v.put("check_interval", d.intervalle().toMillis() / 60_000.0);
        v.put("retry_interval", d.reessai().toMillis() / 60_000.0);
        return v;
    }

    private static Configuration demonstration() {
        var minute = Duration.ofMinutes(1);
        return new Configuration(
                List.of(new Configuration.Supervise("guetteur-demo", null, "Hôte de démonstration", "127.0.0.1",
                        "check_ping", List.of("check_ping"), minute, minute, 3)),
                List.of(new Configuration.Supervise("guetteur-demo", "ping", "Hôte de démonstration", "127.0.0.1",
                        "check_ping", List.of("check_ping"), minute, minute, 3)));
    }

    private static Map<String, Object> defauts(Map<String, String> types) {
        var defauts = new LinkedHashMap<String, Object>();
        types.forEach((nom, type) -> defauts.put(nom, switch (type) {
            case "string" -> "";
            case "float" -> 0.0;
            case "list" -> List.of();
            case "dict" -> Map.of();
            default -> 0;
        }));
        return defauts;
    }

    private static <T> T lire(String fichier, TypeReference<T> type) {
        try (var flux = Donnees.class.getResourceAsStream("/livestatus/" + fichier)) {
            return JsonMapper.shared().readValue(flux, type);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
