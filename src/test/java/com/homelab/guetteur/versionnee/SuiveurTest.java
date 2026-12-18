package com.homelab.guetteur.versionnee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.suivi.Base;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class SuiveurTest {

    @TempDir
    Path locale;

    private Base base;
    private DepotVersions depot;
    private final List<Long> pauses = new ArrayList<>();
    private Suiveur suiveur;

    @BeforeEach
    void ouvrir() {
        base = Base.memoire();
        depot = new DepotVersions(base);
        suiveur = new Suiveur(depot, new Materialiseur(depot), locale, pauses::add);
    }

    @AfterEach
    void fermer() {
        base.close();
    }

    private long ensemble(String nomHote) {
        long v = depot.version("web", "h.cfg", Texte.empreinte(nomHote),
                FichierDecoupe.decouper("define host {\n    host_name " + nomHote + "\n}\n"), 1);
        long lot = depot.creerLot("web", Origine.SCRUTATION, 1, Statut.ACTIF, Map.of("h.cfg", v), "", 1);
        return depot.nouvelEnsemble(List.of(lot), 1);
    }

    @Test
    void sansEnsembleActifRienNeSePasse() {
        var appels = new ArrayList<Path>();
        suiveur.surChangement(appels::add);
        suiveur.verifier();
        assertTrue(appels.isEmpty());
        assertThrows(IllegalStateException.class, suiveur::courant);
    }

    @Test
    void unEnsembleNouveauEstMaterialiseEtApplique() throws IOException {
        long numero = ensemble("a");
        var appels = new ArrayList<Path>();
        suiveur.surChangement(appels::add);
        suiveur.verifier();
        assertEquals(1, appels.size());
        assertEquals(locale.resolve(String.valueOf(numero)), appels.get(0));
        assertEquals(appels.get(0), suiveur.courant());
        assertTrue(Files.readString(appels.get(0).resolve("web/h.cfg")).contains("host_name a"));
    }

    @Test
    void leMemeNumeroNeRappellePas() {
        ensemble("a");
        var appels = new AtomicInteger();
        suiveur.surChangement(chemin -> appels.incrementAndGet());
        suiveur.verifier();
        suiveur.verifier();
        suiveur.verifier();
        assertEquals(1, appels.get());
    }

    @Test
    void unNumeroSuivantRappelleEtSupprimeLesPlusAnciens() {
        long un = ensemble("a");
        var appels = new ArrayList<Path>();
        suiveur.surChangement(appels::add);
        suiveur.verifier();
        long deux = ensemble("b");
        suiveur.verifier();
        long trois = ensemble("c");
        suiveur.verifier();
        assertEquals(3, appels.size());
        assertEquals(locale.resolve(String.valueOf(trois)), suiveur.courant());
        assertFalse(Files.exists(locale.resolve(String.valueOf(un))), "plus ancien que le précédent");
        assertTrue(Files.exists(locale.resolve(String.valueOf(deux))), "le précédent est gardé");
        assertTrue(Files.exists(locale.resolve(String.valueOf(trois))));
    }

    @Test
    void amorcerAppelleLAmorceQuandLaBaseEstVideEtRendLeRepertoire() throws IOException {
        var amorces = new AtomicInteger();
        Path dossier = suiveur.amorcer(Duration.ofSeconds(5), () -> {
            amorces.incrementAndGet();
            ensemble("a");
        });
        assertEquals(1, amorces.get());
        assertEquals(dossier, suiveur.courant());
        assertTrue(Files.readString(dossier.resolve("web/h.cfg")).contains("host_name a"));
    }

    @Test
    void amorcerNAppellePasLAmorceQuandUnEnsembleExisteDeja() {
        ensemble("a");
        var amorces = new AtomicInteger();
        suiveur.amorcer(Duration.ofSeconds(5), amorces::incrementAndGet);
        assertEquals(0, amorces.get());
    }

    @Test
    void amorcerAttendUnEnsembleCreeParUneAutreInstance() {
        var pausesVues = new AtomicInteger();
        var autre = new Suiveur(depot, new Materialiseur(depot), locale, ms -> {
            if (pausesVues.incrementAndGet() == 3) {
                ensemble("a");
            }
        });
        Path dossier = autre.amorcer(Duration.ofSeconds(30), () -> {
        });
        assertEquals(dossier, autre.courant());
        assertEquals(3, pausesVues.get());
    }

    @Test
    void amorcerEchoueApresLAttenteSansEnsemble() {
        var e = assertThrows(IllegalStateException.class,
                () -> suiveur.amorcer(Duration.ofSeconds(3), () -> {
                }));
        assertTrue(e.getMessage().startsWith("aucune configuration active après"), e.getMessage());
        assertFalse(pauses.isEmpty());
    }
}
