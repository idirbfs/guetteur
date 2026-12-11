package com.homelab.guetteur.suivi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.alerte.Notificateur;
import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.config.Partage;
import com.homelab.guetteur.execution.Executant;
import com.homelab.guetteur.execution.ResultatControle;
import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.livestatus.Analyseur;
import com.homelab.guetteur.livestatus.Donnees;
import com.homelab.guetteur.livestatus.Executeur;
import com.homelab.guetteur.livestatus.Requete;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Deux instances (indices 0 et 1) sur une même base : chacune ne voit, ne traite et n'efface que ses hôtes. */
class PartageEtatsTest {

    private static final class Instance {
        final Base base;
        final Donnees donnees;
        final Journal journal;
        final Suivi suivi;
        final Notificateur notificateur;
        final Traitement traitement;

        Instance(String nomBase, int indice, com.homelab.guetteur.config.Configuration complete, Path racine,
                AtomicLong horloge) {
            base = Base.memoire(nomBase, indice, 2);
            donnees = new Donnees(Partage.restreindre(complete, indice, 2));
            journal = new Journal(base, donnees, horloge::get);
            suivi = new Suivi(base, donnees, horloge::get, journal);
            notificateur = new Notificateur(base, donnees, journal, new Executant(List.of(racine), Duration.ofSeconds(5)),
                    horloge::get, () -> LocalDateTime.parse("2026-12-08T10:00"));
            traitement = new Traitement(horloge::get, List.of(journal, suivi, notificateur));
        }

        Donnees.Surveille cible(String hote, String service) {
            return donnees.trouver(hote, service).orElseThrow();
        }

        List<List<Object>> interroger(String... lignes) {
            var requete = (Requete) Analyseur.analyser(List.of(lignes));
            return Executeur.executer(requete, donnees.table(requete.table(), requete.periode()).orElseThrow()).lignes();
        }
    }

    @TempDir
    Path racine;

    private final AtomicLong horloge = new AtomicLong(1_000);
    private Instance zero;
    private Instance un;

    @BeforeEach
    void preparer() throws IOException {
        Path script = racine.resolve("notifier");
        Files.writeString(script, "#!/bin/sh\necho \"$@\" >> " + racine + "/envois\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        Files.writeString(racine.resolve("a.cfg"), """
                define command {
                    command_name c
                    command_line /p/c
                }
                define command {
                    command_name n
                    command_line %s/notifier $CONTACTNAME$ $SERVICESTATE$
                }
                define contact {
                    contact_name                  alice
                    service_notification_commands n
                    host_notification_commands    n
                }
                define host {
                    host_name          h0
                    check_command      c
                    contacts           alice
                    max_check_attempts 1
                    _REPLICA           0
                }
                define host {
                    host_name          h1
                    check_command      c
                    contacts           alice
                    max_check_attempts 1
                    _REPLICA           1
                }
                define service {
                    host_name             h0
                    service_description   s
                    check_command         c
                    contacts              alice
                    max_check_attempts    1
                    notification_interval 10
                }
                define service {
                    host_name             h1
                    service_description   s
                    check_command         c
                    contacts              alice
                    max_check_attempts    1
                    notification_interval 10
                }
                """.formatted(racine));
        var complete = ChargeurConfiguration.charger(racine);
        String nomBase = "partage-" + UUID.randomUUID();
        zero = new Instance(nomBase, 0, complete, racine, horloge);
        un = new Instance(nomBase, 1, complete, racine, horloge);
    }

    @Test
    void lesIdentifiantsDesDeuxInstancesNeSeHeurtentPas() {
        var ids = new HashSet<Long>();
        for (int i = 0; i < 6; i++) {
            assertTrue(ids.add(zero.suivi.commenter(zero.cible("h0", ""), 1, "a", "t", false)), "id de l'instance 0");
            assertTrue(ids.add(un.suivi.commenter(un.cible("h1", ""), 1, "a", "t", false)), "id de l'instance 1");
        }
        assertEquals(12, ids.size());
        assertEquals(12, zero.base.sql().sql("select count(*) from commentaire").query(Integer.class).single());
    }

    @Test
    void lesCommentairesEtDowntimesDeLAutreInstanceSontIgnoresEtGardes() {
        zero.suivi.commenter(zero.cible("h0", ""), 1, "a", "pour h0", false);
        zero.suivi.planifierArret(zero.cible("h0", ""), 1000, 1500, true, 0, "a", "arrêt h0");
        // l'instance 1 recharge la base après les écritures de l'instance 0
        var rechargee = new Suivi(un.base, un.donnees, horloge::get, un.journal);
        assertEquals(0, un.interroger("GET comments", "Columns: id").size(), "aucun commentaire de h0 chez 1");
        assertEquals(0, un.interroger("GET downtimes", "Columns: id").size(), "aucun arrêt de h0 chez 1");
        horloge.set(2_000);
        rechargee.tic();
        assertEquals(1, zero.base.sql().sql("select count(*) from arret").query(Integer.class).single(),
                "l'arrêt de h0 n'est pas effacé par l'instance 1");
        assertEquals(1, zero.base.sql().sql("select count(*) from commentaire").query(Integer.class).single());
    }

    @Test
    void leJournalLogNeMontreQueLesEvenementsDeLInstance() {
        horloge.addAndGet(10);
        zero.traitement.appliquer(zero.cible("h0", "s"), new ResultatControle(2, "casse", "", "", 1));
        horloge.addAndGet(10);
        un.traitement.appliquer(un.cible("h1", "s"), new ResultatControle(2, "casse", "", "", 1));
        var chez0 = zero.interroger("GET log", "Columns: host_name", "Filter: type = SERVICE ALERT");
        var chez1 = un.interroger("GET log", "Columns: host_name", "Filter: type = SERVICE ALERT");
        assertEquals(List.of(List.of("h0")), chez0);
        assertEquals(List.of(List.of("h1")), chez1);
    }

    @Test
    void uneNotificationNEstEnvoyeeQueParSonInstance() throws IOException {
        horloge.addAndGet(10);
        zero.traitement.appliquer(zero.cible("h0", "s"), new ResultatControle(2, "casse", "", "", 1));
        assertEquals(1, zero.base.sql().sql("select count(*) from notification where replica = 0")
                .query(Integer.class).single());
        un.notificateur.envoyer();
        assertEquals("ATTENTE", zero.base.sql().sql("select statut from notification").query(String.class).single(),
                "l'instance 1 ne touche pas à la notification de h0");
        assertTrue(Files.notExists(racine.resolve("envois")));
        zero.notificateur.envoyer();
        assertEquals("ENVOYEE", zero.base.sql().sql("select statut from notification").query(String.class).single());
    }
}
