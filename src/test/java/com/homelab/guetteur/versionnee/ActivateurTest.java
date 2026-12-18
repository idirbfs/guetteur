package com.homelab.guetteur.versionnee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.suivi.Base;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class ActivateurTest {

    private Base base;
    private DepotVersions depot;
    private final AtomicLong horloge = new AtomicLong(1000);
    private final AtomicBoolean chef = new AtomicBoolean(true);
    private ValidationEnsemble validation = ensemble -> Optional.empty();
    private Activateur activateur;

    @BeforeEach
    void ouvrir() {
        base = Base.memoire();
        depot = new DepotVersions(base);
        activateur = new Activateur(depot, ensemble -> validation.refus(ensemble), chef::get, horloge::get);
    }

    @AfterEach
    void fermer() {
        base.close();
    }

    private long lot(String application, long activation, Statut statut) {
        long v = depot.version(application, "h.cfg", "e" + activation + statut, FichierDecoupe.decouper(
                "define host {\n    host_name " + application + activation + "\n}\n"), 1);
        var fichiers = new LinkedHashMap<String, Long>();
        fichiers.put("h.cfg", v);
        return depot.creerLot(application, Origine.SCRUTATION, activation, statut, fichiers, "", 1);
    }

    private Statut statut(long lot) {
        return depot.lot(lot).orElseThrow().statut();
    }

    @Test
    void unLotEchuDevientActifEtEcritLEnsemble1() {
        long web = lot("web", 900, Statut.PROGRAMME);
        activateur.activer();
        assertEquals(Statut.ACTIF, statut(web));
        var ensemble = depot.ensembleActif().orElseThrow();
        assertEquals(1, ensemble.numero());
        assertEquals(java.util.List.of(web), ensemble.lots());
        assertEquals(1000, ensemble.instant());
    }

    @Test
    void unLotFuturNEstPasActive() {
        long web = lot("web", 2000, Statut.PROGRAMME);
        activateur.activer();
        assertEquals(Statut.PROGRAMME, statut(web));
        assertTrue(depot.ensembleActif().isEmpty());
        horloge.set(2000);
        activateur.activer();
        assertEquals(Statut.ACTIF, statut(web));
    }

    @Test
    void deuxApplicationsAvecDeuxDatesSActiventChacuneALaSienne() {
        long web = lot("web", 900, Statut.PROGRAMME);
        long bdd = lot("bdd", 1500, Statut.PROGRAMME);
        activateur.activer();
        assertEquals(Statut.ACTIF, statut(web));
        assertEquals(Statut.PROGRAMME, statut(bdd));
        horloge.set(1500);
        activateur.activer();
        assertEquals(Statut.ACTIF, statut(bdd));
        var courant = depot.ensembleCourant();
        assertEquals(web, courant.get("web").id());
        assertEquals(bdd, courant.get("bdd").id());
        assertEquals(2, depot.ensembleActif().orElseThrow().numero());
    }

    @Test
    void unLotQuiEchoueAvecLEtatDesAutresPasseEchecEtLAncienResteActif() {
        long ancien = lot("web", 100, Statut.PROGRAMME);
        long bdd = lot("bdd", 100, Statut.PROGRAMME);
        activateur.activer();
        long nouveau = lot("web", 900, Statut.PROGRAMME);
        validation = ensemble -> ensemble.values().stream().anyMatch(l -> l.id() == nouveau)
                ? Optional.of("conflit avec bdd") : Optional.empty();
        activateur.activer();
        assertEquals(Statut.ECHEC, statut(nouveau));
        assertTrue(depot.lot(nouveau).orElseThrow().raison().contains("conflit avec bdd"));
        assertEquals(Statut.ACTIF, statut(ancien));
        assertEquals(Statut.ACTIF, statut(bdd));
        assertEquals(ancien, depot.ensembleCourant().get("web").id());
        assertEquals(1, depot.ensembleActif().orElseThrow().numero());
    }

    @Test
    void lesLotsValidesEchusSActiventMemeSiUnAutreEchoue() {
        long mauvais = lot("bdd", 900, Statut.PROGRAMME);
        long bon = lot("web", 900, Statut.PROGRAMME);
        validation = ensemble -> ensemble.values().stream().anyMatch(l -> l.id() == mauvais)
                ? Optional.of("non") : Optional.empty();
        activateur.activer();
        assertEquals(Statut.ECHEC, statut(mauvais));
        assertEquals(Statut.ACTIF, statut(bon));
        assertEquals(Map.of("web", bon), Map.of("web", depot.ensembleCourant().get("web").id()));
        assertEquals(1, depot.ensembleCourant().size());
    }

    @Test
    void uneApplicationQuiDependDUneAutreSActiveQuelQueSoitL_ordre() {
        long a = lot("a", 900, Statut.PROGRAMME);
        long b = lot("b", 900, Statut.PROGRAMME);
        validation = ensemble -> ensemble.containsKey("b") ? Optional.empty() : Optional.of("manque b");
        activateur.activer();
        assertEquals(Statut.ACTIF, statut(a));
        assertEquals(Statut.ACTIF, statut(b));
    }

    @Test
    void lAncienLotActifDevientRemplace() {
        long premier = lot("web", 100, Statut.PROGRAMME);
        activateur.activer();
        long second = lot("web", 900, Statut.PROGRAMME);
        activateur.activer();
        assertEquals(Statut.REMPLACE, statut(premier));
        assertEquals(Statut.ACTIF, statut(second));
        assertEquals(2, depot.ensembleActif().orElseThrow().numero());
    }

    @Test
    void unLotProgrammeEchuMaisDepasseParUnPlusRecentEstRemplace() {
        long vieux = lot("web", 100, Statut.PROGRAMME);
        long recent = lot("web", 500, Statut.PROGRAMME);
        activateur.activer();
        assertEquals(Statut.REMPLACE, statut(vieux));
        assertEquals(Statut.ACTIF, statut(recent));
    }

    @Test
    void sansChangementAucuneNouvelleLigne() {
        lot("web", 900, Statut.PROGRAMME);
        activateur.activer();
        activateur.activer();
        activateur.activer();
        assertEquals(1, depot.ensembleActif().orElseThrow().numero());
    }

    @Test
    void sansChefRienNeChange() {
        long web = lot("web", 900, Statut.PROGRAMME);
        chef.set(false);
        activateur.activer();
        assertEquals(Statut.PROGRAMME, statut(web));
        assertTrue(depot.ensembleActif().isEmpty());
    }

    @Test
    void unRetourEnArriereReactiveL_ancienContenu() {
        long a = lot("web", 100, Statut.PROGRAMME);
        activateur.activer();
        long b = lot("web", 500, Statut.PROGRAMME);
        activateur.activer();
        long retour = depot.copierLot(a, 1000, 1000);
        activateur.activer();
        assertEquals(Statut.ACTIF, statut(retour));
        assertEquals(Statut.REMPLACE, statut(b));
        assertEquals(retour, depot.ensembleCourant().get("web").id());
        assertEquals(3, depot.ensembleActif().orElseThrow().numero());
    }
}
