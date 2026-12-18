package com.homelab.guetteur.versionnee;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.homelab.guetteur.suivi.Base;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

class ValidateurEnsembleTest {

    @Test
    void laFonctionVoitLesFichiersPuisLeRepertoireTemporaireDisparait() throws Exception {
        try (Base base = Base.memoire()) {
            var depot = new DepotVersions(base);
            long v = depot.version("web", "h.cfg", "e", FichierDecoupe.decouper("define host {\n    host_name a\n}\n"), 1);
            long id = depot.creerLot("web", Origine.SCRUTATION, 1, Statut.PROGRAMME, Map.of("h.cfg", v), "", 1);
            var vu = new AtomicReference<Path>();
            var existait = new AtomicReference<Boolean>();
            var validateur = new ValidateurEnsemble(new Materialiseur(depot), dossier -> {
                vu.set(dossier);
                existait.set(Files.exists(dossier.resolve("web/h.cfg")));
                return Optional.of("refusé pour l'exemple");
            });
            assertEquals(Optional.of("refusé pour l'exemple"), validateur.refus(Map.of("web", depot.lot(id).orElseThrow())));
            assertTrue(existait.get());
            assertFalse(Files.exists(vu.get()));
        }
    }
}
