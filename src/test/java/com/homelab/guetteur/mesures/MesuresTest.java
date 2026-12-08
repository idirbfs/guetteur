package com.homelab.guetteur.mesures;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.homelab.guetteur.config.Configuration;
import com.homelab.guetteur.execution.ResultatControle;
import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.livestatus.Donnees;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

class MesuresTest {

    @Test
    void perfdataEnLignes() {
        assertEquals(List.of("perfdata,host=h\\ 1,service=disque,label=/var\\ log value=83.0,warn=90.0,crit=95.0 7000000000",
                "perfdata,host=h\\ 1,service=disque,label=temps value=0.5 7000000000",
                "perfdata,host=h\\ 1,service=disque,label=a\\=b value=-2.0 7000000000"),
                Mesures.lignes("h 1", "disque", "'/var log'=83%;90;95;0;100 temps=0.5s;;@1:2 'a=b'=-2 vide=U casse", 7));
    }

    @Test
    void uneEtiquetteVideEstIgnoree() {
        assertEquals(List.of(), Mesures.lignes("h", "s", "''=5", 7));
    }

    @Test
    void envoiParLotEtPanneSansBlocage() throws IOException {
        var recu = new ArrayList<String>();
        var code = new AtomicInteger(204);
        var serveur = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serveur.createContext("/write", e -> {
            recu.add(new String(e.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            e.sendResponseHeaders(code.get(), -1);
            e.close();
        });
        serveur.start();
        try {
            var minute = Duration.ofMinutes(1);
            var donnees = new Donnees(new Configuration(
                    List.of(new Configuration.Supervise("h", null, "h", "::1", "c", List.of("c"), minute, minute, 1)),
                    List.of(new Configuration.Supervise("h", "s p", "h", "::1", "c", List.of("c"), minute, minute, 1))));
            var mesures = new Mesures(URI.create("http://127.0.0.1:" + serveur.getAddress().getPort() + "/write"));
            mesures.lier(donnees, "http://g/d?h=$HOSTNAME$&s=$SERVICEDESC$");
            assertEquals("http://g/d?h=h&s=s%20p",
                    donnees.trouver("h", "s p").orElseThrow().ligne().get("action_url_expanded"));
            var traitement = new Traitement(() -> 9, List.of(mesures));
            traitement.appliquer(donnees.trouver("h", "s p").orElseThrow(),
                    new ResultatControle(0, "ok", "x=1", "", 1));
            traitement.appliquer(donnees.trouver("h", "").orElseThrow(), new ResultatControle(0, "ok", "", "", 1));
            mesures.envoyer();
            assertEquals(List.of("perfdata,host=h,service=s\\ p,label=x value=1.0 9000000000"), recu);
            mesures.envoyer();
            assertEquals(1, recu.size(), "rien à envoyer : aucun appel");
            code.set(500);
            traitement.appliquer(donnees.trouver("h", "s p").orElseThrow(),
                    new ResultatControle(0, "ok", "x=2", "", 1));
            mesures.envoyer();
            code.set(204);
            mesures.envoyer();
            assertEquals(3, recu.size(), "un lot refusé est retenté");
            code.set(400);
            traitement.appliquer(donnees.trouver("h", "s p").orElseThrow(),
                    new ResultatControle(0, "ok", "x=3", "", 1));
            mesures.envoyer();
            mesures.envoyer();
            assertEquals(4, recu.size(), "un lot mal formé est jeté, pas rejoué sans fin");
        } finally {
            serveur.stop(0);
        }
    }
}
