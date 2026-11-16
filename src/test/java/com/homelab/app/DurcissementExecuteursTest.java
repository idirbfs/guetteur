package com.homelab.app;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Exécuteurs durcis (sécurité désactivée) : environnement SHELL maîtrisé, filtrage HTTP anti-SSRF, redirections revérifiées. */
class DurcissementExecuteursTest extends SubChainTestBase {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private HttpServer serveur;
    private String base;
    private final List<String> vues = new CopyOnWriteArrayList<>();

    @BeforeEach
    void demarrer() throws Exception {
        serveur = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        serveur.createContext("/", ex -> {
            vues.add(ex.getRequestURI().getPath());
            String chemin = ex.getRequestURI().getPath();
            if (chemin.equals("/vers-metadonnees")) {
                ex.getResponseHeaders().add("Location", "http://169.254.169.254/latest/meta-data/");
                ex.sendResponseHeaders(302, -1);
            } else if (chemin.equals("/vers-final")) {
                ex.getResponseHeaders().add("Location", "/final");
                ex.sendResponseHeaders(302, -1);
            } else if (chemin.equals("/boucle")) {
                ex.getResponseHeaders().add("Location", "/boucle");
                ex.sendResponseHeaders(302, -1);
            } else {
                byte[] r = "ok".getBytes(StandardCharsets.UTF_8);
                ex.sendResponseHeaders(200, r.length);
                ex.getResponseBody().write(r);
            }
            ex.close();
        });
        serveur.start();
        base = "http://127.0.0.1:" + serveur.getAddress().getPort();
    }

    @AfterEach
    void arreter() {
        serveur.stop(0);
    }

    private Run executer(JobType type, String payload) throws Exception {
        int n = SEQ.incrementAndGet();
        Chain c = chain(app("DURCI" + n), "c" + n);
        var etape = etape(c, "e", type, payload, 0, 60);
        Production p = produire(c, DATE.plusDays(n));
        avancerJusquaFin(p);
        return runDe(p, etape);
    }

    @Test
    void shellNeVoitPasLEnvironnementDuProcessusParent() throws Exception {
        assertThat(System.getenv("PATH")).isNotNull();
        Run run = executer(JobType.SHELL, "env; echo \"cwd=$(pwd)\"");
        assertThat(run.getStatus()).isEqualTo(RunStatus.DONE_OK);
        String sortie = run.getDetails();
        assertThat(sortie).contains("PATH=").contains("CHAINE=").contains("RUN_ID=");
        // rien d'hérité hors liste blanche : ni JAVA_HOME, ni variables Maven/JVM du processus de test
        assertThat(sortie).doesNotContain("JAVA_HOME=").doesNotContain("MAVEN").doesNotContain("JAVA_TOOL_OPTIONS");
        // HOME et répertoire courant : sous-répertoire propre au run
        assertThat(sortie).containsPattern("HOME=\\S*run-" + run.getId() + "-");
        assertThat(sortie).containsPattern("cwd=\\S*run-" + run.getId() + "-");
    }

    @Test
    void httpRefuseLesMetadonneesCloudEn403() throws Exception {
        Run run = executer(JobType.HTTP, "http://169.254.169.254/latest/meta-data/");
        assertThat(run.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(run.getExitCode()).isEqualTo(403);
        assertThat(run.getDetails()).contains("Destination refusée");
    }

    @Test
    void httpRefuseUnNomInterneKubernetes() throws Exception {
        Run run = executer(JobType.HTTP, "http://kubernetes.default.svc.cluster.local/api");
        assertThat(run.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(run.getExitCode()).isEqualTo(403);
    }

    @Test
    void redirectionVersUnHoteRefuseNEstPasSuivie() throws Exception {
        Run run = executer(JobType.HTTP, base + "/vers-metadonnees");
        assertThat(run.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(run.getExitCode()).isEqualTo(403);
        assertThat(vues).containsExactly("/vers-metadonnees");
    }

    @Test
    void redirectionVersUnHoteAutoriseEstSuivie() throws Exception {
        Run run = executer(JobType.HTTP, base + "/vers-final");
        assertThat(run.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(vues).containsExactly("/vers-final", "/final");
    }

    @Test
    void redirectionsEnBoucleBornees() throws Exception {
        Run run = executer(JobType.HTTP, base + "/boucle");
        assertThat(run.getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(run.getDetails()).contains("Trop de redirections");
    }
}
