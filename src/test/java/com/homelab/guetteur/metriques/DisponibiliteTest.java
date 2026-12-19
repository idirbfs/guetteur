package com.homelab.guetteur.metriques;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class DisponibiliteTest {

    private final AtomicLong millis = new AtomicLong(1_000_000);
    private final Activite activite = new Activite(millis::get);
    private final AtomicInteger objets = new AtomicInteger(50);

    private Disponibilite disponibilite(boolean controlesActifs) {
        return new Disponibilite(controlesActifs, objets::get, activite, millis::get);
    }

    private void resultats(int n) {
        for (int i = 0; i < n; i++) {
            activite.apres(null, null);
        }
    }

    @Test
    void sansControlesActifsIlNYARienAVerifierEtLePodEstPret() {
        assertTrue(disponibilite(false).prete());
    }

    @Test
    void sansAucunObjetIlNYARienAControlerEtLePodEstPret() {
        objets.set(0);
        assertTrue(disponibilite(true).prete());
    }

    @Test
    void avecDesControlesActifsOnAttendLesPremiersResultats() {
        var d = disponibilite(true);
        assertFalse(d.prete());
        assertEquals("0 résultat sur 3 attendus", d.raison());
        resultats(2);
        assertFalse(d.prete());
        assertEquals("2 résultats sur 3 attendus", d.raison());
        resultats(1);
        assertTrue(d.prete());
    }

    @Test
    void ilNAttendJamaisPlusDeResultatsQueDObjets() {
        objets.set(2);
        resultats(2);
        assertTrue(disponibilite(true).prete());
    }

    @Test
    void unEchecRecentDEcritureDeLaSuiteEmpecheLaDisponibilite() {
        resultats(5);
        activite.echecSuite();
        var d = disponibilite(true);
        assertFalse(d.prete());
        assertEquals("échec d'écriture des résultats il y a moins de 60 s", d.raison());
        millis.addAndGet(61_000);
        assertTrue(d.prete());
    }

    @Test
    void unePodPretLResteMemeApresUnNouvelEchec() {
        resultats(5);
        var d = disponibilite(true);
        assertTrue(d.prete());
        activite.echecSuite();
        assertTrue(d.prete(), "la disponibilité sert à la mise à jour, elle ne doit pas retirer un pod du service en pleine panne");
    }
}
