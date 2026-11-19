package com.homelab.app.tempsreel;

import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Environment;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.security.oauth2.jwt.BadJwtException;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.convention.TestBean;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Sécurité activée : le jeton OIDC est accepté en paramètre {@code access_token} (jamais ailleurs que sur le
 * WebSocket), validé comme pour le REST, et les événements sont filtrés par application. Le décodeur de jetons est
 * remplacé par un décodeur de test (pas d'émetteur OIDC réel) : la validation de signature n'est pas l'objet ici.
 */
@TestPropertySource(properties = {
        "scheduler.security.enabled=true",
        "scheduler.security.admins-initiaux=chef-test",
        "scheduler.realtime.heartbeat-ms=400",
})
class SecuriteTempsReelTest extends AbstractTempsReelTest {

    private static final Map<String, Jwt> JETONS = new ConcurrentHashMap<>();

    @TestBean
    JwtDecoder jwtDecoder;

    static JwtDecoder jwtDecoder() {
        return token -> {
            Jwt jwt = JETONS.get(token);
            if (jwt == null) {
                throw new BadJwtException("jeton inconnu");
            }
            return jwt;
        };
    }

    @Autowired ApplicationRepository applicationRepository;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired org.springframework.context.ApplicationContext contexte;

    /** Jeton d'un utilisateur qui peut lire les productions des applications {@code apps} (null : aucun droit). */
    private String jeton(String nom, List<String> apps, long validiteSecondes) {
        String sujet = nom + "-" + idUnique();
        if (apps != null) {
            new com.homelab.app.DroitsDeTest(contexte).utilisateur(sujet,
                    apps.stream().map(a -> a.startsWith("COM") ? "ENV:" + a + ":PRODUCTION:READ" : a + ":PRODUCTION:READ")
                            .toArray(String[]::new));
        }
        return jetonDe(sujet, validiteSecondes);
    }

    /** Jeton d'un administrateur (profil ADMIN). */
    private String jetonAdmin(String nom, long validiteSecondes) {
        String sujet = nom + "-" + idUnique();
        new com.homelab.app.DroitsDeTest(contexte).administrateur(sujet);
        return jetonDe(sujet, validiteSecondes);
    }

    private static String jetonDe(String sujet, long validiteSecondes) {
        String valeur = sujet + "-" + idUnique();
        Instant maintenant = Instant.now();
        Jwt.Builder builder = Jwt.withTokenValue(valeur).header("alg", "none").subject(sujet)
                .claim("groups", List.of("ordonnanceur")).issuedAt(maintenant).expiresAt(maintenant.plusSeconds(validiteSecondes));
        JETONS.put(valeur, builder.build());
        return valeur;
    }

    private long chaineDeLApplication(String code) {
        Application a = new Application();
        a.setCode(code);
        a.setName(code);
        a = applicationRepository.save(a);
        Chain c = new Chain();
        c.setApplication(a);
        c.setName("chaine-" + code);
        c = chainRepository.save(c);
        new com.homelab.app.DroitsDeTest(contexte).cataloguer(c); // le profil ADMIN couvre les applications du catalogue
        return c.getId();
    }

    private String urlAvec(String jeton) {
        return url() + "?access_token=" + jeton;
    }

    @Test
    void sansJetonLaPoigneeDeMainEstRefusee() throws Exception {
        assertThat(ClientWs.refus(url())).as("poignée de main refusée en 401").isEqualTo(401);
    }

    @Test
    void unJetonInconnuEstRefuse() throws Exception {
        assertThat(ClientWs.refus(urlAvec("n-importe-quoi"))).isEqualTo(401);
    }

    @Test
    void unJetonValideEnParametreOuvreLaSession() throws Exception {
        ClientWs client = ClientWs.connecter(urlAvec(jeton("alice", null, 3600)));
        try {
            assertThat(client.suivante(5000).get("type").asText()).isEqualTo("HELLO");
        } finally {
            client.fermer();
        }
    }

    @Test
    void leParametreAccessTokenNEstJamaisAccepteSurLeRest() {
        String jeton = jetonAdmin("alice", 3600);
        RestClient rest = RestClient.builder().requestFactory(new SimpleClientHttpRequestFactory())
                .baseUrl("http://localhost:" + port).build();
        assertThatThrownBy(() -> rest.get().uri("/api/v1/chains?access_token=" + jeton).retrieve().toBodilessEntity())
                .isInstanceOfSatisfying(HttpClientErrorException.class,
                        e -> assertThat(e.getStatusCode().value()).isEqualTo(401));
        // avec l'en-tête, le même jeton passe : le jeton est bon, c'est la route qui ne l'accepte pas en paramètre
        assertThat(rest.get().uri("/api/v1/chains").header("Authorization", "Bearer " + jeton)
                .retrieve().toBodilessEntity().getStatusCode().is2xxSuccessful()).isTrue();
    }

    @Test
    void chaqueUtilisateurNeRecoitQueLesEvenementsDeSesApplications() throws Exception {
        String fin = "FIN" + idUnique();
        String rh = "RH" + idUnique();
        String commun = "COM" + idUnique(); // environnement dont tous les clients restreints voient la sentinelle
        long chaineFin = chaineDeLApplication(fin);
        long chaineRh = chaineDeLApplication(rh);
        new com.homelab.app.DroitsDeTest(contexte).cataloguer(environmentRepository.save(new Environment(commun)));

        // tous les jetons d'abord : créer un utilisateur change la version de sécurité et ferme les sessions ouvertes
        String jAdmin = jetonAdmin("root", 3600);
        String jFin = jeton("fin", List.of(fin, commun), 3600);
        String jRh = jeton("rh", List.of(rh, commun), 3600);
        String jNul = jeton("nul", null, 3600);
        String jMulti = jeton("multi", List.of(fin, rh, commun), 3600);
        ClientWs admin = ClientWs.connecter(urlAvec(jAdmin));
        ClientWs delaFin = ClientWs.connecter(urlAvec(jFin));
        ClientWs delaRh = ClientWs.connecter(urlAvec(jRh));
        ClientWs sansDroit = ClientWs.connecter(urlAvec(jNul));
        ClientWs tous = ClientWs.connecter(urlAvec(jMulti));
        try {
            for (ClientWs c : List.of(admin, delaFin, delaRh, sansDroit, tous)) {
                c.suivante(5000); // HELLO
            }
            long sentinelle = idUnique();
            // un abonnement explicite à la chaîne d'une application étrangère ne contourne pas l'ACL
            delaFin.envoyer("{\"action\":\"subscribe\",\"chainIds\":[" + chaineFin + "," + chaineRh + ","
                    + sentinelle + "]}");
            delaFin.envoyer("{\"action\":\"ping\"}");
            delaFin.attendre(t -> "PONG".equals(t.get("type").asText()), 5000);

            // codes d'application non fournis : résolus côté serveur depuis la chaîne
            dansUneTransaction(() -> {
                publicateur.publier(EvenementTempsReel.chaine(chaineFin));
                publicateur.publier(EvenementTempsReel.chaine(chaineRh));
            });
            dansUneTransaction(() -> publicateur.publier(EvenementTempsReel.chaine(sentinelle, commun, commun)));

            assertThat(ids(jusquALaSentinelle(admin, sentinelle))).containsExactly(chaineFin, chaineRh);
            assertThat(ids(jusquALaSentinelle(delaFin, sentinelle))).containsExactly(chaineFin);
            assertThat(ids(jusquALaSentinelle(delaRh, sentinelle))).containsExactly(chaineRh);
            assertThat(ids(jusquALaSentinelle(tous, sentinelle))).containsExactly(chaineFin, chaineRh);
            assertThat(ids(sansDroit.videLaFile())).as("aucun droit : aucun événement").isEmpty();
        } finally {
            for (ClientWs c : List.of(admin, delaFin, delaRh, sansDroit, tous)) {
                c.fermer();
            }
        }
    }

    @Test
    void lesEvenementsAgentsNeVontQuAuxSessionsAvecLeDroitAgentLecture() throws Exception {
        String sujetAgents = "agents-" + idUnique();
        String sujetSans = "sans-" + idUnique();
        com.homelab.app.DroitsDeTest droits = new com.homelab.app.DroitsDeTest(contexte);
        droits.utilisateur(sujetAgents, "GLOBAL:AGENT:READ");
        droits.utilisateur(sujetSans, "GLOBAL:APPLICATION:READ");
        ClientWs avec = ClientWs.connecter(urlAvec(jetonDe(sujetAgents, 3600)));
        ClientWs sans = ClientWs.connecter(urlAvec(jetonDe(sujetSans, 3600)));
        try {
            avec.suivante(5000);
            sans.suivante(5000);
            long sentinelle = idUnique();
            dansUneTransaction(() -> {
                publicateur.publier(EvenementTempsReel.agent(42L));
                publicateur.publier(EvenementTempsReel.chaine(sentinelle));
            });
            assertThat(avec.attendre(t -> "AGENT_UPDATED".equals(t.get("type").asText()), 5000)).isNotNull();
            sans.attendre(t -> t.has("chainId") && t.get("chainId").asLong() == sentinelle, 5000);
            assertThat(sans.videLaFile()).noneMatch(t -> "AGENT_UPDATED".equals(t.get("type").asText()));
        } finally {
            avec.fermer();
            sans.fermer();
        }
    }

    @Test
    void laSessionEstFermeeEn4401QuandLesDroitsChangent() throws Exception {
        String sujet = "change-" + idUnique();
        com.homelab.app.DroitsDeTest droits = new com.homelab.app.DroitsDeTest(contexte);
        droits.utilisateur(sujet, "GLOBAL:AGENT:READ");
        ClientWs client = ClientWs.connecter(urlAvec(jetonDe(sujet, 3600)));
        client.suivante(5000); // HELLO
        droits.utilisateur(sujet, "GLOBAL:APPLICATION:READ"); // nouvelle version de sécurité
        assertThat(client.attendreFermeture(10_000)).as("fermée par le serveur").isTrue();
        assertThat(client.codeFermeture()).isEqualTo(4401);
        assertThat(client.motifFermeture()).isEqualTo("Droits modifiés");
    }

    @Test
    void seuleLaSessionDeLUtilisateurModifieEstFermee() throws Exception {
        String modifie = "modifie-" + idUnique();
        String intact = "intact-" + idUnique();
        com.homelab.app.DroitsDeTest droits = new com.homelab.app.DroitsDeTest(contexte);
        droits.utilisateur(modifie, "GLOBAL:AGENT:READ");
        droits.utilisateur(intact, "GLOBAL:AGENT:READ");
        ClientWs a = ClientWs.connecter(urlAvec(jetonDe(modifie, 3600)));
        ClientWs b = ClientWs.connecter(urlAvec(jetonDe(intact, 3600)));
        try {
            a.suivante(5000);
            b.suivante(5000);
            droits.utilisateur(modifie, "GLOBAL:APPLICATION:READ"); // la version change, les droits de b non
            assertThat(a.attendreFermeture(10_000)).isTrue();
            assertThat(a.codeFermeture()).isEqualTo(4401);
            Thread.sleep(1500); // plusieurs battements (400 ms) après la fermeture de a
            assertThat(b.attendreFermeture(0)).as("l'autre utilisateur reste connecté").isFalse();
            dansUneTransaction(() -> publicateur.publier(EvenementTempsReel.agent(7L)));
            assertThat(b.attendre(t -> "AGENT_UPDATED".equals(t.get("type").asText()), 5000)).isNotNull();
        } finally {
            a.fermer();
            b.fermer();
        }
    }

    @Test
    void leJetonNApparaitDansAucunJournalEnDebug() throws Exception {
        ch.qos.logback.classic.Logger racine =
                (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);
        ch.qos.logback.classic.Logger spring = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("org.springframework");
        ch.qos.logback.classic.Logger nous = (ch.qos.logback.classic.Logger) org.slf4j.LoggerFactory.getLogger("com.homelab.app.tempsreel");
        // liste sûre pour plusieurs threads : l'appender est attaché à la racine, donc écrit par tous les threads de la JVM de test
        // (une ArrayList ordinaire levait ConcurrentModificationException de façon intermittente)
        java.util.List<ch.qos.logback.classic.spi.ILoggingEvent> evenements = new java.util.concurrent.CopyOnWriteArrayList<>();
        ch.qos.logback.core.AppenderBase<ch.qos.logback.classic.spi.ILoggingEvent> appender =
                new ch.qos.logback.core.AppenderBase<>() {
                    @Override
                    protected void append(ch.qos.logback.classic.spi.ILoggingEvent e) {
                        evenements.add(e);
                    }
                };
        appender.start();
        racine.addAppender(appender);
        ch.qos.logback.classic.Level niveauSpring = spring.getLevel();
        ch.qos.logback.classic.Level niveauNous = nous.getLevel();
        spring.setLevel(ch.qos.logback.classic.Level.DEBUG);
        nous.setLevel(ch.qos.logback.classic.Level.DEBUG);
        String jeton = jetonAdmin("secret", 3600);
        try {
            ClientWs client = ClientWs.connecter(urlAvec(jeton));
            client.suivante(5000);
            client.envoyer("{\"action\":\"ping\"}");
            client.suivante(5000);
            client.fermer();
            client.attendreFermeture(5000);
            assertThat(evenements).as("des journaux ont bien été produits").isNotEmpty();
            assertThat(evenements).noneMatch(e -> e.getFormattedMessage().contains(jeton)
                    || String.valueOf(e.getArgumentArray() == null ? "" : java.util.Arrays.toString(e.getArgumentArray()))
                    .contains(jeton));
        } finally {
            racine.detachAppender(appender);
            spring.setLevel(niveauSpring);
            nous.setLevel(niveauNous);
        }
    }

    @Test
    void leServeurEnvoieDesPingsEtLaSessionTientGraceAuxPong() throws Exception {
        ClientWs client = ClientWs.connecter(urlAvec(jetonAdmin("alice", 3600)));
        try {
            client.suivante(5000); // HELLO
            long fin = System.currentTimeMillis() + 10_000;
            while (client.pings.get() < 4 && System.currentTimeMillis() < fin) {
                Thread.sleep(50);
            }
            assertThat(client.pings.get()).as("Ping du serveur toutes les 400 ms").isGreaterThanOrEqualTo(4);
            // plus de 3 intervalles écoulés sans message du client : seul le Pong automatique le garde en vie
            client.envoyer("{\"action\":\"ping\"}");
            assertThat(client.suivante(5000).get("type").asText()).isEqualTo("PONG");
            assertThat(client.attendreFermeture(0)).isFalse();
        } finally {
            client.fermer();
        }
    }

    @Test
    void laSessionSeFermeALEcheanceDuJeton() throws Exception {
        ClientWs client = ClientWs.connecter(urlAvec(jetonAdmin("alice", 2)));
        client.suivante(5000); // HELLO
        long debut = System.currentTimeMillis();
        assertThat(client.attendreFermeture(10_000)).as("fermée par le serveur").isTrue();
        assertThat(System.currentTimeMillis() - debut).as("pas avant l'échéance").isGreaterThanOrEqualTo(1000);
        assertThat(client.codeFermeture()).isEqualTo(1008);
        assertThat(client.motifFermeture()).isEqualTo("jeton expiré");
    }

    private static List<Long> ids(List<JsonNode> trames) {
        return trames.stream().map(t -> t.get("chainId").asLong()).toList();
    }
}
