package com.homelab.guetteur.livestatus;

import java.net.InetSocketAddress;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties(LivestatusProperties.class)
class ConfigurationLivestatus {

    @Bean(destroyMethod = "close")
    ServeurLivestatus serveurLivestatus(LivestatusProperties reglages, Donnees donnees) {
        return new ServeurLivestatus(new InetSocketAddress(reglages.adresse(), reglages.port()), donnees,
                reglages.delaiLecture());
    }
}
