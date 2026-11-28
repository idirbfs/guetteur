package com.homelab.app;

import com.homelab.app.agent.PaquetAgentService;
import com.homelab.app.agent.PaquetAgentService.PaquetVue;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.repository.AuditLogRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Dépôt, liste et lecture en flux des paquets d'agent (HTTP réel pour les statuts, service pour le reste). */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class AgentPaquetTest {

    @LocalServerPort int port;
    @Autowired PaquetAgentService service;
    @Autowired AuditLogRepository auditRepository;

    static byte[] jar(String version, String javaMinimum, String contenu) throws Exception {
        Manifest m = new Manifest();
        m.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        if (version != null) {
            m.getMainAttributes().putValue("Implementation-Version", version);
        }
        if (javaMinimum != null) {
            m.getMainAttributes().putValue("Java-Minimum", javaMinimum);
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (JarOutputStream jos = new JarOutputStream(out, m)) {
            jos.putNextEntry(new JarEntry("a.txt"));
            jos.write(contenu.getBytes(StandardCharsets.UTF_8));
            jos.closeEntry();
        }
        return out.toByteArray();
    }

    private static String v() {
        return "7." + Math.abs(UUID.randomUUID().getMostSignificantBits() % 100000) + ".0";
    }

    private HttpResponse<String> poster(byte[] contenu) throws Exception {
        String limite = "----t" + System.nanoTime();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(("--" + limite + "\r\nContent-Disposition: form-data; name=\"fichier\"; filename=\"a.jar\"\r\n"
                + "Content-Type: application/java-archive\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(contenu);
        body.write(("\r\n--" + limite + "--\r\n").getBytes(StandardCharsets.UTF_8));
        return HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://localhost:" + port
                        + "/api/v1/agents/paquets"))
                .header("Content-Type", "multipart/form-data; boundary=" + limite)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build(),
                HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void deposerLitLaVersionDuManifeste() throws Exception {
        String ver = v();
        byte[] j = jar(ver, "17", "x");
        HttpResponse<String> r = poster(j);
        assertThat(r.statusCode()).isEqualTo(201);
        assertThat(r.body()).contains("\"version\":\"" + ver + "\"").contains("\"javaMinimum\":17");
        ByteArrayOutputStream sortie = new ByteArrayOutputStream();
        service.ecrire(ver, sortie);
        assertThat(sortie.toByteArray()).isEqualTo(j);
        assertThat(service.deposer(jar(v(), null, "y"), "t").javaMinimum()).isEqualTo(21);
    }

    @Test
    void memeVersionMemeEmpreinteIdempotent() throws Exception {
        byte[] j = jar(v(), null, "meme");
        PaquetVue a = service.deposer(j, "t");
        PaquetVue b = service.deposer(j, "t");
        assertThat(b.version()).isEqualTo(a.version());
        assertThat(b.sha256()).isEqualTo(a.sha256());
        assertThat(service.lister().stream().filter(p -> p.version().equals(a.version()))).hasSize(1);
    }

    @Test
    void depotHttpCree201PuisRejeuIdempotent200SansDoublon() throws Exception {
        String ver = v();
        byte[] j = jar(ver, null, "rejeu");
        assertThat(poster(j).statusCode()).isEqualTo(201);
        assertThat(poster(j).statusCode()).isEqualTo(200);
        assertThat(service.lister().stream().filter(p -> p.version().equals(ver))).hasSize(1);
    }

    @Test
    void depotConcurrentPerduRepondCommeLeCheminSequentiel() throws Exception {
        String ver = v();
        PaquetVue gagnant = service.deposer(jar(ver, null, "gagnant"), "t");
        // chemin de rattrapage après violation d'unicité : même empreinte = rejeu, autre empreinte = 409
        PaquetAgentService.Depot rejeu = service.reconcilier(ver, gagnant.sha256());
        assertThat(rejeu.cree()).isFalse();
        assertThat(rejeu.paquet().version()).isEqualTo(ver);
        assertThatThrownBy(() -> service.reconcilier(ver, "autre"))
                .isInstanceOf(com.homelab.app.web.ConflictException.class);
    }

    @Test
    void memeVersionAutreEmpreinte409() throws Exception {
        String ver = v();
        assertThat(poster(jar(ver, null, "un")).statusCode()).isEqualTo(201);
        assertThat(poster(jar(ver, null, "deux")).statusCode()).isEqualTo(409);
    }

    @Test
    void fichierQuiNEstPasUnJar400() throws Exception {
        assertThat(poster("pas un jar".getBytes(StandardCharsets.UTF_8)).statusCode()).isEqualTo(400);
    }

    @Test
    void sansVersionDansLeManifeste400() throws Exception {
        assertThat(poster(jar(null, null, "z")).statusCode()).isEqualTo(400);
        assertThatThrownBy(() -> service.deposer(jar(v(), "abc", "z"), "t"))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void plusDe64Mio413() throws Exception {
        // socket brut : le serveur répond 413 sans lire tout le corps, le client HTTP du JDK s'y perd
        String limite = "----gros";
        byte[] debut = ("--" + limite + "\r\nContent-Disposition: form-data; name=\"fichier\"; filename=\"a.jar\"\r\n\r\n")
                .getBytes(StandardCharsets.UTF_8);
        byte[] fin = ("\r\n--" + limite + "--\r\n").getBytes(StandardCharsets.UTF_8);
        long taille = debut.length + 65L * 1024 * 1024 + fin.length;
        try (java.net.Socket s = new java.net.Socket("localhost", port)) {
            s.setSoTimeout(30000);
            java.io.InputStream in = s.getInputStream();
            Thread ecrivain = new Thread(() -> {
                try {
                    java.io.OutputStream o = s.getOutputStream();
                    o.write(("POST /api/v1/agents/paquets HTTP/1.1\r\nHost: localhost\r\nContent-Type: multipart/form-data; boundary="
                            + limite + "\r\nContent-Length: " + taille + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
                    o.write(debut);
                    byte[] bloc = new byte[1024 * 1024];
                    for (int i = 0; i < 65; i++) {
                        o.write(bloc);
                    }
                    o.write(fin);
                    o.flush();
                } catch (java.io.IOException ignore) {
                    // le serveur peut fermer avant la fin du corps
                }
            });
            ecrivain.start();
            String ligne = new java.io.BufferedReader(new java.io.InputStreamReader(in, StandardCharsets.UTF_8)).readLine();
            assertThat(ligne).contains("413");
        }
    }

    @Test
    void listeTrieePlusRecenteDAbord() throws Exception {
        service.deposer(jar("1.9.0", null, "a"), "t");
        service.deposer(jar("1.10.0", null, "b"), "t");
        List<String> versions = service.lister().stream().map(PaquetVue::version).toList();
        assertThat(versions.indexOf("1.10.0")).isLessThan(versions.indexOf("1.9.0"));
        assertThat(service.plusRecente()).isPresent();
        HttpResponse<String> r = HttpClient.newHttpClient().send(HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/api/v1/agents/paquets")).GET().build(),
                HttpResponse.BodyHandlers.ofString());
        assertThat(r.statusCode()).isEqualTo(200);
        assertThat(r.body()).contains("\"1.10.0\"");
    }

    @Test
    void auditSansContenu() throws Exception {
        String ver = v();
        PaquetVue p = service.deposer(jar(ver, null, "SECRET-CONTENU"), "tester");
        List<AuditLog> lignes = auditRepository.findAll().stream()
                .filter(a -> ("agent-paquet " + ver).equals(a.getTarget())).toList();
        assertThat(lignes).hasSize(1);
        assertThat(lignes.get(0).getAction()).isEqualTo("UPLOAD_AGENT_PACKAGE");
        assertThat(lignes.get(0).getDetails()).contains(ver, p.sha256(), String.valueOf(p.taille()))
                .doesNotContain("SECRET-CONTENU");
    }
}
