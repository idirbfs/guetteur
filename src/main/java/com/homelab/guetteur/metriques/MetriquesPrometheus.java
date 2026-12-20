package com.homelab.guetteur.metriques;

import com.homelab.guetteur.livestatus.Donnees;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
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
    private static final String GAUGE = "gauge";
    private static final String COUNTER = "counter";


    private static final String TYPE_CONTENU = "text/plain; version=0.0.4; charset=utf-8";

    private final Donnees donnees;
    private final LongSupplier perdusKafka;
    private final Activite activite;
    private Map<String, BooleanSupplier> verrous = Map.of();
    private String modePartage;
    private int indicePartage;
    private int totalPartage;
    private int plafond = Integer.MAX_VALUE;
    private java.time.Duration recent = java.time.Duration.ofHours(1);

    /** @param perdusKafka messages Kafka perdus depuis le démarrage, ou {@code null} : Kafka n'est pas actif */
    public MetriquesPrometheus(Donnees donnees, LongSupplier perdusKafka) {
        this(donnees, perdusKafka, null);
    }

    /** @param activite activité de l'ordonnanceur, ou {@code null} : Guetteur ne contrôle pas lui-même */
    public MetriquesPrometheus(Donnees donnees, LongSupplier perdusKafka, Activite activite) {
        this.donnees = donnees;
        this.perdusKafka = perdusKafka;
        this.activite = activite;
    }

    /** Les verrous Redis que ce réplica peut tenir (répartition, configuration, secours), seulement ceux qui sont actifs. */
    public MetriquesPrometheus avecVerrous(Map<String, BooleanSupplier> verrous) {
        this.verrous = Map.copyOf(verrous);
        return this;
    }

    /** Le mode de partage des hôtes et la place de ce réplica : sans chef, en mode statique, tous les réplicas sont égaux. */
    public MetriquesPrometheus avecPartage(String mode, int indice, int total) {
        this.modePartage = mode;
        this.indicePartage = indice;
        this.totalPartage = total;
        return this;
    }

    /**
     * Borne le nombre d'objets qui ont des séries : une série par objet et par métrique (huit) ferait tomber Prometheus à
     * 100 000 services. Au-dessus de {@code plafond} objets contrôlés, gardent leurs séries : tous ceux qui ne sont pas OK, qui sont
     * acquittés ou en arrêt planifié, et au plus {@code plafond} objets OK dont l'état a changé depuis {@code recent} (les plus récents
     * d'abord : le retour à OK d'une panne reste visible). Après un redémarrage ou un rechargement tous les objets sont récents ;
     * sans cette borne, chacun aurait des séries pendant {@code recent} (4 millions de séries, Prometheus tué à 200 000 contrôles par minute).
     */
    public MetriquesPrometheus avecPlafond(int plafond, java.time.Duration recent) {
        this.plafond = plafond;
        this.recent = recent;
        return this;
    }

    private static boolean enProbleme(Donnees.Surveille s) {
        var l = s.ligne();
        return nombre(l.get("state")) != 0 || nombre(l.get("last_hard_state")) != 0 || nombre(l.get("acknowledged")) > 0
                || nombre(l.get("scheduled_downtime_depth")) > 0;
    }

    private static double changement(Donnees.Surveille s) {
        return nombre(s.ligne().get("last_state_change"));
    }

    static String typeContenu() {
        return TYPE_CONTENU;
    }

    public String texte() {
        var surveilles = donnees.surveilles();
        var controles = surveilles.stream().filter(s -> nombre(s.ligne().get("has_been_checked")) == 1).toList();
        int jamaisControles = surveilles.size() - controles.size();
        int omises = 0;
        if (controles.size() > plafond) {
            long limite = System.currentTimeMillis() / 1000 - recent.toSeconds();
            var gardes = new java.util.ArrayList<>(controles.stream().filter(MetriquesPrometheus::enProbleme).toList());
            controles.stream().filter(s -> !enProbleme(s) && changement(s) >= limite)
                    .sorted(java.util.Comparator.comparingDouble(MetriquesPrometheus::changement).reversed())
                    .limit(plafond).forEach(gardes::add);
            omises = controles.size() - gardes.size();
            controles = gardes;
        }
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
        serie(sortie, "guetteur_dernier_controle_timestamp_seconds", "Date du dernier contrôle, secondes epoch", controles,
                s -> nombre(s.ligne().get("last_check")));
        entete(sortie, "guetteur_series_omises", "Objets contrôlés sans série (au-dessus du plafond, ils sont OK depuis longtemps)", GAUGE);
        sortie.append("guetteur_series_omises ").append(omises).append('\n');
        entete(sortie, "guetteur_services_en_attente", "Objets jamais contrôlés depuis le démarrage", GAUGE);
        sortie.append("guetteur_services_en_attente ").append(jamaisControles).append('\n');
        entete(sortie, "guetteur_objets", "Objets surveillés par ce réplica", GAUGE);
        long services = surveilles.stream().filter(s -> s.definition().service() != null).count();
        sortie.append("guetteur_objets{type=\"hote\"} ").append(surveilles.size() - services).append('\n');
        sortie.append("guetteur_objets{type=\"service\"} ").append(services).append('\n');
        if (modePartage != null) {
            entete(sortie, "guetteur_partage_info", "Mode de partage des hôtes (statique : aucun chef) et place de ce réplica",
                    "gauge");
            sortie.append("guetteur_partage_info{mode=\"").append(echapper(modePartage)).append("\",indice=\"")
                    .append(indicePartage).append("\",total=\"").append(totalPartage).append("\"} 1\n");
        }
        if (!verrous.isEmpty()) {
            entete(sortie, "guetteur_verrou_detenu", "1 : ce réplica tient le verrou Redis, 0 : un autre le tient", "gauge");
            new java.util.TreeMap<>(verrous).forEach((nom, detenu) -> sortie.append("guetteur_verrou_detenu{verrou=\"")
                    .append(echapper(nom)).append("\"} ").append(detenu.getAsBoolean() ? 1 : 0).append('\n'));
        }
        if (perdusKafka != null) {
            simple(sortie, "guetteur_kafka_messages_perdus_total", "Messages de contrôle perdus avant d'atteindre Kafka",
                    COUNTER, perdusKafka.getAsLong());
        }
        if (activite != null) {
            var b = activite.dernier();
            simple(sortie, "guetteur_controles_executes_total", "Contrôles exécutés depuis le démarrage", COUNTER,
                    activite.executes());
            simple(sortie, "guetteur_creneaux_sautes_total", "Contrôles prévus mais non lancés à temps (surcharge)",
                    COUNTER, activite.sautes());
            simple(sortie, "guetteur_controles_sans_reponse_total", "Contrôles sans réponse (délai dépassé)", COUNTER,
                    activite.sansReponse());
            simple(sortie, "guetteur_suites_en_echec_total",
                    "Résultats dont la suite (base, journal, notification) n'a pas pu s'écrire", "counter",
                    activite.echecs());
            simple(sortie, "guetteur_controles_en_vol", "Contrôles en cours à l'instant du dernier bilan", GAUGE,
                    b.enVol());
            entete(sortie, "guetteur_retard_lancement_secondes",
                    "Écart entre l'heure prévue et le lancement, sur les 30 dernières secondes", GAUGE);
            sortie.append("guetteur_retard_lancement_secondes{quantile=\"0.5\"} ").append(nombre(b.retardP50Ms() / 1000.0))
                    .append('\n');
            sortie.append("guetteur_retard_lancement_secondes{quantile=\"0.99\"} ")
                    .append(nombre(b.retardP99Ms() / 1000.0)).append('\n');
            simple(sortie, "guetteur_duree_moyenne_controle_secondes",
                    "Durée moyenne d'un contrôle sur les 30 dernières secondes", GAUGE, b.dureeMoyenneMs() / 1000.0);
        }
        jvm(sortie);
        return sortie.toString();
    }

    private static void jvm(StringBuilder sortie) {
        var memoire = java.lang.management.ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        simple(sortie, "guetteur_jvm_heap_utilise_octets", "Mémoire de tas utilisée", GAUGE, memoire.getUsed());
        simple(sortie, "guetteur_jvm_heap_max_octets", "Mémoire de tas maximale", GAUGE,
                memoire.getMax() > 0 ? memoire.getMax() : memoire.getCommitted());
        simple(sortie, "guetteur_jvm_fils", "Fils actifs", GAUGE,
                java.lang.management.ManagementFactory.getThreadMXBean().getThreadCount());
        long gcMs = java.lang.management.ManagementFactory.getGarbageCollectorMXBeans().stream()
                .mapToLong(g -> Math.max(0, g.getCollectionTime())).sum();
        simple(sortie, "guetteur_jvm_gc_secondes_total", "Temps cumulé passé à ramasser les miettes", COUNTER,
                gcMs / 1000.0);
        simple(sortie, "guetteur_jvm_demarrage_timestamp_seconds", "Date de démarrage de la JVM, secondes epoch", GAUGE,
                java.lang.management.ManagementFactory.getRuntimeMXBean().getStartTime() / 1000);
    }

    private static void simple(StringBuilder sortie, String nom, String aide, String type, double valeur) {
        entete(sortie, nom, aide, type);
        sortie.append(nom).append(' ').append(nombre(valeur)).append('\n');
    }

    private static String nombre(double v) {
        return v == Math.rint(v) && Math.abs(v) < 1e15 ? String.valueOf((long) v) : String.valueOf(v);
    }

    private static void serie(StringBuilder sortie, String nom, String aide, List<Donnees.Surveille> objets,
            java.util.function.ToDoubleFunction<Donnees.Surveille> valeur) {
        entete(sortie, nom, aide, GAUGE);
        for (var s : objets) {
            double v = valeur.applyAsDouble(s);
            sortie.append(nom).append("{hote=\"").append(echapper(s.definition().hote())).append("\",service=\"")
                    .append(echapper(s.definition().service() == null ? "" : s.definition().service())).append("\"} ")
                    .append(nombre(v)).append('\n');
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
