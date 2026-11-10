package com.homelab.app.tempsreel;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/** Propriétés du canal temps réel, liées même quand le point d'entrée WebSocket est désactivé. */
@Configuration
@EnableConfigurationProperties(TempsReelProperties.class)
public class TempsReelConfig {
}
