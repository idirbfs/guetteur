package com.homelab.guetteur.suivi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.Configuration;
import com.homelab.guetteur.execution.ResultatControle;
import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.livestatus.Analyseur;
import com.homelab.guetteur.livestatus.Donnees;
import com.homelab.guetteur.livestatus.Executeur;
import com.homelab.guetteur.livestatus.Periode;
import com.homelab.guetteur.livestatus.Requete;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class JournalTest {

    private final Base base = Base.memoire();
    private final AtomicLong horloge = new AtomicLong(1_000);
    private final Donnees donnees;
    private final Journal journal;
    private final Suivi suivi;
    private final Traitement traitement;

    JournalTest() {
        var minute = Duration.ofMinutes(1);
        donnees = new Donnees(new Configuration(
                List.of(new Configuration.Supervise("h", null, "h", "127.0.0.1", "c", List.of("c"), minute, minute, 2)),
                List.of(new Configuration.Supervise("h", "s", "h", "127.0.0.1", "c", List.of("c"), minute, minute, 2))));
        journal = new Journal(base, donnees, horloge::get);
        suivi = new Suivi(base, donnees, horloge::get, journal);
        traitement = new Traitement(horloge::get, List.of(journal, suivi));
    }

    private void resultat(int code) {
        horloge.addAndGet(10);
        traitement.appliquer(donnees.trouver("h", "s").orElseThrow(), new ResultatControle(code, "sortie " + code,
                "", "", 1));
    }

    private List<List<Object>> interroger(String... lignes) {
        var requete = (Requete) Analyseur.analyser(List.of(lignes));
        return Executeur.executer(requete, donnees.table(requete.table(), requete.periode()).orElseThrow()).lignes();
    }

    @Test
    void chaqueEtapeDUnProblemeEstJournaliseeMaisPasLesRepetitions() {
        resultat(0);
        resultat(0);
        resultat(2);
        resultat(2);
        resultat(2);
        resultat(0);
        var lignes = interroger("GET log", "Columns: type state state_type attempt host_name service_description");
        assertEquals(List.of(
                List.of("INITIAL SERVICE STATE", 0, "HARD", 1, "h", "s"),
                List.of("SERVICE ALERT", 2, "SOFT", 1, "h", "s"),
                List.of("SERVICE ALERT", 2, "HARD", 2, "h", "s"),
                List.of("SERVICE ALERT", 0, "HARD", 1, "h", "s")), lignes);
        assertEquals("[1030] SERVICE ALERT: h;s;CRITICAL;SOFT;1;sortie 2",
                interroger("GET log", "Columns: message", "Filter: time = 1030").getFirst().getFirst());
    }

    @Test
    void downtimeEtCommandeSontJournalises() {
        long id = suivi.planifierArret(donnees.trouver("h", "").orElseThrow(), 1000, 5000, true, 0, "a", "b");
        suivi.supprimerArret(id);
        journal.commande("DEL_HOST_DOWNTIME;1");
        assertEquals(List.of(
                List.of("HOST DOWNTIME ALERT", 1, "h;STARTED; downtime planifié"),
                List.of("HOST DOWNTIME ALERT", 1, "h;CANCELLED; downtime planifié"),
                List.of("EXTERNAL COMMAND", 5, "DEL_HOST_DOWNTIME;1")),
                interroger("GET log", "Columns: type class options"));
    }

    @Test
    void etatsCourantsEtPurge() {
        resultat(1);
        journal.etatsCourants();
        assertEquals(1, interroger("GET log", "Columns: type", "Filter: type = CURRENT SERVICE STATE").size());
        // l'hôte n'a jamais été contrôlé : rien à affirmer sur lui
        assertEquals(0, interroger("GET log", "Columns: type", "Filter: type = CURRENT HOST STATE").size());
        horloge.addAndGet(86_400 * 3);
        journal.purger(2);
        assertTrue(interroger("GET log", "Columns: type").isEmpty());
    }

    @Test
    void laPeriodeDUneRequeteEstDeduiteDesFiltresSurLeTemps() {
        assertEquals(new Periode(100, 200), periode("Filter: time >= 100", "Filter: time <= 200"));
        assertEquals(new Periode(100, 400),
                periode("Filter: time >= 100", "Filter: time < 200", "And: 2", "Filter: time >= 300",
                        "Filter: time <= 400", "And: 2", "Or: 2"));
        assertEquals(Periode.TOUT, periode("Filter: time >= 100", "Filter: class = 1", "Or: 2"));
        assertEquals(Periode.TOUT, periode("Filter: time >= 100", "Negate:"));
        assertEquals(new Periode(50, 50), periode("Filter: time = 50"));
    }

    private static Periode periode(String... filtres) {
        var lignes = new java.util.ArrayList<>(List.of("GET log"));
        lignes.addAll(List.of(filtres));
        return ((Requete) Analyseur.analyser(lignes)).periode();
    }
}
