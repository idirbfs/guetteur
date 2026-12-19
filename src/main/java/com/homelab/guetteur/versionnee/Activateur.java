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

    /** Les lots échus : le plus récent de chaque application (éligibles), dont ceux qui ne sont pas encore en place. */
    private record Echus(List<Lot> eligibles, List<Lot> aTraiter) {
    }

    public synchronized void activer() {
        if (!estChef()) {
            return;
        }
        long maintenant = horloge.getAsLong();
        var courant = depot.ensembleCourant();
        var echus = echus(courant, maintenant);
        var retenu = new LinkedHashMap<>(courant);
        var acceptes = new ArrayList<Lot>();
        var raisons = new HashMap<Long, String>();
        var refuses = valider(echus.aTraiter(), retenu, acceptes, raisons);
        for (Lot echec : refuses) {
            depot.statut(echec.id(), Statut.ECHEC, raisons.get(echec.id()));
            LOG.error("Configuration {} : lot {} non activé, l'ancien reste en place : {}", echec.application(),
                    echec.id(), raisons.get(echec.id()));
        }
        if (!acceptes.isEmpty()) {
            publier(retenu, acceptes, courant, maintenant);
        }
        ecarterDepasses(echus.eligibles(), maintenant);
    }

    private boolean estChef() {
        try {
            return chef.getAsBoolean();
        } catch (RuntimeException e) {
            LOG.warn("Activation ignorée : cheffe indéterminée ({})", e.toString());
            return false;
        }
    }

    private Echus echus(Map<String, Lot> courant, long maintenant) {
        var aTraiter = new ArrayList<Lot>();
        var eligibles = new ArrayList<Lot>();
        for (String application : depot.applications()) {
            var echus = depot.lotsEchus(application, maintenant);
            if (echus.isEmpty()) {
                continue;
            }
            Lot eligible = echus.get(0);
            eligibles.add(eligible);
            Lot enPlace = courant.get(application);
            if (enPlace == null || enPlace.id() != eligible.id()) {
                aTraiter.add(eligible);
            }
        }
        aTraiter.sort(Comparator.comparingLong(Lot::activation).thenComparingLong(Lot::id));
        return new Echus(eligibles, aTraiter);
    }

    /**
     * Plusieurs tours : un lot qui s'appuie sur un autre échu en même temps passe au tour suivant. Rend les lots refusés ;
     * {@code retenu} et {@code acceptes} reçoivent les lots acceptés, {@code raisons} le motif de chaque refus.
     */
    private List<Lot> valider(List<Lot> aTraiter, Map<String, Lot> retenu, List<Lot> acceptes,
            Map<Long, String> raisons) {
        var restants = new ArrayList<>(aTraiter);
        boolean progres = true;
        while (progres && !restants.isEmpty()) {
            progres = false;
            for (var it = restants.iterator(); it.hasNext();) {
                Lot lot = it.next();
                var ensemble = new LinkedHashMap<>(retenu);
                ensemble.put(lot.application(), lot);
                String refus = refuser(ensemble);
                if (refus != null) {
                    raisons.put(lot.id(), refus);
                    continue;
                }
                retenu.put(lot.application(), lot);
                acceptes.add(lot);
                it.remove();
                progres = true;
            }
        }
        return restants;
    }

    private void publier(Map<String, Lot> retenu, List<Lot> acceptes, Map<String, Lot> courant, long maintenant) {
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

    /** Un lot programmé déjà échu que dépasse un plus récent ne sera jamais activé. */
    private void ecarterDepasses(List<Lot> eligibles, long maintenant) {
        for (Lot eligible : eligibles) {
            for (Lot l : depot.lotsEchus(eligible.application(), maintenant)) {
                if (l.statut() == Statut.PROGRAMME && l.id() != eligible.id()) {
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
