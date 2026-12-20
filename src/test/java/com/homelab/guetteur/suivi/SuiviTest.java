package com.homelab.guetteur.suivi;

import com.homelab.guetteur.livestatus.CommandesExternes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.Configuration;
import com.homelab.guetteur.execution.ResultatControle;
import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.modele.Donnees;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

class SuiviTest {

    private final Base base = Base.memoire();
    private final AtomicLong horloge = new AtomicLong(1_000);
    private final List<String> relances = new ArrayList<>();
    private Donnees donnees;
    private Suivi suivi;
    private Traitement traitement;
    private CommandesExternes commandes;

    SuiviTest() {
        demarrer();
    }

    private void demarrer() {
        var minute = Duration.ofMinutes(1);
        donnees = new Donnees(new Configuration(
                List.of(new Configuration.Supervise("h", null, "h", "127.0.0.1", "c", List.of("c"), minute, minute, 1)),
                List.of(new Configuration.Supervise("h", "s", "h", "127.0.0.1", "c", List.of("c"), minute, minute, 1))));
        var journal = new Journal(base, donnees, horloge::get);
        suivi = new Suivi(base, donnees, horloge::get, journal);
        traitement = new Traitement(horloge::get, List.of(journal, suivi));
        commandes = new CommandesExternes(donnees, suivi, journal, traitement,
                (cible, quand, force) -> relances.add(cible.definition().service() + "@" + quand + " " + force));
    }

    private void resultat(int code) {
        traitement.appliquer(donnees.trouver("h", "s").orElseThrow(), new ResultatControle(code, "sortie", "", "", 1));
    }

    private Object service(String colonne) {
        return donnees.trouver("h", "s").orElseThrow().ligne().get(colonne);
    }

    private List<Map<String, Object>> table(String nom) {
        return donnees.table(nom).orElseThrow().lignes();
    }

    @Test
    void acquittementVisibleAvecSonCommentaireEtLeveAuRetablissement() {
        resultat(2);
        assertTrue(commandes.executer("[1] ACKNOWLEDGE_SVC_PROBLEM;h;s;2;1;1;idir;je regarde; vraiment"));
        assertEquals(1, service("acknowledged"));
        assertEquals(2, service("acknowledgement_type"));
        var commentaire = table("comments").getFirst();
        assertEquals("h", commentaire.get("host_name"));
        assertEquals("s", commentaire.get("service_description"));
        assertEquals("je regarde; vraiment", commentaire.get("comment"));
        assertEquals(4, commentaire.get("entry_type"));
        assertEquals(List.of(commentaire.get("id")), service("comments"));
        resultat(1);
        assertEquals(1, service("acknowledged"), "un acquittement collant survit à un changement de problème");
        resultat(0);
        assertEquals(0, service("acknowledged"));
        assertTrue(table("comments").isEmpty());
    }

    @Test
    void downtimeFixeCommenceEtFinit() {
        commandes.executer("[1] SCHEDULE_SVC_DOWNTIME;h;s;1000;4600;1;0;0;idir;maintenance");
        assertEquals(1, service("scheduled_downtime_depth"));
        assertEquals("maintenance", table("downtimes").getFirst().get("comment"));
        horloge.set(4600);
        suivi.tic();
        assertEquals(0, service("scheduled_downtime_depth"));
        assertTrue(table("downtimes").isEmpty());
    }

    @Test
    void downtimeFlexibleAttendLeProblemeEtSAnnule() {
        commandes.executer("[1] SCHEDULE_SVC_DOWNTIME;h;s;1000;4600;0;0;60;idir;au cas où");
        assertEquals(0, service("scheduled_downtime_depth"));
        resultat(2);
        assertEquals(1, service("scheduled_downtime_depth"));
        commandes.executer("[1] DEL_SVC_DOWNTIME;" + table("downtimes").getFirst().get("id"));
        assertEquals(0, service("scheduled_downtime_depth"));
        assertTrue(table("downtimes").isEmpty());
    }

    @Test
    void commentairesDowntimesEtAcquittementsSurviventAuRedemarrage() {
        resultat(2);
        commandes.executer("[1] ACKNOWLEDGE_SVC_PROBLEM;h;s;1;0;1;idir;ack");
        commandes.executer("[1] ADD_HOST_COMMENT;h;1;idir;note");
        commandes.executer("[1] SCHEDULE_HOST_SVC_DOWNTIME;h;1000;4600;1;0;0;idir;tout");
        demarrer();
        // premier résultat après redémarrage : l'état d'avant est inconnu, ce n'est pas un changement
        resultat(2);
        assertEquals(1, service("acknowledged"));
        assertEquals(1, service("scheduled_downtime_depth"));
        assertEquals(2, table("comments").size());
        commandes.executer("[1] DEL_ALL_HOST_COMMENTS;h");
        commandes.executer("[1] REMOVE_SVC_ACKNOWLEDGEMENT;h;s");
        demarrer();
        assertTrue(table("comments").isEmpty());
        assertEquals(0, service("acknowledged"));
    }

    @Test
    void resultatPassifRelanceEtInterrupteurs() {
        commandes.executer("[1] PROCESS_SERVICE_CHECK_RESULT;h;s;2;en panne|x=1");
        assertEquals(2, service("state"));
        assertEquals("en panne", service("plugin_output"));
        assertEquals("x=1", service("perf_data"));
        commandes.executer("[1] DISABLE_PASSIVE_SVC_CHECKS;h;s");
        commandes.executer("[1] PROCESS_SERVICE_CHECK_RESULT;h;s;0;ok");
        assertEquals(2, service("state"));
        commandes.executer("[1] SCHEDULE_FORCED_SVC_CHECK;h;s;1000");
        commandes.executer("[1] SCHEDULE_HOST_CHECK;h;2000");
        assertEquals(List.of("s@1000 true", "null@2000 false"), relances);
        commandes.executer("[1] DISABLE_SVC_NOTIFICATIONS;h;s");
        assertEquals(0, service("notifications_enabled"));
        commandes.executer("[1] DISABLE_SVC_CHECK;h;s");
        assertEquals(0, service("active_checks_enabled"));
    }

    @Test
    void commandeInconnueOuMalFormeeSansEffetNiException() {
        assertFalse(commandes.executer("[1] SHUTDOWN_PROGRAM"));
        assertFalse(commandes.executer("[1] ADD_SVC_COMMENT;h;absent;1;idir;x"));
        assertFalse(commandes.executer("[1] SCHEDULE_SVC_DOWNTIME;h;s;pas-un-nombre;2;1;0;0;a;b"));
        assertFalse(commandes.executer("n'importe quoi"));
        assertFalse(commandes.executer("[1] ADD_SVC_COMMENT;h"));
        assertTrue(table("comments").isEmpty());
    }
}
