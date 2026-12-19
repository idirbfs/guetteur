package com.homelab.guetteur.metriques;

import com.homelab.guetteur.livestatus.Donnees;
import java.util.List;
import java.util.function.LongSupplier;

/**
 * Les métriques de Guetteur au format texte de Prometheus (version 0.0.4). Une série par hôte et par service
 * <em>déjà contrôlé</em>, étiquetée {@code hote} et {@code service} ({@code service=""} pour un hôte) ; un objet jamais
 * contrôlé n'a aucune série, il n'est que compté dans {@code guetteur_services_en_attente}.
 *
 * <p>{@code guetteur_panne} vaut 1 pour un état HARD en échec : la même règle que l'événement {@code ALARME} du journal des
 * contrôles. Un échec SOFT n'est pas une panne. L'acquittement et l'arrêt planifié sont des séries à part, pour que le
 * dashboard décide de les masquer.
 */
public class MetriquesPrometheus {

    private static final String TYPE_CONTENU = "text/plain; version=0.0.4; charset=utf-8";

    private final Donnees donnees;
    private final LongSupplier perdusKafka;

    /** @param perdusKafka messages Kafka perdus depuis le démarrage, ou {@code null} : Kafka n'est pas actif */
    public MetriquesPrometheus(Donnees donnees, LongSupplier perdusKafka) {
        this.donnees = donnees;
        this.perdusKafka = perdusKafka;
    }

    static String typeContenu() {
        return TYPE_CONTENU;
    }

    public String texte() {
        var surveilles = donnees.surveilles();
        var controles = surveilles.stream().filter(s -> nombre(s.ligne().get("has_been_checked")) == 1).toList();
        var sortie = new StringBuilder();
        serie(sortie, "guetteur_etat", "État courant : 0 OK, 1 WARNING, 2 CRITICAL, 3 UNKNOWN (hôte : 0 UP, 1 DOWN, 2 UNREACHABLE)",
                controles, s -> nombre(s.ligne().get("state")));
        serie(sortie, "guetteur_etat_hard", "Dernier état HARD, codes de guetteur_etat", controles,
                s -> nombre(s.ligne().get("last_hard_state")));
        serie(sortie, "guetteur_panne", "1 : état HARD en échec (une alarme ouverte), 0 sinon", controles,
                s -> nombre(s.ligne().get("last_hard_state")) != 0 ? 1 : 0);
        serie(sortie, "guetteur_acquitte", "1 : la panne est acquittée", controles,
                s -> nombre(s.ligne().get("acknowledged")) > 0 ? 1 : 0);
        serie(sortie, "guetteur_arret_planifie", "1 : l'objet est dans un arrêt planifié", controles,
                s -> nombre(s.ligne().get("scheduled_downtime_depth")) > 0 ? 1 : 0);
        serie(sortie, "guetteur_dernier_changement_timestamp_seconds", "Date du dernier changement d'état, secondes epoch",
                controles, s -> nombre(s.ligne().get("last_state_change")));
        serie(sortie, "guetteur_duree_controle_secondes", "Durée du dernier contrôle", controles,
                s -> nombre(s.ligne().get("execution_time")));
        entete(sortie, "guetteur_services_en_attente", "Objets jamais contrôlés depuis le démarrage", "gauge");
        sortie.append("guetteur_services_en_attente ").append(surveilles.size() - controles.size()).append('\n');
        if (perdusKafka != null) {
            entete(sortie, "guetteur_kafka_messages_perdus_total", "Messages de contrôle perdus avant d'atteindre Kafka",
                    "counter");
            sortie.append("guetteur_kafka_messages_perdus_total ").append(perdusKafka.getAsLong()).append('\n');
        }
        return sortie.toString();
    }

    private static void serie(StringBuilder sortie, String nom, String aide, List<Donnees.Surveille> objets,
            java.util.function.ToDoubleFunction<Donnees.Surveille> valeur) {
        entete(sortie, nom, aide, "gauge");
        for (var s : objets) {
            double v = valeur.applyAsDouble(s);
            sortie.append(nom).append("{hote=\"").append(echapper(s.definition().hote())).append("\",service=\"")
                    .append(echapper(s.definition().service() == null ? "" : s.definition().service())).append("\"} ")
                    .append(v == Math.rint(v) && Math.abs(v) < 1e15 ? String.valueOf((long) v) : String.valueOf(v))
                    .append('\n');
        }
    }

    private static void entete(StringBuilder sortie, String nom, String aide, String type) {
        sortie.append("# HELP ").append(nom).append(' ').append(aide).append('\n');
        sortie.append("# TYPE ").append(nom).append(' ').append(type).append('\n');
    }

    /** Valeur d'étiquette : antislash, guillemet et saut de ligne protégés. */
    static String echapper(String valeur) {
        return valeur.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }

    private static double nombre(Object valeur) {
        return valeur instanceof Number n ? n.doubleValue() : 0;
    }
}
