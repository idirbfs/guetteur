package com.homelab.guetteur.config;

import java.time.Duration;
import java.util.List;

public record Configuration(List<Supervise> hotes, List<Supervise> services) {

    /** Un hôte ({@code service} nul) ou un service, avec sa commande déjà découpée en arguments. */
    public record Supervise(String hote, String service, String alias, String adresse, String commande,
            List<String> arguments, Duration intervalle, Duration reessai, int essaisMax) {
    }
}
