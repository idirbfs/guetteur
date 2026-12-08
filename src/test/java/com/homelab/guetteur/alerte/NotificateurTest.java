package com.homelab.guetteur.alerte;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.execution.Executant;
import com.homelab.guetteur.execution.ResultatControle;
import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.livestatus.Donnees;
import com.homelab.guetteur.suivi.Base;
import com.homelab.guetteur.suivi.Journal;
import com.homelab.guetteur.suivi.Suivi;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class NotificateurTest {

    @TempDir
    Path racine;

    private final Base base = Base.memoire();
    private final AtomicLong horloge = new AtomicLong(10_000);
    private Donnees donnees;
    private Journal journal;
    private Suivi suivi;
    private Notificateur notificateur;
    private Traitement traitement;

    @BeforeEach
    void preparer() throws IOException {
        Path script = racine.resolve("notifier");
        Files.writeString(script, "#!/bin/sh\n[ \"$1\" = casse ] && exit 1\nshift\necho \"$@\" >> " + racine + "/envois\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        Files.writeString(racine.resolve("a.cfg"), """
                define command {
                    command_name c
                    command_line /p/c
                }
                define command {
                    command_name n
                    command_line %s/notifier $CONTACTPAGER$ $NOTIFICATIONTYPE$ $CONTACTNAME$ $SERVICESTATE$ "$SERVICEOUTPUT$"
                }
                define contact {
                    name                          modele
                    service_notification_commands n
                    host_notification_commands    n
                    register                      0
                }
                define contact {
                    use          modele
                    contact_name alice
                    service_notification_options c,r
                }
                define contact {
                    use          modele
                    contact_name chef
                }
                define host {
                    host_name     h
                    check_command c
                    contacts      alice
                    max_check_attempts 1
                }
                define service {
                    host_name             h
                    service_description   s
                    check_command         c
                    contacts              alice
                    max_check_attempts    2
                    notification_interval 10
                }
                define serviceescalation {
                    host_name             h
                    service_description   s
                    first_notification    2
                    last_notification     0
                    contacts              chef
                    notification_interval 5
                }
                """.formatted(racine));
        donnees = new Donnees(ChargeurConfiguration.charger(racine));
        journal = new Journal(base, donnees, horloge::get);
        suivi = new Suivi(base, donnees, horloge::get, journal);
        notificateur = new Notificateur(base, donnees, journal, new Executant(List.of(racine), Duration.ofSeconds(5)),
                horloge::get, () -> LocalDateTime.parse("2026-12-08T10:00"));
        traitement = new Traitement(horloge::get, List.of(journal, suivi, notificateur));
    }

    private void resultat(String service, int code) {
        traitement.appliquer(donnees.trouver("h", service).orElseThrow(),
                new ResultatControle(code, "sortie " + code, "", "", 1));
    }

    private void resultat(int code) {
        resultat("s", code);
    }

    @Test
    void unEnvoiEnEchecEstRetenteUnJourAvantDEtreAbandonne() {
        base.sql().sql("delete from notification").update();
        resultat(2);
        resultat(2);
        base.sql().sql("update notification set arguments = ?")
                .param("[\"" + racine + "/notifier\",\"casse\"]").update();
        for (int i = 0; i < 12; i++) {
            notificateur.envoyer();
            horloge.addAndGet(900);
        }
        assertEquals("ATTENTE", base.sql().sql("select statut from notification").query(String.class).single());
        horloge.addAndGet(86_400);
        notificateur.envoyer();
        assertEquals("ECHEC", base.sql().sql("select statut from notification").query(String.class).single());
    }

    @Test
    void uneCommandeDeNotificationHorsDesRepertoiresEstRefuseeAuDemarrage() {
        var erreur = org.junit.jupiter.api.Assertions.assertThrows(
                com.homelab.guetteur.config.ErreurConfiguration.class,
                () -> new Notificateur(base, donnees, journal,
                        new Executant(List.of(Path.of("/ailleurs")), Duration.ofSeconds(1)), horloge::get,
                        LocalDateTime::now));
        assertTrue(erreur.getMessage().contains("non autorisé"), erreur.getMessage());
    }

    @Test
    void leRetablissementVaAussiAuxContactsDeLEscalade() throws IOException {
        Path fichier = racine.resolve("a.cfg");
        Files.writeString(fichier, Files.readString(fichier)
                .replace("contacts              chef", "contacts              chef\n    escalation_options    c,r"));
        donnees = new Donnees(ChargeurConfiguration.charger(racine));
        notificateur = new Notificateur(base, donnees, journal, new Executant(List.of(racine), Duration.ofSeconds(5)),
                horloge::get, () -> LocalDateTime.parse("2026-12-08T10:00"));
        traitement = new Traitement(horloge::get, List.of(notificateur));
        resultat(2);
        resultat(2);
        horloge.addAndGet(700);
        resultat(2);
        resultat(0);
        assertTrue(demandes().stream().anyMatch(r -> r.startsWith("chef RECOVERY")), demandes().toString());
    }

    @Test
    void lesArgumentsDeCommandeNeVontPasDansLeJournal() {
        base.sql().sql("delete from notification").update();
        resultat(2);
        resultat(2);
        base.sql().sql("update notification set commande = 'n!jeton-secret'").update();
        notificateur.envoyer();
        var lignes = base.sql().sql("select options from evenement where type = 'SERVICE NOTIFICATION'")
                .query(String.class).list();
        assertEquals(1, lignes.size());
        assertTrue(!lignes.getFirst().contains("jeton-secret"), lignes.getFirst());
    }

    private List<String> demandes() {
        var demandes = base.sql().sql("select resume from notification order by id").query(String.class).list();
        base.sql().sql("delete from notification").update();
        return demandes;
    }

    private void minutes(int n) {
        horloge.addAndGet(n * 60L);
    }

    @Test
    void problemeDurRappelsEscaladeEtRetablissement() {
        resultat(0);
        resultat(2);
        assertEquals(List.of(), demandes(), "SOFT : personne n'est prévenu");
        resultat(2);
        assertEquals(List.of("alice PROBLEM 1 h;s CRITICAL"), demandes());
        minutes(9);
        resultat(2);
        assertEquals(List.of(), demandes());
        minutes(1);
        resultat(2);
        assertEquals(List.of("chef PROBLEM 2 h;s CRITICAL"), demandes());
        minutes(5);
        resultat(2);
        assertEquals(List.of("chef PROBLEM 3 h;s CRITICAL"), demandes());
        resultat(0);
        assertEquals(List.of("chef RECOVERY 3 h;s OK"), demandes());
        resultat(2);
        resultat(2);
        assertEquals(List.of("alice PROBLEM 1 h;s CRITICAL"), demandes(), "un nouveau problème repart de 1");
    }

    @Test
    void silences() {
        var service = donnees.trouver("h", "s").orElseThrow();
        // état que le contact ne veut pas
        resultat(1);
        resultat(1);
        assertEquals(List.of(), demandes());
        resultat(0);
        assertEquals(List.of(), demandes(), "pas de rétablissement sans alerte préalable");
        // hôte en panne : seule l'alerte de l'hôte part
        resultat("", 2);
        assertEquals(List.of("alice PROBLEM 1 h DOWN"), demandes());
        resultat(2);
        resultat(2);
        assertEquals(List.of(), demandes());
        resultat("", 0);
        demandes();
        // downtime, acquittement, interrupteurs
        long id = suivi.planifierArret(service, horloge.get(), horloge.get() + 60, true, 0, "a", "b");
        minutes(0);
        resultat(2);
        assertEquals(List.of(), demandes());
        suivi.supprimerArret(id);
        suivi.acquitter(service, true, "a", "vu", false);
        resultat(2);
        assertEquals(List.of(), demandes());
        suivi.retirerAcquittement(service);
        service.ligne().maj(Map.of("notifications_enabled", 0));
        resultat(2);
        assertEquals(List.of(), demandes());
        service.ligne().maj(Map.of("notifications_enabled", 1));
        donnees.statut().maj(Map.of("enable_notifications", 0));
        resultat(2);
        assertEquals(List.of(), demandes());
        donnees.statut().maj(Map.of("enable_notifications", 1));
        resultat(2);
        assertEquals(List.of("alice PROBLEM 1 h;s CRITICAL"), demandes());
    }

    @Test
    void uneAvalancheEstEnvoyeeEnUnPassage() {
        resultat(2);
        resultat(2);
        for (int i = 0; i < 120; i++) {
            base.sql().sql("insert into notification (cree_le, hote, service, contact, commande, arguments, etat, resume,"
                    + " sortie, statut, essais, prochain_le) select cree_le, hote, service, contact, commande, arguments,"
                    + " etat, resume, sortie, statut, essais, prochain_le from notification where id = 1").update();
        }
        notificateur.envoyer();
        assertEquals(0, base.sql().sql("select count(*) from notification where statut = 'ATTENTE'")
                .query(Integer.class).single());
    }

    @Test
    void annoncesManuelles() {
        resultat(2);
        resultat(2);
        demandes();
        notificateur.annoncer(donnees.trouver("h", "s").orElseThrow(), "ACKNOWLEDGEMENT", "bob", "je m'en occupe");
        assertEquals(List.of("alice ACKNOWLEDGEMENT 1 h;s CRITICAL"), demandes());
    }

    @Test
    void envoiPuisJournalEtNouvelEssaiApresEchec() throws IOException {
        resultat(2);
        resultat(2);
        notificateur.envoyer();
        assertEquals("PROBLEM alice CRITICAL sortie 2\n", Files.readString(racine.resolve("envois")));
        assertEquals("ENVOYEE", base.sql().sql("select statut from notification").query(String.class).single());
        assertEquals(1, base.sql().sql("select count(*) from evenement where type = 'SERVICE NOTIFICATION'")
                .query(Integer.class).single());
        // un script en échec est retenté, sans disparaître
        base.sql().sql("update notification set statut = 'ATTENTE', arguments = ?")
                .param("[\"" + racine + "/notifier\",\"casse\"]").update();
        for (int i = 0; i < 6; i++) {
            notificateur.envoyer();
            minutes(10);
        }
        assertEquals("ATTENTE", base.sql().sql("select statut from notification").query(String.class).single());
        assertTrue(base.sql().sql("select essais from notification").query(Integer.class).single() >= 5);
    }
}
