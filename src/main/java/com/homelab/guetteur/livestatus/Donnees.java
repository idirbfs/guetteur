package com.homelab.guetteur.livestatus;

import com.homelab.guetteur.config.Configuration;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Tables servies par Livestatus, construites depuis la configuration ; les états y sont mis à jour en place. */
public class Donnees {

    /** Un hôte ou un service à contrôler, avec la ligne qui porte son état. */
    public record Surveille(Configuration.Supervise definition, Ligne ligne) {
    }

    private final Map<String, Table> tables = new LinkedHashMap<>();
    private final List<Surveille> surveilles = new ArrayList<>();

    /** Démonstration : un hôte et un service fictifs, déjà OK, sans exécution. */
    public Donnees() {
        this(demonstration());
        long maintenant = Instant.now().getEpochSecond();
        surveilles.forEach(s -> s.ligne().maj(Map.of("has_been_checked", 1, "plugin_output",
                "PING OK - démonstration", "last_check", maintenant, "next_check", maintenant + 60,
                "last_state_change", maintenant)));
    }

    public Donnees(Configuration configuration) {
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
        statut.put("last_command_check", maintenant);

        var descriptions = new ArrayList<Map<String, Object>>();
        colonnes.forEach((table, types) -> types.forEach((nom, type) -> descriptions
                .add(Map.of("table", table, "name", nom, "type", type, "description", ""))));

        var commandes = surveilles.stream().map(s -> s.definition().commande().split("!")[0]).distinct()
                .map(nom -> Map.<String, Object>of("name", nom, "line", nom)).toList();

        Map<String, List<Map<String, Object>>> autres = Map.of("status", List.of(statut), "columns", descriptions,
                "commands", commandes, "timeperiods", List.of(Map.of("name", "24x7", "alias", "24x7", "in", 1)));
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
    }

    public Optional<Table> table(String nom) {
        return Optional.ofNullable(tables.get(nom));
    }

    public List<Surveille> surveilles() {
        return surveilles;
    }

    private static Map<String, Object> valeurs(Configuration.Supervise d) {
        var v = new HashMap<String, Object>();
        v.put("check_command", d.commande());
        v.put("max_check_attempts", d.essaisMax());
        v.put("current_attempt", 1);
        v.put("state_type", 1);
        v.put("active_checks_enabled", 1);
        v.put("checks_enabled", 1);
        v.put("check_interval", d.intervalle().toMillis() / 60_000.0);
        v.put("retry_interval", d.reessai().toMillis() / 60_000.0);
        v.put("check_period", "24x7");
        v.put("in_check_period", 1);
        v.put("notification_period", "24x7");
        v.put("in_notification_period", 1);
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
