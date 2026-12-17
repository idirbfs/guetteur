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
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Répartition dynamique : un hôte passe du réplica 0 au réplica 1. Son historique et ses notifications en attente, écrits
 * par le réplica 0, doivent suivre l'hôte.
 */
class HoteQuiChangeDeReplicaTest {

    private static final class Instance {
        final Base base;
        final Donnees donnees;
        final Journal journal;
        final Notificateur notificateur;
        final Traitement traitement;

        Instance(String nomBase, int indice, Set<String> hotes, com.homelab.guetteur.config.Configuration complete, Path racine,
                AtomicLong horloge) {
            base = Base.memoire(nomBase, indice, 4).limiterAuxHotes(hotes);
            donnees = new Donnees(Partage.restreindre(complete, hotes::contains));
            journal = new Journal(base, donnees, horloge::get);
            var suivi = new Suivi(base, donnees, horloge::get, journal);
            notificateur = new Notificateur(base, donnees, journal, new Executant(List.of(racine), Duration.ofSeconds(5)),
                    horloge::get, () -> LocalDateTime.parse("2026-12-08T10:00"));
            traitement = new Traitement(horloge::get, List.of(journal, suivi, notificateur));
        }

        List<List<Object>> interroger(String... lignes) {
            var requete = (Requete) Analyseur.analyser(List.of(lignes));
            return Executeur.executer(requete, donnees.table(requete.table(), requete.periode()).orElseThrow()).lignes();
        }
    }

    @TempDir
    Path racine;

    private final AtomicLong horloge = new AtomicLong(1_000);
    private com.homelab.guetteur.config.Configuration complete;
    private final String nomBase = "dynamique-" + UUID.randomUUID();

    @BeforeEach
    void preparer() throws IOException {
        Path script = racine.resolve("notifier");
        Files.writeString(script, "#!/bin/sh\necho \"$@\" >> " + racine + "/envois\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        var texte = new StringBuilder("""
                define command {
                    command_name c
                    command_line /p/c
                }
                define command {
                    command_name n
                    command_line %s/notifier $CONTACTNAME$ $HOSTNAME$ $SERVICESTATE$
                }
                define contact {
                    contact_name                  alice
                    service_notification_commands n
                    host_notification_commands    n
                }
                """.formatted(racine));
        for (String h : new String[] {"h0", "h1"}) {
            texte.append("define host {\n host_name %s\n check_command c\n contacts alice\n max_check_attempts 1\n}\n".formatted(h));
            texte.append("define service {\n host_name %s\n service_description s\n check_command c\n contacts alice\n"
                    .formatted(h)).append(" max_check_attempts 1\n notification_interval 10\n}\n");
        }
        Files.writeString(racine.resolve("a.cfg"), texte);
        complete = ChargeurConfiguration.charger(racine);
    }

    @Test
    void lHistoriqueEtLesNotificationsEnAttenteSuiventLHote() throws IOException {
        // avant : le réplica 0 supervise h0 et h1
        var avant = new Instance(nomBase, 0, Set.of("h0", "h1"), complete, racine, horloge);
        horloge.addAndGet(10);
        avant.traitement.appliquer(avant.donnees.trouver("h1", "s").orElseThrow(), new ResultatControle(2, "casse", "", "", 1));
        assertEquals(1, avant.base.sql().sql("select count(*) from notification where hote = 'h1'").query(Integer.class)
                .single());

        // après : h1 est passé au réplica 1, h0 reste au réplica 0
        var zero = new Instance(nomBase, 0, Set.of("h0"), complete, racine, horloge);
        var un = new Instance(nomBase, 1, Set.of("h1"), complete, racine, horloge);
        assertEquals(List.of(List.of("h1")), un.interroger("GET log", "Columns: host_name", "Filter: type = SERVICE ALERT"));
        assertEquals(List.of(), zero.interroger("GET log", "Columns: host_name", "Filter: type = SERVICE ALERT"));

        zero.notificateur.envoyer();
        assertTrue(Files.notExists(racine.resolve("envois")), "l'ancien réplica ne notifie plus pour h1");
        un.notificateur.envoyer();
        assertTrue(Files.readString(racine.resolve("envois")).contains("h1"), "le nouveau réplica reprend la notification");
    }

    @Test
    void lesEvenementsSansHoteResterAuReplicaQuiLesAEcrits() {
        var zero = new Instance(nomBase, 0, Set.of("h0"), complete, racine, horloge);
        var un = new Instance(nomBase, 1, Set.of("h1"), complete, racine, horloge);
        zero.journal.commande("[1] DISABLE_NOTIFICATIONS");
        assertEquals(1, zero.interroger("GET log", "Columns: type", "Filter: type = EXTERNAL COMMAND").size());
        assertEquals(0, un.interroger("GET log", "Columns: type", "Filter: type = EXTERNAL COMMAND").size());
    }
}
