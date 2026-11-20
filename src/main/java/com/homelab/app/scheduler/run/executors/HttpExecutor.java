package com.homelab.app.scheduler.run.executors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.ExecutorSupport;
import com.homelab.app.scheduler.run.FiltreSortantHttp;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.scheduler.run.UnknownVariableException;
import com.homelab.app.scheduler.run.sorties.DeclarationDeSorties;
import com.homelab.app.scheduler.run.sorties.ExtractionJson;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Appel HTTP : le payload est soit une URL (GET), soit un JSON
 * {"url":"...","method":"POST","headers":{"k":"v"},"body":"..."}.
 * Le corps peut aussi être un objet ou un tableau JSON, envoyé sérialisé.
 * Le payload est rendu avec les variables du run ({{NOM}}, voir {@link com.homelab.app.scheduler.run.TemplateRenderer})
 * AVANT son analyse ; variable inconnue : échec du run (code 400).
 * Succès = code 2xx.
 */
@Component
public class HttpExecutor extends ExecutorSupport implements RunExecutor {

    public static final ObjectMapper MAPPER = new ObjectMapper();

    /** Taille maximale du corps de réponse conservé en cas de succès (caractères). */
    private static final int MAX_BODY = 8000;

    private final ExecutorService workers;
    private final FiltreSortantHttp filtre;
    private final SchedulerProperties properties;
    /** Sans suivi automatique des redirections : chacune est revérifiée par le filtre avant d'être suivie. */
    private final HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();

    public HttpExecutor(RunStateService runState, SchedulerProperties properties, VariableService variableService,
                        FiltreSortantHttp filtre) {
        super(runState, variableService);
        this.filtre = filtre;
        this.properties = properties;
        this.workers = Executors.newFixedThreadPool(Math.max(1, properties.getWorkerThreads()), r -> {
            Thread t = new Thread(r, "http-executor");
            t.setDaemon(true);
            return t;
        });
        // une place par thread : un run ne passe RUNNING que s'il a un thread (#92)
        limiterAuxThreads(properties.getWorkerThreads());
    }

    @Override
    public JobType type() {
        return JobType.HTTP;
    }

    @Override
    public void dispatch(Run run) {
        if (!start(run)) {
            return; // CAS PENDING -> RUNNING perdu : aucun appel HTTP
        }
        lancer(workers, run, () -> {
            try {
                String rendu;
                try {
                    rendu = renderPayload(run);
                } catch (UnknownVariableException e) {
                    fail(run, 400, e.getMessage());
                    return;
                }
                String payload = rendu != null ? rendu : "";
                String url;
                String method = "GET";
                String body = null;
                String payloadTrimmed = payload.trim();
                if (payloadTrimmed.startsWith("{")) {
                    JsonNode spec = MAPPER.readTree(payloadTrimmed);
                    if (spec.hasNonNull("url")) {
                        url = spec.get("url").asText();
                    } else {
                        fail(run, null, "Payload HTTP sans champ 'url'");
                        return;
                    }
                    if (spec.hasNonNull("method")) {
                        method = spec.get("method").asText();
                    }
                    if (spec.hasNonNull("body")) {
                        JsonNode corps = spec.get("body");
                        body = corps.isContainerNode() ? MAPPER.writeValueAsString(corps) : corps.asText();
                    }
                } else {
                    url = payloadTrimmed;
                }

                long timeout = Math.max(1, run.getJob().getTimeoutSeconds() != null ? run.getJob().getTimeoutSeconds()
                        : properties.getHttp().getTimeoutDefautSecondes());
                URI cible = URI.create(url);
                HttpResponse<String> response;
                try {
                    response = appeler(cible, method, body, timeout);
                } catch (FiltreSortantHttp.DestinationRefusee e) {
                    fail(run, 403, e.getMessage());
                    return;
                }
                int status = response.statusCode();
                if (status >= 200 && status < 300) {
                    Map<String, String> sorties = new LinkedHashMap<>();
                    String manque = extraireSorties(run.getJob().getSorties(), response.body(), sorties);
                    if (manque != null) {
                        fail(run, status, manque);
                        return;
                    }
                    // corps entier masqué PUIS coupé à MAX_BODY (dans succeed)
                    succeed(run, status, "http-status:" + status, response.body(), MAX_BODY, false, sorties);
                } else {
                    fail(run, status, "HTTP " + status + " : " + response.body());
                }
            } catch (Exception e) {
                fail(run, null, e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage());
            }
        });
    }

    private static boolean avecCorps(String methode) {
        return "POST".equalsIgnoreCase(methode) || "PUT".equalsIgnoreCase(methode) || "PATCH".equalsIgnoreCase(methode);
    }

    /**
     * Appel avec contrôle anti-SSRF de la destination, puis de chaque redirection (au plus
     * {@code scheduler.http.max-redirections}) : une redirection vers un hôte refusé n'est jamais suivie.
     */
    private HttpResponse<String> appeler(URI depart, String methode, String corps, long timeoutSecondes) throws Exception {
        URI cible = depart;
        String m = methode.toUpperCase();
        String c = corps;
        for (int saut = 0; ; saut++) {
            filtre.verifier(cible);
            HttpRequest.Builder builder = HttpRequest.newBuilder().uri(cible).timeout(Duration.ofSeconds(timeoutSecondes));
            if (avecCorps(m)) {
                builder.method(m, HttpRequest.BodyPublishers.ofString(c != null ? c : ""));
            } else {
                builder.method(m, HttpRequest.BodyPublishers.noBody());
            }
            HttpResponse<String> reponse = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            int code = reponse.statusCode();
            boolean redirection = code == 301 || code == 302 || code == 303 || code == 307 || code == 308;
            String lieu = reponse.headers().firstValue("Location").orElse(null);
            if (!redirection || lieu == null) {
                return reponse;
            }
            if (saut >= properties.getHttp().getMaxRedirections()) {
                throw new FiltreSortantHttp.DestinationRefusee("Trop de redirections (> "
                        + properties.getHttp().getMaxRedirections() + ")");
            }
            cible = cible.resolve(lieu);
            if (code == 303 || ((code == 301 || code == 302) && avecCorps(m))) {
                m = "GET";
                c = null;
            }
        }
    }

    /**
     * Applique les sorties déclarées ({@code NOM=chemin.json}) au corps de réponse. Renvoie un message d'échec si le
     * corps n'est pas du JSON ou si un chemin déclaré ne mène à rien (la déclaration est un contrat), nul sinon.
     */
    static String extraireSorties(String declaration, String corps, Map<String, String> sorties) {
        Map<String, String> declarees = DeclarationDeSorties.analyser(declaration).variables();
        if (declarees.isEmpty()) {
            return null;
        }
        JsonNode json = ExtractionJson.lire(corps);
        if (json == null) {
            return "Sorties déclarées mais la réponse n'est pas du JSON";
        }
        for (Map.Entry<String, String> e : declarees.entrySet()) {
            var valeur = ExtractionJson.extraire(json, e.getValue());
            if (valeur.isEmpty()) {
                return "Sortie « " + e.getKey() + " » introuvable au chemin « " + e.getValue() + " » de la réponse";
            }
            sorties.put(e.getKey(), valeur.get());
        }
        return null;
    }
}
