package com.homelab.guetteur.versionnee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.suivi.Base;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ScrutateurTest {

    @TempDir
    Path racine;

    private Base base;
    private DepotVersions depot;
    private final AtomicLong horloge = new AtomicLong(1_000_000);
    private final AtomicBoolean chef = new AtomicBoolean(true);
    private ValidationEnsemble validation = ensemble -> Optional.empty();
    private Scrutateur scrutateur;

    @BeforeEach
    void ouvrir() {
        base = Base.memoire();
        depot = new DepotVersions(base);
        scrutateur = new Scrutateur(racine, depot, ensemble -> validation.refus(ensemble), chef::get, horloge::get,
                Duration.ofHours(1));
    }

    @AfterEach
    void fermer() {
        base.close();
    }

    private void ecrire(String application, String chemin, String contenu) throws IOException {
        Path fichier = racine.resolve(application).resolve(chemin);
        Files.createDirectories(fichier.getParent());
        Files.writeString(fichier, contenu);
    }

    private static String hote(String nom) {
        return "define host {\n    host_name " + nom + "\n}\n";
    }

    @Test
    void lePremierPassageSansStabiliteImporteTout() throws IOException {
        ecrire("web", "h.cfg", hote("a"));
        ecrire("bdd", "h.cfg", hote("b"));
        scrutateur.scruter(false);
        for (String application : List.of("web", "bdd")) {
            var lots = depot.lots(application);
            assertEquals(1, lots.size());
            assertEquals(Statut.PROGRAMME, lots.get(0).statut());
            assertEquals(Origine.SCRUTATION, lots.get(0).origine());
            assertEquals(1_000_000, lots.get(0).activation());
            assertEquals(List.of("h.cfg"), List.copyOf(lots.get(0).fichiers().keySet()));
        }
    }

    @Test
    void avecStabiliteUnFichierNeEstRetenuQuAuDeuxiemePassage() throws IOException {
        ecrire("web", "h.cfg", hote("a"));
        scrutateur.scruter(true);
        assertTrue(depot.lots("web").isEmpty());
        scrutateur.scruter(true);
        assertEquals(1, depot.lots("web").size());
    }

    @Test
    void unFichierQuiChangeEntreDeuxPassagesNEstPasRetenu() throws IOException {
        ecrire("web", "h.cfg", hote("a"));
        scrutateur.scruter(true);
        ecrire("web", "h.cfg", hote("a") + hote("b"));
        scrutateur.scruter(true);
        assertTrue(depot.lots("web").isEmpty(), "le fichier a bougé entre les deux passages");
        scrutateur.scruter(true);
        assertEquals(1, depot.lots("web").size());
    }

    @Test
    void lEtatIdentiqueNeCreePasDeNouveauLotMaisLesBlancsNeComptentPas() throws IOException {
        ecrire("web", "h.cfg", hote("a"));
        scrutateur.scruter(false);
        scrutateur.scruter(false);
        ecrire("web", "h.cfg", hote("a").replace("\n", "  \r\n\r\n"));
        scrutateur.scruter(false);
        assertEquals(1, depot.lots("web").size());
    }

    @Test
    void uneModificationCreeUnNouveauLot() throws IOException {
        ecrire("web", "h.cfg", hote("a"));
        scrutateur.scruter(false);
        ecrire("web", "h.cfg", hote("a") + hote("b"));
        scrutateur.scruter(false);
        assertEquals(2, depot.lots("web").size());
    }

    @Test
    void uneRacineAbsenteOuUnDossierSansCfgNeCreeRienEtNeRetireRien() throws IOException {
        var absente = new Scrutateur(racine.resolve("nulle-part"), depot, e -> Optional.empty(), () -> true,
                horloge::get, Duration.ofHours(1));
        absente.scruter(false);
        assertTrue(depot.lots("web").isEmpty());

        ecrire("web", "h.cfg", hote("a"));
        scrutateur.scruter(false);
        Files.delete(racine.resolve("web/h.cfg"));
        scrutateur.scruter(true);
        scrutateur.scruter(true);
        assertEquals(1, depot.lots("web").size());
        assertEquals(Statut.PROGRAMME, depot.lots("web").get(0).statut());
    }

    @Test
    void uneAnnonceDonneLaDateEtEstRattachee() throws IOException {
        long annonce = depot.annoncer("web", 5_000_000, horloge.get(), horloge.get() + 3600);
        ecrire("web", "h.cfg", hote("a"));
        scrutateur.scruter(true);
        scrutateur.scruter(true);
        var lot = depot.lots("web").get(0);
        assertEquals(Origine.ANNONCE, lot.origine());
        assertEquals(5_000_000, lot.activation());
        assertTrue(depot.annonceOuverte("web", horloge.get()).isEmpty());
        assertEquals(StatutAnnonce.RATTACHEE, base.sql().sql("select statut from config_annonce where id = ?")
                .param(annonce).query(String.class).optional().map(StatutAnnonce::valueOf).orElseThrow());
    }

    @Test
    void uneAnnonceExpireeEstIgnoree() throws IOException {
        depot.annoncer("web", 5_000_000, horloge.get(), horloge.get() + 3600);
        horloge.addAndGet(7200);
        ecrire("web", "h.cfg", hote("a"));
        scrutateur.scruter(false);
        var lot = depot.lots("web").get(0);
        assertEquals(Origine.SCRUTATION, lot.origine());
        assertEquals(horloge.get(), lot.activation());
    }

    @Test
    void unLotPlusRecentRemplaceLesProgrammesPosterieurs() throws IOException {
        depot.annoncer("web", 9_000_000, horloge.get(), horloge.get() + 3600);
        ecrire("web", "h.cfg", hote("a"));
        scrutateur.scruter(false);
        long futur = depot.lots("web").get(0).id();
        ecrire("web", "h.cfg", hote("a") + hote("b"));
        scrutateur.scruter(false);
        assertEquals(Statut.REMPLACE, depot.lot(futur).orElseThrow().statut());
        assertEquals(Statut.PROGRAMME, depot.lots("web").get(0).statut());
    }

    @Test
    void unEnsembleRefuseEnregistreUnLotRefuseAvecLaRaison() throws IOException {
        validation = ensemble -> Optional.of("trop moche");
        ecrire("web", "h.cfg", hote("a"));
        scrutateur.scruter(false);
        var lot = depot.lots("web").get(0);
        assertEquals(Statut.REFUSE, lot.statut());
        assertTrue(lot.raison().contains("trop moche"));
        scrutateur.scruter(false);
        assertEquals(1, depot.lots("web").size(), "un état refusé n'est pas retenté tant qu'il ne change pas");
    }

    @Test
    void uneErreurDeDecoupageEnregistreUnLotRefuse() throws IOException {
        ecrire("web", "bon.cfg", hote("a"));
        ecrire("web", "mauvais.cfg", "define host {\n    host_name b\n");
        scrutateur.scruter(false);
        var lot = depot.lots("web").get(0);
        assertEquals(Statut.REFUSE, lot.statut());
        assertTrue(lot.raison().contains("mauvais.cfg"), lot.raison());
        assertEquals(List.of("bon.cfg"), List.copyOf(lot.fichiers().keySet()));
    }

    @Test
    void unRetourEnArriereNEstPasDefaitParLaScrutation() throws IOException {
        ecrire("web", "h.cfg", hote("a"));
        scrutateur.scruter(false);
        long a = depot.lots("web").get(0).id();
        ecrire("web", "h.cfg", hote("a") + hote("b"));
        scrutateur.scruter(false);
        depot.copierLot(a, horloge.get(), horloge.get());
        int avant = depot.lots("web").size();
        scrutateur.scruter(true);
        scrutateur.scruter(true);
        assertEquals(avant, depot.lots("web").size(), "le NAS contient encore B, le retour vers A doit rester");
    }

    @Test
    void sansChefOuAvecChefEnPanneNeScrutePas() throws IOException {
        ecrire("web", "h.cfg", hote("a"));
        chef.set(false);
        scrutateur.scruter(false);
        assertTrue(depot.lots("web").isEmpty());
        var enPanne = new Scrutateur(racine, depot, e -> Optional.empty(), () -> {
            throw new IllegalStateException("redis en panne");
        }, horloge::get, Duration.ofHours(1));
        enPanne.scruter(false);
        assertTrue(depot.lots("web").isEmpty());
    }

    @Test
    void laValidationVoitLeLotCandidatCommeLotDeSonApplication() throws IOException {
        var vus = new ArrayList<Map<String, Lot>>();
        validation = ensemble -> {
            vus.add(ensemble);
            return Optional.empty();
        };
        ecrire("web", "h.cfg", hote("a"));
        scrutateur.scruter(false);
        assertEquals(1, vus.size());
        assertEquals(List.of("h.cfg"), List.copyOf(vus.get(0).get("web").fichiers().keySet()));
    }

    @Test
    void uneApplicationQuiDependDUneAutreEstValideeApresElle() throws IOException {
        validation = ensemble -> ensemble.containsKey("b") ? Optional.empty() : Optional.of("manque b");
        ecrire("a", "h.cfg", hote("x"));
        ecrire("b", "h.cfg", hote("y"));
        scrutateur.scruter(false);
        assertEquals(Statut.PROGRAMME, depot.lots("a").get(0).statut());
        assertEquals(Statut.PROGRAMME, depot.lots("b").get(0).statut());
    }

    @Test
    void lesDossiersCachesSontIgnores() throws IOException {
        ecrire(".git", "h.cfg", hote("a"));
        scrutateur.scruter(false);
        assertFalse(Files.list(racine).findAny().isEmpty());
        assertTrue(depot.lots(".git").isEmpty());
    }
}
