package com.homelab.guetteur.config;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;

public record Configuration(List<Supervise> hotes, List<Supervise> services, Map<String, Groupe> groupesHotes,
        Map<String, Groupe> groupesServices, Map<String, Contact> contacts, Map<String, Groupe> groupesContacts,
        Map<String, PeriodeHoraire> periodes, Map<String, List<String>> commandes, Map<String, String> ressources,
        List<Escalade> escalades, List<Dependance> dependances) {

    public Configuration(List<Supervise> hotes, List<Supervise> services) {
        this(hotes, services, Map.of(), Map.of(), Map.of(), Map.of(), Map.of("24x7", PeriodeHoraire.TOUJOURS),
                Map.of(), Map.of(), List.of(), List.of());
    }

    /** Un hôte ({@code service} nul) ou un service, avec sa commande déjà découpée en arguments. */
    public record Supervise(String hote, String service, String alias, String adresse, String commande,
            List<String> arguments, Duration intervalle, Duration reessai, int essaisMax, Options options) {

        public Supervise(String hote, String service, String alias, String adresse, String commande,
                List<String> arguments, Duration intervalle, Duration reessai, int essaisMax) {
            this(hote, service, alias, adresse, commande, arguments, intervalle, reessai, essaisMax, Options.DEFAUT);
        }
    }

    /** Lettres d'options Nagios : w u c r f s (services), d u r f s (hôtes). */
    public record Options(Set<String> contacts, Set<String> groupesContacts, Set<String> groupes,
            Duration intervalleNotification, Duration delaiNotification, String periodeNotification,
            Set<Character> optionsNotification, boolean notifications, boolean flapping, double seuilBas,
            double seuilHaut, List<String> parents, boolean fraicheur, Duration seuilFraicheur, boolean actifs,
            boolean passifs, String periodeControle, Map<String, String> variables, String notes, String urlNotes,
            String urlAction, String zone) {

        public static final Options DEFAUT = new Options(Set.of(), Set.of(), Set.of(), Duration.ofHours(1),
                Duration.ZERO, "24x7", Set.of('w', 'u', 'c', 'd', 'r', 'f', 's'), true, true, 25, 50, List.of(), false,
                Duration.ZERO, true, true, "24x7", Map.of(), "", "", "", "");
    }

    /** Membres : noms d'hôtes ou de contacts ; pour les services, « hôte\nservice ». */
    public record Groupe(String nom, String alias, List<String> membres) {
    }

    public record Contact(String nom, String alias, String email, String pager, String periodeHote,
            String periodeService, Set<Character> optionsHote, Set<Character> optionsService,
            List<String> commandesHote, List<String> commandesService, boolean notificationsHote,
            boolean notificationsService, boolean commandes) {
    }

    /** {@code service} vide : escalade d'hôte. {@code derniere} à 0 : sans fin. */
    public record Escalade(String hote, String service, int premiere, int derniere, Duration intervalle,
            String periode, Set<Character> options, Set<String> contacts, Set<String> groupesContacts) {
    }

    /** Objets désignés comme « hôte\nservice » (service vide pour un hôte). Lettres : o w u c d p n. */
    public record Dependance(String maitre, String dependant, Set<Character> bloqueControle,
            Set<Character> bloqueNotification) {
    }
}
