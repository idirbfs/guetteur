package com.homelab.guetteur;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("guetteur")
public record GuetteurProperties(@DefaultValue("") String configuration, @DefaultValue Execution execution) {

    public record Execution(@DefaultValue("false") boolean active, @DefaultValue("200") int paralleles,
            @DefaultValue("10s") Duration delai, @DefaultValue("/usr/lib/nagios/plugins") List<Path> repertoiresPlugins) {
    }
}
