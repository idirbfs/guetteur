package com.homelab.guetteur.versionnee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.config.ChargeurConfiguration;
import com.homelab.guetteur.config.ErreurConfiguration;
import com.homelab.guetteur.suivi.Base;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Deux instances, une seule cheffe, une base commune, un NAS : le déroulé d'une mise en production et d'un retour arrière. */
class BoutEnBoutTest {

    @TempDir
    Path nas;

    @TempDir
    Path localeUn;

    @TempDir
    Path localeDeux;

    private static final String COMMANDE = "define command {\n    command_name c\n    command_line /p/c\n}\n";

    private Base baseCheffe;
    private Base baseUn;
    private Base baseDeux;
    private DepotVersions depot;
    private Scrutateur scrutateur;
    private Activateur activateur;
    private Suiveur suiveurUn;
    private Suiveur suiveurDeux;
    private final List<Path> appelsUn = new ArrayList<>();
    private final List<Path> appelsDeux = new ArrayList<>();
    private final AtomicLong horloge = new AtomicLong(1_000_000);

    @BeforeEach
    void preparer() {
        String nom = "bout-en-bout-" + UUID.randomUUID();
        baseCheffe = Base.memoire(nom, 0, 1);
        baseUn = Base.memoire(nom, 0, 1);
        baseDeux = Base.memoire(nom, 0, 1);
        depot = new DepotVersions(baseCheffe);
        var materialiseur = new Materialiseur(depot);
        ValidationEnsemble validation = new ValidateurEnsemble(materialiseur, dossier -> {
            try {
                ChargeurConfiguration.charger(dossier);
                return Optional.empty();
            } catch (ErreurConfiguration | UncheckedIOException e) {
                return Optional.of(e.getMessage());
            }
        });
        scrutateur = new Scrutateur(nas, depot, validation, () -> true, horloge::get, Duration.ofHours(1));
        activateur = new Activateur(depot, validation, () -> true, horloge::get);
        var depotUn = new DepotVersions(baseUn);
        var depotDeux = new DepotVersions(baseDeux);
        suiveurUn = new Suiveur(depotUn, new Materialiseur(depotUn), localeUn);
        suiveurDeux = new Suiveur(depotDeux, new Materialiseur(depotDeux), localeDeux);
        suiveurUn.surChangement(appelsUn::add);
        suiveurDeux.surChangement(appelsDeux::add);
    }

    @AfterEach
    void fermer() {
        baseCheffe.close();
        baseUn.close();
        baseDeux.close();
    }

    private void deposer(String contenu) throws IOException {
        Files.createDirectories(nas.resolve("web"));
        Files.writeString(nas.resolve("web/h.cfg"), COMMANDE + contenu);
    }

    private static String hotes(String... noms) {
        var texte = new StringBuilder();
        for (String nom : noms) {
            texte.append("define host {\n    host_name ").append(nom).append("\n    check_command c\n}\n");
        }
        return texte.toString();
    }

    private void suivre() {
        suiveurUn.verifier();
        suiveurDeux.verifier();
    }

    private static String numero(Path dossier) {
        return dossier.getFileName().toString();
    }

    private String contenu(Path locale, Path appel) throws IOException {
        return Files.readString(appel.resolve("web/h.cfg"));
    }

    @Test
    void miseEnProductionProgrammeeEtRetourEnArriere() throws IOException {
        // import initial : la cheffe scrute sans attendre la stabilité et active
        deposer(hotes("alpha"));
        scrutateur.scruter(false);
        activateur.activer();
        suivre();
        assertEquals(List.of("1"), appelsUn.stream().map(BoutEnBoutTest::numero).toList());
        assertEquals(List.of("1"), appelsDeux.stream().map(BoutEnBoutTest::numero).toList());
        long premier = depot.lots("web").get(0).id();

        // annonce pour demain, dépôt d'une nouvelle version : programmée, rien ne change aujourd'hui
        long demain = horloge.get() + 86_400;
        depot.annoncer("web", demain, horloge.get(), horloge.get() + 3600);
        deposer(hotes("alpha", "bravo"));
        scrutateur.scruter(true);
        scrutateur.scruter(true);
        activateur.activer();
        suivre();
        var programme = depot.lots("web").get(0);
        assertEquals(Statut.PROGRAMME, programme.statut());
        assertEquals(demain, programme.activation());
        assertEquals(1, depot.ensembleActif().orElseThrow().numero());
        assertEquals(1, appelsUn.size());

        // demain : les deux instances chargent le même ensemble 2
        horloge.set(demain);
        activateur.activer();
        suivre();
        assertEquals(2, depot.ensembleActif().orElseThrow().numero());
        assertEquals("2", numero(appelsUn.get(1)));
        assertEquals("2", numero(appelsDeux.get(1)));
        assertTrue(contenu(localeUn, appelsUn.get(1)).contains("host_name bravo"));
        assertEquals(contenu(localeUn, appelsUn.get(1)), contenu(localeDeux, appelsDeux.get(1)));

        // retour arrière vers le premier lot : ensemble 3, l'ancien contenu
        long retour = depot.copierLot(premier, horloge.get(), horloge.get());
        depot.remplacerProgrammes("web", horloge.get(), retour);
        activateur.activer();
        suivre();
        assertEquals(3, depot.ensembleActif().orElseThrow().numero());
        assertFalse(contenu(localeUn, appelsUn.get(2)).contains("bravo"));
        assertTrue(contenu(localeDeux, appelsDeux.get(2)).contains("host_name alpha"));

        // le NAS contient toujours le contenu récent : la scrutation ne défait pas le retour
        int lots = depot.lots("web").size();
        scrutateur.scruter(true);
        scrutateur.scruter(true);
        activateur.activer();
        suivre();
        assertEquals(lots, depot.lots("web").size());
        assertEquals(3, depot.ensembleActif().orElseThrow().numero());
        assertEquals(3, appelsUn.size());

        // un lot que le chargeur refuse est enregistré REFUSE, l'ensemble ne bouge pas
        deposer("define host {\n    host_name charlie\n    use modele-inconnu\n}\n");
        scrutateur.scruter(true);
        scrutateur.scruter(true);
        activateur.activer();
        suivre();
        var refuse = depot.lots("web").get(0);
        assertEquals(Statut.REFUSE, refuse.statut());
        assertTrue(refuse.raison().contains("modele-inconnu"), refuse.raison());
        assertEquals(3, depot.ensembleActif().orElseThrow().numero());
        assertEquals(3, appelsUn.size());
    }
}
