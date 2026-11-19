package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ConnexionRepository;
import com.homelab.app.scheduler.ConnexionTester;
import com.homelab.app.scheduler.VerificationExterne;
import com.homelab.app.scheduler.VerificationExterne.Controle;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

/** Vérification des dépendances externes d'une conception avant sa mise en production. */
@SpringBootTest
class VerificationExterneTest {

    @org.springframework.beans.factory.annotation.Autowired
    private com.homelab.app.repository.EnvironmentRepository envRepoD;

    /** Environnement par défaut des chaînes de test ({@code _OLD_}) : celui où se résolvent connexions et calendriers. */
    private com.homelab.app.domain.Environment environnementD() {
        return envRepoD.findByCode("_OLD_").orElseThrow();
    }

    @Autowired VerificationExterne verification;
    @Autowired ApplicationRepository applications;
    @Autowired ChainRepository chains;
    @Autowired ConnexionRepository connexions;
    @Autowired ObjectMapper json;
    @MockitoBean ConnexionTester testeur;

    private HttpServer serveur;

    @AfterEach
    void arreter() {
        if (serveur != null) { serveur.stop(0); }
    }

    private Chain chaine(String code) {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applications.save(app);
        Chain c = new Chain();
        c.setApplication(app);
        c.setName("c-" + code);
        return chains.save(c);
    }

    private static String etape(String ref, String type, String payload) {
        String p = payload.replace("\\", "\\\\").replace("\"", "\\\"");
        return "{\"ref\":\"" + ref + "\",\"name\":\"" + ref + "\",\"job\":{\"fields\":{\"applicationId\":%APP%,\"name\":\"j-" + ref
                + "\",\"type\":\"" + type + "\",\"taskPayload\":\"" + p + "\"}}}";
    }

    private List<Controle> verifier(Chain c, String... etapes) throws Exception {
        String steps = String.join(",", etapes).replace("%APP%", String.valueOf(c.getApplication().getId()));
        return verification.verifier(c, json.readTree("{\"steps\":[" + steps + "],\"edges\":[]}"));
    }

    private int portLibre() throws Exception {
        try (ServerSocket s = new ServerSocket(0)) { return s.getLocalPort(); }
    }

    @Test
    void sansDependanceExterneToutEstVert() throws Exception {
        Chain c = chaine("VE-VIDE");
        List<Controle> r = verifier(c, etape("a", "SHELL", "echo ok"));
        assertThat(r).isEmpty();
        assertThat(VerificationExterne.toutVert(r)).isTrue();
    }

    @Test
    void httpJoignableVertInjoignableRouge() throws Exception {
        serveur = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serveur.start();
        Chain c = chaine("VE-HTTP");
        String vert = "http://127.0.0.1:" + serveur.getAddress().getPort() + "/sante";
        String rouge = "http://127.0.0.1:" + portLibre() + "/";
        List<Controle> r = verifier(c, etape("ok", "HTTP", vert), etape("ko", "HTTP", "{\"url\":\"" + rouge + "\",\"method\":\"POST\"}"));
        assertThat(r).hasSize(2);
        assertThat(r.get(0).ok()).isTrue();
        assertThat(r.get(0).cible()).startsWith("127.0.0.1:");
        assertThat(r.get(1).ok()).isFalse();
        assertThat(r.get(1).message()).contains("injoignable");
        assertThat(VerificationExterne.toutVert(r)).isFalse();
    }

    @Test
    void httpAvecVariableDeLApplicationOuVariableInconnue() throws Exception {
        serveur = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serveur.start();
        Chain c = chaine("VE-VAR");
        List<Controle> r = verifier(c, etape("inconnue", "HTTP", "http://{{HOTE_INCONNU}}/x"));
        assertThat(r.get(0).ok()).isFalse();
        assertThat(r.get(0).message()).contains("Variable inconnue");
    }

    @Test
    void connexionTesteeParLeTesteurEtIntrouvableEnRouge() throws Exception {
        Chain c = chaine("VE-CNX");
        for (String nom : List.of("bonne", "mauvaise")) {
            Connexion x = new Connexion();
            x.setEnvironment(environnementD());
            x.setName(nom);
            x.setType(ConnexionType.SSH);
            x.setUsername("u");
            x.setOptions("{}");
            connexions.save(x);
        }
        when(testeur.tester(any())).thenAnswer(i -> {
            Connexion x = i.getArgument(0);
            return x.getName().equals("bonne") ? new ConnexionTester.Resultat(true, "Connexion SSH établie")
                    : new ConnexionTester.Resultat(false, "Authentification refusée");
        });
        List<Controle> r = verifier(c,
                etape("bonne", "SSH", "{\"connexion\":\"bonne\",\"command\":\"ls\"}"),
                etape("mauvaise", "SSH", "{\"connexion\":\"mauvaise\",\"command\":\"ls\"}"),
                etape("absente", "SSH", "{\"connexion\":\"absente\",\"command\":\"ls\"}"),
                etape("sans", "SSH", "{\"command\":\"ls\"}"));
        assertThat(r).extracting(Controle::ok).containsExactly(true, false, false, false);
        assertThat(r.get(1).message()).isEqualTo("Authentification refusée");
        assertThat(r.get(2).message()).contains("introuvable");
        assertThat(r.get(3).message()).contains("Aucune connexion");
    }

    @Test
    void leTesteurDeConnexionTravailleDansUneSession() throws Exception {
        Chain c = chaine("VE-SESSION");
        Connexion x = new Connexion();
        x.setEnvironment(environnementD());
        x.setName("lazy");
        x.setType(ConnexionType.SSH);
        x.setUsername("u");
        x.setOptions("{}");
        connexions.save(x);
        // le vrai testeur lit l'environnement de la connexion (relation paresseuse) : sans session, « no session »
        when(testeur.tester(any())).thenAnswer(i -> {
            Connexion k = i.getArgument(0);
            return new ConnexionTester.Resultat(true, "environnement " + k.getEnvironment().getCode());
        });
        List<Controle> r = verifier(c, etape("a", "SSH", "{\"connexion\":\"lazy\",\"command\":\"ls\"}"));
        assertThat(r.get(0).ok()).as(r.get(0).message()).isTrue();
        assertThat(r.get(0).message()).isEqualTo("environnement _OLD_");
    }

    @Test
    void kubernetesDesactiveEstRouge() throws Exception {
        Chain c = chaine("VE-K8S");
        List<Controle> r = verifier(c, etape("k", "K8S_JOB", "{}"));
        assertThat(r).hasSize(1);
        assertThat(r.get(0).ok()).isFalse();
        assertThat(r.get(0).message()).contains("désactivée");
    }

    @Test
    void agentSansDesignationOuInconnuEstRouge() throws Exception {
        Chain c = chaine("VE-AGT");
        List<Controle> r = verifier(c, etape("a", "AGENT", "{}"));
        assertThat(r.get(0).ok()).isFalse();
        assertThat(r.get(0).message()).contains("agent");
    }

    @Test
    void lesMessagesNeContiennentJamaisLePayload() throws Exception {
        Chain c = chaine("VE-SECRET");
        List<Controle> r = verifier(c, etape("a", "HTTP", "http://127.0.0.1:" + portLibre() + "/?token=SUPER-SECRET"));
        assertThat(r.get(0).message()).doesNotContain("SUPER-SECRET");
        assertThat(r.get(0).cible()).doesNotContain("SUPER-SECRET");
    }
}
