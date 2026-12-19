package com.homelab.guetteur.suivi;

import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.livestatus.Donnees;
import com.homelab.guetteur.livestatus.Periode;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;

/** Le journal des événements, au format Nagios, servi par la table {@code log}. */
public class Journal implements Traitement.Observateur {

    public static final int ALERTE = 1;
    public static final int NOTIFICATION = 3;
    public static final int COMMANDE = 5;
    public static final int ETAT = 6;

    private static final List<String> ETATS_SERVICE = List.of("OK", "WARNING", "CRITICAL", "UNKNOWN");
    private static final List<String> ETATS_HOTE = List.of("UP", "DOWN", "UNREACHABLE");
    // shortcut: une requête rend au plus les N événements les plus récents de sa période ; pousser les filtres
    // d'hôte et de service dans le SQL si les rapports sur une longue période sont tronqués.

    public record Evenement(long instant, int classe, String type, String hote, String service, String contact,
            String commande, int etat, String typeEtat, int essai, String sortie, String options) {
    }

    private final Base base;
    private final Donnees donnees;
    private final LongSupplier horloge;
    private final int lignesMax;

    public Journal(Base base, Donnees donnees, LongSupplier horloge) {
        this(base, donnees, horloge, 200_000);
    }

    /** @param lignesMax événements au plus rendus par une requête (les plus récents de la période) */
    public Journal(Base base, Donnees donnees, LongSupplier horloge, int lignesMax) {
        this.lignesMax = lignesMax;
        this.base = base;
        this.donnees = donnees;
        this.horloge = horloge;
        donnees.fournir("log", this::lignes);
    }

    /** Journalise le premier état, chaque étape d'un problème et chaque changement ; pas les répétitions. */
    @Override
    public void apres(Donnees.Surveille cible, Traitement.Transition t) {
        boolean durci = t.type() == 1 && t.typeAvant() == 0;
        boolean essaiSoft = t.type() == 0;
        if (t.connuAvant() && !t.change() && !durci && !essaiSoft) {
            return;
        }
        boolean premier = !t.connuAvant() && t.etat() == 0;
        etat(premier ? ETAT : ALERTE, premier ? "INITIAL " + genre(cible) + " STATE" : genre(cible) + " ALERT", cible,
                t.etat(), t.type(), t.essai(), t.sortie());
    }

    /** Une photographie de tous les états connus : les rapports de disponibilité en ont besoin. */
    public void etatsCourants() {
        for (var cible : donnees.surveilles()) {
            var l = cible.ligne();
            if (Integer.valueOf(1).equals(l.get("has_been_checked"))) {
                etat(ETAT, "CURRENT " + genre(cible) + " STATE", cible, ((Number) l.get("state")).intValue(),
                        ((Number) l.get("state_type")).intValue(), ((Number) l.get("current_attempt")).intValue(),
                        String.valueOf(l.get("plugin_output")));
            }
        }
    }

    private void etat(int classe, String type, Donnees.Surveille cible, int etat, int typeEtat, int essai,
            String sortie) {
        var noms = cible.definition().service() == null ? ETATS_HOTE : ETATS_SERVICE;
        String dur = typeEtat == 1 ? "HARD" : "SOFT";
        ecrire(new Evenement(horloge.getAsLong(), classe, type, cible.definition().hote(), service(cible), "", "", etat,
                dur, essai, sortie, objet(cible) + ";" + noms.get(etat) + ";" + dur + ";" + essai + ";" + sortie));
    }

    /** STARTED, STOPPED ou CANCELLED. */
    public void arret(Donnees.Surveille cible, String etape) {
        String options = objet(cible) + ";" + etape + "; downtime planifié";
        ecrire(new Evenement(horloge.getAsLong(), ALERTE, genre(cible) + " DOWNTIME ALERT", cible.definition().hote(),
                service(cible), "", "", 0, "", 0, "", options));
    }

    /** STARTED ou STOPPED. */
    public void oscillation(Donnees.Surveille cible, boolean debut) {
        String options = objet(cible) + ";" + (debut ? "STARTED" : "STOPPED") + "; oscillation d'état";
        ecrire(new Evenement(horloge.getAsLong(), ALERTE, genre(cible) + " FLAPPING ALERT", cible.definition().hote(),
                service(cible), "", "", 0, "", 0, "", options));
    }

    public void commande(String texte) {
        ecrire(new Evenement(horloge.getAsLong(), COMMANDE, "EXTERNAL COMMAND", "", "", "", "", 0, "", 0, "", texte));
    }

    public void ecrire(Evenement e) {
        base.sql().sql("insert into evenement (instant, classe, type, hote, service, contact, commande, etat, type_etat,"
                        + " essai, sortie, options, replica) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)")
                .params(e.instant(), e.classe(), e.type(), e.hote(), e.service(), e.contact(), e.commande(), e.etat(),
                        e.typeEtat(), e.essai(), propre(e.sortie()), propre(e.options()), base.replica())
                .update();
    }

    public void purger(int joursConserves) {
        base.sql().sql("delete from evenement where instant < ?")
                .param(horloge.getAsLong() - joursConserves * 86_400L).update();
    }

    private List<Map<String, Object>> lignes(Periode periode) {
        // répartition dynamique : les événements d'un hôte suivent l'hôte, quel que soit le réplica qui les a écrits
        String filtre = base.parHote() ? "(hote = any(?) or (hote = '' and replica = ?))" : "replica = ?";
        var parametres = base.parHote()
                ? List.<Object>of(periode.depuis(), periode.jusqua(), base.hotes(), base.replica(), lignesMax)
                : List.<Object>of(periode.depuis(), periode.jusqua(), base.replica(), lignesMax);
        var lignes = new ArrayList<Map<String, Object>>(base.sql()
                .sql("select * from evenement where instant >= ? and instant <= ? and " + filtre
                        + " order by instant desc, id desc limit ?")
                .params(parametres)
                .query((r, n) -> {
                    String hote = r.getString("hote");
                    String service = r.getString("service");
                    long instant = r.getLong("instant");
                    String type = r.getString("type");
                    String options = r.getString("options");
                    Map<String, Object> v = Map.ofEntries(Map.entry("time", instant), Map.entry("lineno", n),
                            Map.entry("class", r.getInt("classe")), Map.entry("type", type),
                            Map.entry("options", options), Map.entry("message", "[" + instant + "] " + type + ": " + options),
                            Map.entry("host_name", hote), Map.entry("service_description", service),
                            Map.entry("contact_name", r.getString("contact")),
                            Map.entry("command_name", r.getString("commande")), Map.entry("state", r.getInt("etat")),
                            Map.entry("state_type", r.getString("type_etat")), Map.entry("attempt", r.getInt("essai")),
                            Map.entry("plugin_output", r.getString("sortie")));
                    return donnees.annexe("log", v, hote, service);
                })
                .list());
        Collections.reverse(lignes);
        return lignes;
    }

    private static String propre(String texte) {
        return texte.replace("\0", "");
    }

    private static String genre(Donnees.Surveille cible) {
        return cible.definition().service() == null ? "HOST" : "SERVICE";
    }

    private static String service(Donnees.Surveille cible) {
        return cible.definition().service() == null ? "" : cible.definition().service();
    }

    private static String objet(Donnees.Surveille cible) {
        return cible.definition().service() == null ? cible.definition().hote()
                : cible.definition().hote() + ";" + cible.definition().service();
    }
}
