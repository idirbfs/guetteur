package com.homelab.guetteur.suivi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.homelab.guetteur.config.Configuration;
import com.homelab.guetteur.execution.ResultatControle;
import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.livestatus.Donnees;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Défauts trouvés par la relecture indépendante. */
class RelectureSuiviTest {

    private final Base base = Base.memoire();
    private final Donnees donnees = donnees();
    private final Journal journal = new Journal(base, donnees, () -> 1000);
    private final Suivi suivi = new Suivi(base, donnees, () -> 1000, journal);
    private final Traitement traitement = new Traitement(() -> 1000, List.of(suivi));
    private final Donnees.Surveille service = donnees.trouver("h", "s").orElseThrow();

    private static Donnees donnees() {
        var minute = Duration.ofMinutes(1);
        return new Donnees(new Configuration(
                List.of(new Configuration.Supervise("h", null, "h", "::1", "c", List.of("c"), minute, minute, 1)),
                List.of(new Configuration.Supervise("h", "s", "h", "::1", "c", List.of("c"), minute, minute, 1))));
    }

    private void resultat(int code) {
        traitement.appliquer(service, new ResultatControle(code, "x", "", "", 1));
    }

    @Test
    void unResultatEtUneCommandeSimultanesNeSInterbloquentPas() throws InterruptedException {
        var resultats = Thread.ofPlatform().daemon().start(() -> {
            for (int i = 0; i < 4_000; i++) {
                resultat(i % 3);
            }
        });
        var commandes = Thread.ofPlatform().daemon().start(() -> {
            for (int i = 0; i < 4_000; i++) {
                suivi.acquitter(service, true, "a", "t", false);
                suivi.retirerAcquittement(service);
            }
        });
        resultats.join(Duration.ofSeconds(40));
        commandes.join(Duration.ofSeconds(40));
        assertFalse(resultats.isAlive() || commandes.isAlive(), "interblocage");
    }

    @Test
    void unePanneDeBaseNeLaissePasLObjetAcquitteNiEnArret() {
        resultat(2);
        suivi.acquitter(service, false, "a", "t", false);
        suivi.planifierArret(service, 900, 5000, true, 0, "a", "arrêt");
        base.sql().sql("alter table acquittement rename to acquittement_absent").update();
        base.sql().sql("alter table arret rename to arret_absent").update();
        resultat(0);
        suivi.supprimerArret((long) ((List<?>) service.ligne().get("downtimes")).getFirst());
        assertEquals(0, service.ligne().get("acknowledged"));
        assertEquals(0, service.ligne().get("scheduled_downtime_depth"));
        base.sql().sql("alter table acquittement_absent rename to acquittement").update();
        base.sql().sql("alter table arret_absent rename to arret").update();
        suivi.tic();
        assertEquals(0, base.sql().sql("select count(*) from acquittement").query(Integer.class).single());
        assertEquals(0, base.sql().sql("select count(*) from arret").query(Integer.class).single());
    }
}
