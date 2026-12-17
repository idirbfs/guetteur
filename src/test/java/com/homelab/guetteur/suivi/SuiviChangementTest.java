package com.homelab.guetteur.suivi;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.homelab.guetteur.config.Configuration;
import com.homelab.guetteur.config.Partage;
import com.homelab.guetteur.livestatus.Analyseur;
import com.homelab.guetteur.livestatus.Donnees;
import com.homelab.guetteur.livestatus.Executeur;
import com.homelab.guetteur.livestatus.Requete;
import java.time.Duration;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Répartition dynamique : commentaires, downtimes et acquittements suivent l'hôte qui entre ou sort. */
class SuiviChangementTest {

    private static Configuration.Supervise hote(String nom) {
        var minute = Duration.ofMinutes(1);
        return new Configuration.Supervise(nom, null, nom, "127.0.0.1", "c", List.of("c"), minute, minute, 1);
    }

    private static Configuration.Supervise service(String hote) {
        var minute = Duration.ofMinutes(1);
        return new Configuration.Supervise(hote, "s", hote, "127.0.0.1", "c", List.of("c"), minute, minute, 1);
    }

    private static List<List<Object>> interroger(Donnees donnees, String... lignes) {
        var requete = (Requete) Analyseur.analyser(List.of(lignes));
        return Executeur.executer(requete, donnees.table(requete.table(), requete.periode()).orElseThrow()).lignes();
    }

    @Test
    void lesCommentairesLesArretsEtLesAcquittementsQuittentEtRejoignentLHote() {
        var complete = new Configuration(List.of(hote("h1"), hote("h2")), List.of(service("h1"), service("h2")));
        var donnees = new Donnees(complete);
        var base = Base.memoire();
        var journal = new Journal(base, donnees, () -> 1_000);
        var suivi = new Suivi(base, donnees, () -> 1_000, journal);
        donnees.surChangement(new Donnees.Ecouteur() {
            @Override
            public void ajoutes(List<Donnees.Surveille> objets) {
                suivi.ajouter(objets);
            }

            @Override
            public void retires(List<Donnees.Surveille> objets) {
                suivi.retirer(objets);
            }
        });
        var h2 = donnees.trouver("h2", "s").orElseThrow();
        h2.ligne().maj(java.util.Map.of("state", 2));
        suivi.commenter(h2, 1, "alice", "note pour h2", false);
        suivi.acquitter(h2, false, "alice", "je regarde", false);
        suivi.planifierArret(h2, 5_000, 6_000, true, 0, "alice", "maintenance");
        assertEquals(2, interroger(donnees, "GET comments", "Columns: id").size());
        assertEquals(1, interroger(donnees, "GET downtimes", "Columns: id").size());

        donnees.appliquer(Partage.restreindre(complete, Set.of("h1")::contains));
        assertEquals(0, interroger(donnees, "GET comments", "Columns: id").size(), "le commentaire de h2 est parti");
        assertEquals(0, interroger(donnees, "GET downtimes", "Columns: id").size());
        assertEquals(2, base.sql().sql("select count(*) from commentaire").query(Integer.class).single(),
                "gardés en base pour le nouveau propriétaire");

        donnees.appliquer(complete);
        assertEquals(2, interroger(donnees, "GET comments", "Columns: id").size(), "relus en revenant");
        assertEquals(1, interroger(donnees, "GET downtimes", "Columns: id").size());
        var revenu = donnees.trouver("h2", "s").orElseThrow();
        assertEquals(1, revenu.ligne().get("acknowledged"));
        assertEquals(2, ((List<?>) revenu.ligne().get("comments")).size());
    }
}
