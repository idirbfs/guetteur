package com.homelab.guetteur.metriques;

import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executors;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** {@code GET /metrics} en HTTP clair : les métriques ne portent que des noms d'hôtes, de services et des états. */
public class ServeurMetriques implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(ServeurMetriques.class);

    private final MetriquesPrometheus metriques;
    private final Disponibilite disponibilite;
    private HttpServer serveur;

    public ServeurMetriques(MetriquesPrometheus metriques) {
        this(metriques, null);
    }

    /** @param disponibilite sert {@code GET /ready} ; {@code null} : ce chemin n'existe pas */
    public ServeurMetriques(MetriquesPrometheus metriques, Disponibilite disponibilite) {
        this.metriques = metriques;
        this.disponibilite = disponibilite;
    }

    public void demarrer(InetSocketAddress adresse) {
        try {
            serveur = HttpServer.create(adresse, 0);
        } catch (IOException e) {
            throw new IllegalStateException("serveur de métriques impossible sur " + adresse, e);
        }
        serveur.createContext("/metrics", echange -> {
            try (echange) {
                if (!"GET".equals(echange.getRequestMethod())) {
                    echange.sendResponseHeaders(405, -1);
                    return;
                }
                byte[] octets = metriques.texte().getBytes(StandardCharsets.UTF_8);
                echange.getResponseHeaders().set("Content-Type", MetriquesPrometheus.typeContenu());
                echange.sendResponseHeaders(200, octets.length);
                echange.getResponseBody().write(octets);
            } catch (RuntimeException e) {
                LOG.error("Métriques en échec", e);
                throw e;
            }
        });
        if (disponibilite != null) {
            serveur.createContext("/ready", echange -> {
                try (echange) {
                    String raison = disponibilite.prete() ? null : disponibilite.raison();
                    byte[] octets = (raison == null ? "pret\n" : raison + "\n").getBytes(StandardCharsets.UTF_8);
                    echange.getResponseHeaders().set("Content-Type", "text/plain; charset=utf-8");
                    echange.sendResponseHeaders(raison == null ? 200 : 503, octets.length);
                    echange.getResponseBody().write(octets);
                }
            });
        }
        serveur.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        serveur.start();
        LOG.info("Métriques Prometheus à l'écoute sur {}", serveur.getAddress());
    }

    public int port() {
        return serveur.getAddress().getPort();
    }

    @Override
    public void close() {
        if (serveur != null) {
            serveur.stop(0);
        }
    }
}
