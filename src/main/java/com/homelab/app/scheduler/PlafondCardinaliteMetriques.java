package com.homelab.app.scheduler;

import io.micrometer.core.instrument.Meter;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.config.MeterFilter;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Plafond de cardinalité de l'étiquette {@code chaine} des métriques {@code scheduler_*} : les {@code scheduler.metriques.chaines-max}
 * premières chaînes vues gardent leur nom, les suivantes sont regroupées sous {@code autres}. Sans plafond, 10 000 chaînes donnaient
 * des millions de séries (52 Mo par scrape) et faisaient tuer Prometheus (OOM).
 */
@Configuration
public class PlafondCardinaliteMetriques {

    static final String AUTRES = "autres";

    @Bean
    public MeterFilter plafondDesChaines(SchedulerProperties proprietes) {
        return filtre(proprietes.getMetriques().getChainesMax());
    }

    static MeterFilter filtre(int max) {
        Set<String> gardees = ConcurrentHashMap.newKeySet();
        return new MeterFilter() {
            @Override
            public Meter.Id map(Meter.Id id) {
                if (!id.getName().startsWith("scheduler")) {
                    return id;
                }
                String chaine = id.getTag("chaine");
                if (chaine == null || AUTRES.equals(chaine) || gardees.contains(chaine)) {
                    return id;
                }
                if (gardees.size() < max) {
                    gardees.add(chaine);
                    return id;
                }
                List<Tag> tags = new ArrayList<>();
                for (Tag t : id.getTagsAsIterable()) {
                    tags.add("chaine".equals(t.getKey()) ? Tag.of("chaine", AUTRES) : t);
                }
                return id.replaceTags(io.micrometer.core.instrument.Tags.of(tags));
            }
        };
    }
}
