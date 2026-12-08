package com.homelab.guetteur.execution;

import com.homelab.guetteur.livestatus.Donnees;
import java.util.Map;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Une zone sans worker ne doit pas rester affichée OK sans réserve : ses objets sont marqués périmés, et le service
 * « zone &lt;nom&gt; » de l'hôte témoin, s'il est déclaré, reçoit l'état de la zone.
 */
public class SurveillanceZones {

    private static final Logger LOG = LoggerFactory.getLogger(SurveillanceZones.class);
    private static final double PERIME = 10.0;

    private final Donnees donnees;
    private final ToIntFunction<String> workers;
    private final Traitement traitement;
    private final String temoin;
    private final Map<String, java.util.List<Donnees.Surveille>> zones;

    public SurveillanceZones(Donnees donnees, ToIntFunction<String> workers, Traitement traitement, String temoin) {
        this.donnees = donnees;
        this.workers = workers;
        this.traitement = traitement;
        this.temoin = temoin;
        this.zones = donnees.surveilles().stream().filter(s -> !s.definition().options().zone().isEmpty())
                .collect(Collectors.groupingBy(s -> s.definition().options().zone()));
    }

    public void verifier() {
        zones.forEach((zone, objets) -> {
            int presents = workers.applyAsInt(zone);
            if (presents == 0) {
                LOG.error("Aucun worker pour la zone {} : {} contrôle(s) à l'arrêt", zone, objets.size());
                objets.forEach(s -> s.ligne().maj(Map.of("staleness", PERIME)));
            }
            if (!temoin.isEmpty()) {
                donnees.trouver(temoin, "zone " + zone).ifPresent(service -> traitement.appliquer(service,
                        presents == 0 ? new ResultatControle(2, "aucun worker pour la zone " + zone, "", "", 0)
                                : new ResultatControle(0, presents + " worker(s) pour la zone " + zone, "", "", 0)));
            }
        });
    }
}
