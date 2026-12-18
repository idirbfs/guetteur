package com.homelab.guetteur.versionnee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.suivi.Base;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

class DepotVersionsTest {

    private Base base;
    private DepotVersions depot;

    @BeforeEach
    void ouvrir() {
        base = Base.memoire();
        depot = new DepotVersions(base);
    }

    @AfterEach
    void fermer() {
        base.close();
    }

    private static FichierDecoupe hote(String nom) {
        return FichierDecoupe.decouper("define host {\n    host_name " + nom + "\n}\n$USER1$=/usr/lib\n");
    }

    private long version(String application, String chemin, String nom) {
        return depot.version(application, chemin, Texte.empreinte(nom), hote(nom), 100);
    }

    private long lot(String application, long activation, Statut statut, long... versions) {
        var fichiers = new java.util.LinkedHashMap<String, Long>();
        for (int i = 0; i < versions.length; i++) {
            fichiers.put("f" + i + ".cfg", versions[i]);
        }
        return depot.creerLot(application, Origine.SCRUTATION, activation, statut, fichiers, "", 100);
    }

    @Test
    void uneVersionIdentiqueRendLeMemeIdentifiant() {
        long a = version("web", "h.cfg", "x");
        assertEquals(a, version("web", "h.cfg", "x"));
        assertNotEquals(a, version("web", "h.cfg", "y"));
        assertNotEquals(a, version("bdd", "h.cfg", "x"));
    }

    @Test
    void leContenuSeRelitTelQuEnregistre() {
        long v = version("web", "h.cfg", "x");
        assertEquals(hote("x"), depot.contenu(v));
    }

    @Test
    void creerLotEtRelire() {
        long v1 = version("web", "a.cfg", "x");
        long v2 = version("web", "b.cfg", "y");
        long id = depot.creerLot("web", Origine.ANNONCE, 5000, Statut.PROGRAMME, Map.of("a.cfg", v1, "b.cfg", v2), "", 1234);
        Lot l = depot.lot(id).orElseThrow();
        assertEquals("web", l.application());
        assertEquals(Origine.ANNONCE, l.origine());
        assertEquals(5000, l.activation());
        assertEquals(Statut.PROGRAMME, l.statut());
        assertEquals(1234, l.creeLe());
        assertEquals(Map.of("a.cfg", v1, "b.cfg", v2), l.fichiers());
        assertEquals(Optional.empty(), depot.lot(id + 99));
    }

    @Test
    void lesLotsSontListesDuPlusRecentAuPlusAncien() {
        long a = lot("web", 1, Statut.ACTIF);
        long b = lot("web", 2, Statut.PROGRAMME);
        lot("bdd", 3, Statut.PROGRAMME);
        assertEquals(List.of(b, a), depot.lots("web").stream().map(Lot::id).toList());
    }

    @Test
    void statutEnregistreLaRaison() {
        long id = lot("web", 1, Statut.PROGRAMME);
        depot.statut(id, Statut.ECHEC, "boum");
        assertEquals(Statut.ECHEC, depot.lot(id).orElseThrow().statut());
        assertEquals("boum", depot.lot(id).orElseThrow().raison());
    }

    @Test
    void remplacerProgrammesNeToucheQueLesPosterieursOuEgauxDeLaMemeApplication() {
        long avant = lot("web", 99, Statut.PROGRAMME);
        long egal = lot("web", 100, Statut.PROGRAMME);
        long apres = lot("web", 101, Statut.PROGRAMME);
        long sauf = lot("web", 100, Statut.PROGRAMME);
        long autre = lot("bdd", 100, Statut.PROGRAMME);
        long actif = lot("web", 100, Statut.ACTIF);
        assertEquals(2, depot.remplacerProgrammes("web", 100, sauf));
        assertEquals(Statut.PROGRAMME, depot.lot(avant).orElseThrow().statut());
        assertEquals(Statut.REMPLACE, depot.lot(egal).orElseThrow().statut());
        assertEquals(Statut.REMPLACE, depot.lot(apres).orElseThrow().statut());
        assertEquals(Statut.PROGRAMME, depot.lot(sauf).orElseThrow().statut());
        assertEquals(Statut.PROGRAMME, depot.lot(autre).orElseThrow().statut());
        assertEquals(Statut.ACTIF, depot.lot(actif).orElseThrow().statut());
    }

    @Test
    void copierLotReprendLesFichiersEtPasseEnRetour() {
        long v = version("web", "a.cfg", "x");
        long source = depot.creerLot("web", Origine.SCRUTATION, 1, Statut.REMPLACE, Map.of("a.cfg", v), "", 10);
        long copie = depot.copierLot(source, 777, 20);
        Lot l = depot.lot(copie).orElseThrow();
        assertEquals(Origine.RETOUR, l.origine());
        assertEquals(Statut.PROGRAMME, l.statut());
        assertEquals(777, l.activation());
        assertEquals(20, l.creeLe());
        assertEquals("web", l.application());
        assertEquals(Map.of("a.cfg", v), l.fichiers());
    }

    @Test
    void uneNouvelleAnnonceExpireLAncienne() {
        long a = depot.annoncer("web", 5000, 100, 3700);
        long b = depot.annoncer("web", 6000, 200, 3800);
        assertEquals(b, depot.annonceOuverte("web", 300).orElseThrow().id());
        assertEquals(StatutAnnonce.EXPIREE, annonce(a));
    }

    private StatutAnnonce annonce(long id) {
        return base.sql().sql("select statut from config_annonce where id = ?").param(id).query(String.class)
                .optional().map(StatutAnnonce::valueOf).orElseThrow();
    }

    @Test
    void annonceOuverteIgnoreLesExpireesEtLesRattachees() {
        long a = depot.annoncer("web", 5000, 100, 3700);
        assertTrue(depot.annonceOuverte("web", 3700).isEmpty(), "expirée à l'instant d'expiration");
        assertEquals(5000, depot.annonceOuverte("web", 3699).orElseThrow().activation());
        depot.rattacher(a, lot("web", 5000, Statut.PROGRAMME));
        assertTrue(depot.annonceOuverte("web", 200).isEmpty());
        assertEquals(StatutAnnonce.RATTACHEE, annonce(a));
        assertTrue(depot.annonceOuverte("bdd", 200).isEmpty());
    }

    @Test
    void expirerMarqueLesAnnoncesDepassees() {
        long a = depot.annoncer("web", 5000, 100, 3700);
        long b = depot.annoncer("bdd", 5000, 100, 9000);
        assertEquals(1, depot.expirer(4000));
        assertEquals(StatutAnnonce.EXPIREE, annonce(a));
        assertEquals(StatutAnnonce.OUVERTE, annonce(b));
    }

    @Test
    void observationSeLitEtSeMetAJour() {
        assertEquals(Optional.empty(), depot.observation("web"));
        depot.observer("web", "aaa", 1);
        depot.observer("web", "bbb", 2);
        assertEquals(Optional.of("bbb"), depot.observation("web"));
        assertEquals(Optional.empty(), depot.observation("bdd"));
    }

    @Test
    void lesNumerosDEnsembleCroissentEtEnsembleCourantRendUnLotParApplication() {
        assertEquals(Optional.empty(), depot.ensembleActif());
        assertTrue(depot.ensembleCourant().isEmpty());
        long web = lot("web", 1, Statut.ACTIF);
        long bdd = lot("bdd", 1, Statut.ACTIF);
        assertEquals(1, depot.nouvelEnsemble(List.of(web, bdd), 50));
        long web2 = lot("web", 2, Statut.ACTIF);
        assertEquals(2, depot.nouvelEnsemble(List.of(web2, bdd), 60));
        var ensemble = depot.ensembleActif().orElseThrow();
        assertEquals(2, ensemble.numero());
        assertEquals(60, ensemble.instant());
        assertEquals(List.of(web2, bdd), ensemble.lots());
        var courant = depot.ensembleCourant();
        assertEquals(web2, courant.get("web").id());
        assertEquals(bdd, courant.get("bdd").id());
        assertEquals(2, courant.size());
    }

    @Test
    void lesApplicationsConnuesSontListeesUneFoisChacune() {
        lot("web", 1, Statut.ACTIF);
        lot("web", 2, Statut.PROGRAMME);
        lot("bdd", 1, Statut.PROGRAMME);
        assertEquals(List.of("bdd", "web"), depot.applications());
    }

    @Test
    void lotsEchusNeRendQueLesProgrammesEtActifsDejaEchus() {
        long actif = lot("web", 10, Statut.ACTIF);
        long programme = lot("web", 20, Statut.PROGRAMME);
        lot("web", 30, Statut.PROGRAMME);
        lot("web", 5, Statut.REMPLACE);
        lot("web", 6, Statut.ECHEC);
        lot("bdd", 7, Statut.PROGRAMME);
        assertEquals(List.of(programme, actif), depot.lotsEchus("web", 25).stream().map(Lot::id).toList());
    }
}
