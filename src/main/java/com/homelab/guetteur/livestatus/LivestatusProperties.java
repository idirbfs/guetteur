package com.homelab.guetteur.livestatus;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("guetteur.livestatus")
public record LivestatusProperties(@DefaultValue("127.0.0.1") String adresse, @DefaultValue("6558") int port,
        @DefaultValue("10s") Duration delaiLecture, @DefaultValue("100") int connexionsMax,
        @DefaultValue("1048576") int tailleMax, @DefaultValue("8000") int journalMax,
        @DefaultValue("5000") int lignesMax, @DefaultValue("500") int colonnesMax,
        @DefaultValue("2s") Duration dureeRegexMax) {

    /** Les bornes du serveur : connexions, taille d'une demande, extrait journalisé, taille d'une requête. */
    public ServeurLivestatus.Reglages bornes() {
        return new ServeurLivestatus.Reglages(connexionsMax, tailleMax, journalMax,
                new Analyseur.Limites(lignesMax, colonnesMax, dureeRegexMax));
    }
}
