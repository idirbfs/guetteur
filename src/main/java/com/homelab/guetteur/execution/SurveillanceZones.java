package com.homelab.guetteur.execution;

import com.homelab.guetteur.config.ErreurConfiguration;
import com.homelab.guetteur.livestatus.Donnees;
import java.util.Map;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Un objet de zone sans résultat récent ne doit pas rester affiché OK sans réserve, que sa zone n'ait plus de worker
 * ou que ses workers ne répondent plus : il est marqué périmé, et le service « zone &lt;nom&gt; » de l'hôte témoin
 * porte l'alerte.
 */
public class SurveillanceZones {
    private static final String ZONE = "zone ";


    private static final Logger LOG = LoggerFactory.getLogger(SurveillanceZones.class);
    private static final double PERIME = 10.0;

    private final Donnees donnees;
    private final ToIntFunction<String> workers;
    private final Traitement traitement;
    private final String temoin;
    private final java.util.function.LongSupplier horloge;
    private final long demarrage;

    public SurveillanceZones(Donnees donnees, ToIntFunction<String> workers, Traitement traitement, String temoin,
            java.util.function.LongSupplier horloge) {
        this.donnees = donnees;
        this.workers = workers;
        this.traitement = traitement;
        this.temoin = temoin;
        this.horloge = horloge;
        this.demarrage = horloge.getAsLong();
        zones().keySet().forEach(zone -> {
            var service = donnees.trouver(temoin, ZONE + zone);
            if (service.isEmpty() || service.get().definition().options().actifs()) {
                throw new ErreurConfiguration(ZONE + zone + " : déclarer sur l'hôte témoin « " + temoin
                        + " » (guetteur.workers.temoin) le service « zone " + zone + " » avec active_checks_enabled 0");
            }
        });
    }

    /** Les zones des objets du moment : des hôtes entrent et sortent avec la répartition dynamique. */
    private Map<String, java.util.List<Donnees.Surveille>> zones() {
        return donnees.surveilles().stream().filter(s -> !s.definition().options().zone().isEmpty())
                .collect(Collectors.groupingBy(s -> s.definition().options().zone()));
    }

    public void verifier() {
        zones().forEach((zone, objets) -> {
            int presents = workers.applyAsInt(zone);
            if (presents == 0) {
                LOG.error("Aucun worker pour la zone {} : {} contrôle(s) à l'arrêt", zone, objets.size());
                objets.forEach(s -> s.ligne().maj(Map.of("staleness", PERIME)));
            }
            long muets = presents == 0 ? 0 : objets.stream().filter(this::muet)
                    .peek(s -> s.ligne().maj(Map.of("staleness", PERIME))).count();
            var etat = presents == 0 ? new ResultatControle(2, "aucun worker pour la zone " + zone, "", "", 0)
                    : muets > 0 ? new ResultatControle(1, muets + " contrôle(s) sans résultat dans la zone " + zone,
                            "", "", 0)
                    : new ResultatControle(0, presents + " worker(s) pour la zone " + zone, "", "", 0);
            donnees.trouver(temoin, ZONE + zone).ifPresent(service -> traitement.appliquer(service, etat));
        });
    }

    /** Sans résultat depuis trois intervalles. */
    private boolean muet(Donnees.Surveille s) {
        if (!Integer.valueOf(1).equals(s.ligne().get("active_checks_enabled"))) {
            return false;
        }
        long dernier = Math.max(((Number) s.ligne().get("last_check")).longValue(), demarrage);
        return horloge.getAsLong() - dernier > 3 * s.definition().intervalle().toSeconds() + 60;
    }
}
