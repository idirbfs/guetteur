package com.homelab.guetteur;

import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("guetteur")
public record GuetteurProperties(@DefaultValue("") String configuration, @DefaultValue Execution execution,
        @DefaultValue Stockage base, @DefaultValue("365") int conservationJours, @DefaultValue Redis redis, @DefaultValue MesuresReglages mesures, @DefaultValue Workers workers, @DefaultValue Secours secours, @DefaultValue Partage partage) {

    /** {@code port} à 0 : pas de workers distants. */
    public record Workers(@DefaultValue("0") int port, @DefaultValue("127.0.0.1") String adresse,
            @DefaultValue("") String jetons, @DefaultValue("") String magasin, @DefaultValue("") String motDePasse,
            @DefaultValue("") String temoin) {
    }

    /**
     * Plusieurs Guetteur se partagent les hôtes (voir {@code Partage}). {@code total} à 1 : pas de partage.
     * {@code indice} : de 0 à {@code total - 1}, ou {@code auto} pour l'ordinal à la fin du nom d'hôte (« guetteur-1 »).
     */
    public record Partage(@DefaultValue("1") int total, @DefaultValue("auto") String indice) {
    }

    public record Secours(@DefaultValue("false") boolean actif, @DefaultValue("guetteur:chef") String cle,
            @DefaultValue("15s") Duration duree) {
    }

    /** {@code url} : écriture au protocole InfluxDB ; {@code graphe} : lien posé sur chaque objet dans Thruk. */
    public record MesuresReglages(@DefaultValue("") String url, @DefaultValue("") String graphe) {
    }

    /** Sans URL : les états sont perdus à l'arrêt. */
    public record Redis(@DefaultValue("") String url, @DefaultValue("guetteur:etats") String cle) {
    }

    /** Sans URL : H2 en mémoire. */
    public record Stockage(@DefaultValue("") String url, @DefaultValue("") String utilisateur,
            @DefaultValue("") String motDePasse) {
    }

    public record Execution(@DefaultValue("false") boolean active, @DefaultValue("200") int paralleles,
            @DefaultValue("10s") Duration delai, @DefaultValue("/usr/lib/nagios/plugins") List<Path> repertoiresPlugins,
            @DefaultValue("true") boolean nrpeInterne, @DefaultValue("5000") int parallelesReseau) {
    }
}
