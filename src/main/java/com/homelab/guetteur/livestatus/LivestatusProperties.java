package com.homelab.guetteur.livestatus;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("guetteur.livestatus")
public record LivestatusProperties(@DefaultValue("127.0.0.1") String adresse, @DefaultValue("6558") int port,
        @DefaultValue("10s") Duration delaiLecture) {
}
