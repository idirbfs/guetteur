package com.homelab.guetteur.livestatus;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.stereotype.Component;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/** Données fixes de la preuve : un hôte et un service. Remplacées par le modèle en mémoire dans les plans suivants. */
@Component
public class Donnees {

    private final Map<String, Table> tables = new LinkedHashMap<>();

    public Donnees() {
        Map<String, LinkedHashMap<String, String>> colonnes = lire("colonnes.json", new TypeReference<>() { });
        long maintenant = Instant.now().getEpochSecond();

        Map<String, Object> etat = Map.ofEntries(Map.entry("state", 0), Map.entry("state_type", 1),
                Map.entry("has_been_checked", 1), Map.entry("current_attempt", 1), Map.entry("max_check_attempts", 3),
                Map.entry("last_check", maintenant), Map.entry("next_check", maintenant + 60),
                Map.entry("last_state_change", maintenant), Map.entry("active_checks_enabled", 1),
                Map.entry("checks_enabled", 1), Map.entry("check_interval", 1.0), Map.entry("retry_interval", 1.0),
                Map.entry("check_period", "24x7"), Map.entry("in_check_period", 1),
                Map.entry("notification_period", "24x7"), Map.entry("in_notification_period", 1),
                Map.entry("check_command", "check_ping"));

        var hote = new LinkedHashMap<String, Object>(etat);
        hote.putAll(Map.of("name", "guetteur-demo", "display_name", "guetteur-demo", "alias", "Hôte de démonstration",
                "address", "127.0.0.1", "plugin_output", "PING OK - démonstration", "num_services", 1,
                "num_services_ok", 1, "services", List.of("ping")));

        var service = new LinkedHashMap<String, Object>(etat);
        service.putAll(Map.of("description", "ping", "display_name", "ping", "plugin_output",
                "PING OK - démonstration"));
        var hoteComplet = completer(colonnes.get("hosts"), hote);
        hoteComplet.forEach((nom, valeur) -> service.put("host_" + nom, valeur));

        var statut = new LinkedHashMap<String, Object>(lire("statut-reference.json", new TypeReference<>() { }));
        statut.put("program_start", maintenant);
        statut.put("last_command_check", maintenant);

        var descriptions = new ArrayList<Map<String, Object>>();
        colonnes.forEach((table, types) -> types.forEach((nom, type) -> descriptions
                .add(Map.of("table", table, "name", nom, "type", type, "description", ""))));

        Map<String, List<Map<String, Object>>> contenu = Map.of("hosts", List.of(hote), "services", List.of(service),
                "status", List.of(statut), "columns", descriptions,
                "commands", List.of(Map.of("name", "check_ping", "line", "check_ping")),
                "timeperiods", List.of(Map.of("name", "24x7", "alias", "24x7")));
        colonnes.forEach((nom, types) -> tables.put(nom, new Table(nom, types.keySet(),
                contenu.getOrDefault(nom, List.of()).stream().map(l -> completer(types, l)).toList())));
    }

    public Optional<Table> table(String nom) {
        return Optional.ofNullable(tables.get(nom));
    }

    private static Map<String, Object> completer(Map<String, String> types, Map<String, Object> valeurs) {
        var ligne = new LinkedHashMap<String, Object>();
        types.forEach((nom, type) -> ligne.put(nom, valeurs.containsKey(nom) ? valeurs.get(nom) : switch (type) {
            case "string" -> "";
            case "float" -> 0.0;
            case "list" -> List.of();
            case "dict" -> Map.of();
            default -> 0;
        }));
        return ligne;
    }

    private static <T> T lire(String fichier, TypeReference<T> type) {
        try (var flux = Donnees.class.getResourceAsStream("/livestatus/" + fichier)) {
            return JsonMapper.shared().readValue(flux, type);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
