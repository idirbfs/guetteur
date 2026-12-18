package com.homelab.guetteur.versionnee;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Fait passer les lots échus à l'état actif : valide l'ensemble avec chacun, puis écrit une ligne « ensemble actif » que
 * toutes les instances suivent. Un lot qui échoue reste en {@code ECHEC} et l'ancien lot de son application reste actif.
 */
public class Activateur {

    private static final Logger LOG = LoggerFactory.getLogger(Activateur.class);

    private final DepotVersions depot;
    private final ValidationEnsemble validation;
    private final BooleanSupplier chef;
    private final LongSupplier horloge;

    public Activateur(DepotVersions depot, ValidationEnsemble validation, BooleanSupplier chef, LongSupplier horloge) {
        this.depot = depot;
        this.validation = validation;
        this.chef = chef;
        this.horloge = horloge;
    }

    public synchronized void activer() {
        try {
            if (!chef.getAsBoolean()) {
                return;
            }
        } catch (RuntimeException e) {
            LOG.warn("Activation ignorée : cheffe indéterminée ({})", e.toString());
            return;
        }
        long maintenant = horloge.getAsLong();
        var courant = depot.ensembleCourant();
        var retenu = new LinkedHashMap<>(courant);
        var aTraiter = new ArrayList<Lot>();
        var eligibles = new ArrayList<Lot>();
        for (String application : depot.applications()) {
            var echus = depot.lots(application).stream()
                    .filter(l -> l.statut() == Statut.PROGRAMME || l.statut() == Statut.ACTIF)
                    .filter(l -> l.activation() <= maintenant)
                    .max(Comparator.comparingLong(Lot::activation).thenComparingLong(Lot::id));
            if (echus.isEmpty()) {
                continue;
            }
            eligibles.add(echus.get());
            Lot enPlace = courant.get(application);
            if (enPlace == null || enPlace.id() != echus.get().id()) {
                aTraiter.add(echus.get());
            }
        }
        aTraiter.sort(Comparator.comparingLong(Lot::activation).thenComparingLong(Lot::id));

        // plusieurs tours : un lot qui s'appuie sur un autre échu en même temps passe au tour suivant
        var acceptes = new ArrayList<Lot>();
        var raisons = new HashMap<Long, String>();
        boolean progres = true;
        while (progres && !aTraiter.isEmpty()) {
            progres = false;
            for (var it = aTraiter.iterator(); it.hasNext();) {
                Lot lot = it.next();
                var ensemble = new LinkedHashMap<>(retenu);
                ensemble.put(lot.application(), lot);
                String refus = refuser(ensemble);
                if (refus == null) {
                    retenu.put(lot.application(), lot);
                    acceptes.add(lot);
                    it.remove();
                    progres = true;
                } else {
                    raisons.put(lot.id(), refus);
                }
            }
        }
        for (Lot echec : aTraiter) {
            depot.statut(echec.id(), Statut.ECHEC, raisons.get(echec.id()));
            LOG.error("Configuration {} : lot {} non activé, l'ancien reste en place : {}", echec.application(),
                    echec.id(), raisons.get(echec.id()));
        }
        if (!acceptes.isEmpty()) {
            depot.nouvelEnsemble(retenu.values().stream().map(Lot::id).toList(), maintenant);
            for (Lot lot : acceptes) {
                Lot ancien = courant.get(lot.application());
                depot.statut(lot.id(), Statut.ACTIF, "");
                if (ancien != null && ancien.id() != lot.id()) {
                    depot.statut(ancien.id(), Statut.REMPLACE, "");
                }
                LOG.info("Configuration {} : lot {} actif", lot.application(), lot.id());
            }
        }
        // un lot programmé déjà échu que dépasse un plus récent ne sera jamais activé
        for (Lot eligible : eligibles) {
            for (Lot l : depot.lots(eligible.application())) {
                if (l.statut() == Statut.PROGRAMME && l.activation() <= maintenant && l.id() != eligible.id()) {
                    depot.statut(l.id(), Statut.REMPLACE, "");
                }
            }
        }
    }

    private String refuser(Map<String, Lot> ensemble) {
        try {
            return validation.refus(ensemble).orElse(null);
        } catch (RuntimeException e) {
            return "validation impossible : " + e;
        }
    }
}
