package com.homelab.guetteur.livestatus;

import com.homelab.guetteur.suivi.Journal;
import com.homelab.guetteur.suivi.Suivi;

import com.homelab.guetteur.alerte.Notificateur;
import com.homelab.guetteur.execution.Planificateur;
import com.homelab.guetteur.execution.ResultatControle;
import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.modele.Donnees;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Commandes externes Nagios envoyées par Thruk. Les arguments ne sont jamais journalisés. */
public class CommandesExternes {
    private static final String SCHEDULE = "SCHEDULE_";
    private static final String ACTIVE_CHECKS_ENABLED = "active_checks_enabled";
    private static final String NOTIFICATIONS_ENABLED = "notifications_enabled";
    private static final String ACCEPT_PASSIVE_CHECKS = "accept_passive_checks";
    private static final String ENABLE = "ENABLE_";
    private static final String DISABLE = "DISABLE_";


    private static final Logger LOG = LoggerFactory.getLogger(CommandesExternes.class);
    private static final Pattern FORME = Pattern.compile("\\[\\d+] ([A-Z0-9_]+)(?:;(.*))?");

    /** {@code portee} : SVC (hôte;service), HOTE (hôte), SERVICES (les services d'un hôte). */
    private enum Portee { SVC, HOTE, SERVICES }

    private record Commande(int arguments, java.util.function.Consumer<String[]> action) {
    }

    private final Donnees donnees;
    private final Suivi suivi;
    private final Journal journal;
    private final Map<String, Commande> commandes = new HashMap<>();

    public CommandesExternes(Donnees donnees, Suivi suivi, Journal journal, Traitement traitement,
            Planificateur planificateur) {
        this.journal = journal;
        this.donnees = donnees;
        this.suivi = suivi;

        parObjet("ACKNOWLEDGE_SVC_PROBLEM", Portee.SVC, 5,
                (c, a) -> suivi.acquitter(c, "2".equals(a[0]), a[3], a[4], "1".equals(a[2])));
        parObjet("ACKNOWLEDGE_HOST_PROBLEM", Portee.HOTE, 5,
                (c, a) -> suivi.acquitter(c, "2".equals(a[0]), a[3], a[4], "1".equals(a[2])));
        parObjet("REMOVE_SVC_ACKNOWLEDGEMENT", Portee.SVC, 0, (c, a) -> suivi.retirerAcquittement(c));
        parObjet("REMOVE_HOST_ACKNOWLEDGEMENT", Portee.HOTE, 0, (c, a) -> suivi.retirerAcquittement(c));

        parObjet("ADD_SVC_COMMENT", Portee.SVC, 3,
                (c, a) -> suivi.commenter(c, Suivi.SAISI, a[1], a[2], "1".equals(a[0])));
        parObjet("ADD_HOST_COMMENT", Portee.HOTE, 3,
                (c, a) -> suivi.commenter(c, Suivi.SAISI, a[1], a[2], "1".equals(a[0])));
        parObjet("DEL_ALL_SVC_COMMENTS", Portee.SVC, 0, (c, a) -> suivi.supprimerCommentaires(c));
        parObjet("DEL_ALL_HOST_COMMENTS", Portee.HOTE, 0, (c, a) -> suivi.supprimerCommentaires(c));
        for (String nom : List.of("DEL_SVC_COMMENT", "DEL_HOST_COMMENT")) {
            commandes.put(nom, new Commande(1, a -> suivi.supprimerCommentaire(Long.parseLong(a[0]))));
        }
        for (String nom : List.of("DEL_SVC_DOWNTIME", "DEL_HOST_DOWNTIME")) {
            commandes.put(nom, new Commande(1, a -> suivi.supprimerArret(Long.parseLong(a[0]))));
        }
        // début;fin;fixe;déclencheur;durée;auteur;commentaire
        BiConsumer<Donnees.Surveille, String[]> arret = (c, a) -> suivi.planifierArret(c, Long.parseLong(a[0]),
                Long.parseLong(a[1]), "1".equals(a[2]), Long.parseLong(a[4]), a[5], a[6]);
        parObjet("SCHEDULE_SVC_DOWNTIME", Portee.SVC, 7, arret);
        parObjet("SCHEDULE_HOST_DOWNTIME", Portee.HOTE, 7, arret);
        parObjet("SCHEDULE_HOST_SVC_DOWNTIME", Portee.SERVICES, 7, arret);

        for (boolean force : new boolean[] {false, true}) {
            String f = force ? "FORCED_" : "";
            BiConsumer<Donnees.Surveille, String[]> relance =
                    (c, a) -> planificateur.relancer(c, Long.parseLong(a[0]), force);
            parObjet(SCHEDULE + f + "SVC_CHECK", Portee.SVC, 1, relance);
            parObjet(SCHEDULE + f + "HOST_CHECK", Portee.HOTE, 1, relance);
            parObjet(SCHEDULE + f + "HOST_SVC_CHECKS", Portee.SERVICES, 1, relance);
        }

        interrupteur("SVC_CHECK", Portee.SVC, ACTIVE_CHECKS_ENABLED);
        interrupteur("HOST_CHECK", Portee.HOTE, ACTIVE_CHECKS_ENABLED);
        interrupteur("HOST_SVC_CHECKS", Portee.SERVICES, ACTIVE_CHECKS_ENABLED);
        interrupteur("SVC_NOTIFICATIONS", Portee.SVC, NOTIFICATIONS_ENABLED);
        interrupteur("HOST_NOTIFICATIONS", Portee.HOTE, NOTIFICATIONS_ENABLED);
        interrupteur("HOST_SVC_NOTIFICATIONS", Portee.SERVICES, NOTIFICATIONS_ENABLED);
        interrupteur("PASSIVE_SVC_CHECKS", Portee.SVC, ACCEPT_PASSIVE_CHECKS);
        interrupteur("PASSIVE_HOST_CHECKS", Portee.HOTE, ACCEPT_PASSIVE_CHECKS);
        interrupteur("SVC_FLAP_DETECTION", Portee.SVC, "flap_detection_enabled");
        interrupteur("HOST_FLAP_DETECTION", Portee.HOTE, "flap_detection_enabled");
        general("NOTIFICATIONS", "enable_notifications", ENABLE, DISABLE);
        general("FLAP_DETECTION", "enable_flap_detection", ENABLE, DISABLE);
        general("EXECUTING_SVC_CHECKS", "execute_service_checks", "START_", "STOP_");
        general("EXECUTING_HOST_CHECKS", "execute_host_checks", "START_", "STOP_");

        parObjet("PROCESS_SERVICE_CHECK_RESULT", Portee.SVC, 2, (c, a) -> passif(traitement, c, a));
        parObjet("PROCESS_HOST_CHECK_RESULT", Portee.HOTE, 2, (c, a) -> passif(traitement, c, a));
    }

    /** Bouton « redémarrer » de Thruk et rechargement de son outil de configuration. */
    public void surRedemarrage(Runnable redemarrage) {
        for (String nom : List.of("RESTART_PROGRAM", "RESTART_PROCESS")) {
            commandes.put(nom, new Commande(0, a -> redemarrage.run()));
        }
    }

    /** Les commandes qui demandent un notificateur. */
    public void avecNotifications(Notificateur notificateur) {
        for (var portee : List.of(Portee.SVC, Portee.HOTE)) {
            String genre = portee == Portee.SVC ? "SVC" : "HOST";
            parObjet("ACKNOWLEDGE_" + genre + "_PROBLEM", portee, 5, (c, a) -> {
                suivi.acquitter(c, "2".equals(a[0]), a[3], a[4], "1".equals(a[2]));
                if ("1".equals(a[1])) {
                    notificateur.annoncer(c, "ACKNOWLEDGEMENT", a[3], a[4]);
                }
            });
            parObjet("SEND_CUSTOM_" + genre + "_NOTIFICATION", portee, 3,
                    (c, a) -> notificateur.annoncer(c, "CUSTOM", a[1], a[2]));
            parObjet("DELAY_" + genre + "_NOTIFICATION", portee, 1,
                    (c, a) -> notificateur.retarder(c, Long.parseLong(a[0])));
        }
    }

    private static void passif(Traitement traitement, Donnees.Surveille cible, String[] a) {
        if (!Integer.valueOf(1).equals(cible.ligne().get(ACCEPT_PASSIVE_CHECKS))) {
            return;
        }
        int code = Integer.parseInt(a[0]);
        // PROCESS_HOST_CHECK_RESULT parle en états d'hôte (0 UP, 1 DOWN), pas en codes de plugin
        if (cible.definition().service() == null && code != 0) {
            code = 2;
        }
        String[] sortie = a[1].split("\\|", 2);
        traitement.appliquer(cible, new ResultatControle(code >= 0 && code <= 3 ? code : 3, sortie[0],
                sortie.length > 1 ? sortie[1] : "", "", 0));
    }

    private void parObjet(String nom, Portee portee, int arguments, BiConsumer<Donnees.Surveille, String[]> action) {
        int cle = portee == Portee.SVC ? 2 : 1;
        commandes.put(nom, new Commande(cle + arguments, a -> {
            var reste = java.util.Arrays.copyOfRange(a, cle, a.length);
            var cible = donnees.trouver(a[0], portee == Portee.SVC ? a[1] : "")
                    .orElseThrow(() -> new IllegalArgumentException("objet inconnu"));
            if (portee == Portee.SERVICES) {
                donnees.services(a[0]).forEach(s -> action.accept(s, reste));
            } else {
                action.accept(cible, reste);
            }
        }));
    }

    private void interrupteur(String suffixe, Portee portee, String colonne) {
        parObjet(ENABLE + suffixe, portee, 0, (c, a) -> c.ligne().maj(Map.of(colonne, 1)));
        parObjet(DISABLE + suffixe, portee, 0, (c, a) -> c.ligne().maj(Map.of(colonne, 0)));
    }

    private void general(String suffixe, String colonne, String oui, String non) {
        commandes.put(oui + suffixe, new Commande(0, a -> donnees.statut().maj(Map.of(colonne, 1))));
        commandes.put(non + suffixe, new Commande(0, a -> donnees.statut().maj(Map.of(colonne, 0))));
    }

    /** Rend faux si la commande n'a pas pu être exécutée ; Livestatus, lui, ne répond rien. */
    public boolean executer(String ligne) {
        Matcher m = FORME.matcher(ligne.strip());
        Commande commande = m.matches() ? commandes.get(m.group(1)) : null;
        if (commande == null) {
            LOG.warn("Commande non prise en charge : {}", m.matches() ? m.group(1) : "(forme inconnue)");
            return false;
        }
        // le dernier argument garde ses « ; »
        String[] arguments = commande.arguments() == 0 ? new String[0]
                : String.valueOf(m.group(2)).split(";", commande.arguments());
        if (arguments.length != commande.arguments()) {
            LOG.warn("Commande {} : {} argument(s) attendu(s)", m.group(1), commande.arguments());
            return false;
        }
        try {
            commande.action().accept(arguments);
            // les résultats passifs sont trop nombreux, et leur sortie est déjà dans l'alerte qu'ils causent
            if (!m.group(1).startsWith("PROCESS_")) {
                journal.commande(ligne.substring(ligne.indexOf(']') + 2).strip());
            }
            return true;
        } catch (RuntimeException e) {
            LOG.warn("Commande {} refusée : {}", m.group(1), e.getClass().getSimpleName());
            return false;
        }
    }
}
