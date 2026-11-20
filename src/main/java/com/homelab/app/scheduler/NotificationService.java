package com.homelab.app.scheduler;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.Run;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Notifications webhook (JSON, POST).
 * <p>
 * Envoi toujours asynchrone sur un exécuteur dédié et borné ({@code scheduler.notifications.threads}, {@value #THREADS}
 * par défaut, file de {@code scheduler.notifications.file}, {@value #FILE} messages par défaut ; file pleine = message
 * abandonné avec un avertissement) : l'appelant (tick,
 * transition d'état) n'attend jamais le webhook et ne reçoit jamais d'exception. Chaque message fait
 * au plus {@code scheduler.notifications.tentatives} ({@value #TENTATIVES} par défaut) tentatives, chacune bornée par
 * {@code scheduler.notifications.timeout-ms}
 * (5 s par défaut), séparées par une pause de {@code retry-pause-ms} puis du double. Une tentative
 * réussit sur une réponse 2xx.
 * <p>
 * Corps : {@code {chaine, production, run, etat, message, date}} ({@link AlertPayload}). Les
 * notifications historiques ({@link #runFailed}, {@link #productionFailed}), destinées au webhook global
 * {@code scheduler.notifications.webhook-url} (vide = désactivé), y ajoutent le champ {@code text}.
 * Les journaux ne contiennent jamais l'URL complète : seuls schéma, hôte et port y figurent (les jetons
 * de webhook se logent souvent dans le chemin, les identifiants et la requête sont donc exclus aussi).
 */
@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    /** Valeurs par défaut de {@code scheduler.notifications.tentatives}, {@code .threads} et {@code .file}. */
    public static final int TENTATIVES = 3;
    static final int THREADS = 2;
    static final int FILE = 200;

    /** Corps d'une alerte. {@code run} vaut 0 pour une alerte de production (pas de run particulier). */
    public record AlertPayload(String chaine, long production, long run, String etat, String message, Instant date) {
    }

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final SchedulerProperties properties;
    private final ClockService clock;
    private final HttpClient client;
    private final ThreadPoolExecutor executor;
    /** Tâches soumises et pas encore terminées (file + en cours). */
    private final AtomicInteger enCours = new AtomicInteger();

    public NotificationService(SchedulerProperties properties, ClockService clock) {
        this.properties = properties;
        this.clock = clock;
        this.client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(properties.getNotifications().getTimeoutMs()))
                .build();
        AtomicInteger seq = new AtomicInteger();
        int threads = properties.getNotifications().getThreads();
        this.executor = new ThreadPoolExecutor(threads, threads, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(properties.getNotifications().getFile()), r -> {
                    Thread t = new Thread(r, "notify-" + seq.incrementAndGet());
                    t.setDaemon(true);
                    return t;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    @PreDestroy
    void arreter() {
        executor.shutdownNow();
    }

    /** Envoie une alerte au webhook donné (asynchrone, 3 tentatives, jamais d'exception). */
    public void send(String webhookUrl, AlertPayload p) {
        try {
            String corps = MAPPER.writeValueAsString(champs(p));
            soumettre(() -> livrer(webhookUrl, corps, p.message()));
        } catch (Exception e) {
            log.warn("Notification webhook non envoyée : {}", e.getClass().getSimpleName());
        }
    }

    /** Notification historique d'un run en échec vers le webhook global (sans effet s'il est vide). */
    public void runFailed(Run run) {
        String webhook = webhookGlobal();
        if (webhook == null) {
            return;
        }
        String subject = "Run " + run.getId() + " en échec (production " + run.getProduction().getId() + ")";
        String texte = "[ORDONNANCEUR] Échec : " + subject + " — job " + run.getJob().getName()
                + " (exit " + run.getExitCode() + ")";
        AlertPayload p = new AlertPayload(run.getProduction().getChain().getName(), run.getProduction().getId(),
                run.getId(), String.valueOf(run.getStatus()), messageEchec(run), clock.now());
        envoyerHistorique(webhook, p, texte);
    }

    /** Notification historique d'une production en échec vers le webhook global (sans effet s'il est vide). */
    public void productionFailed(Production production) {
        String webhook = webhookGlobal();
        if (webhook == null) {
            return;
        }
        historiqueProduction(payloadProduction(production, production.getStatus(), clock.now()));
    }

    /** Notification historique d'une production (webhook global, champ {@code text} ajouté). */
    void historiqueProduction(AlertPayload p) {
        String webhook = webhookGlobal();
        if (webhook != null) {
            envoyerHistorique(webhook, p, "[ORDONNANCEUR] " + p.message());
        }
    }

    /**
     * Agent d'exécution hors ligne alors que des runs l'attendent (webhook global, sans effet s'il est vide). Le corps
     * ne contient ni jeton ni empreinte : seulement le nom de l'agent et des comptes.
     */
    public void agentHorsLigne(String nom, long runsEnCours, long runsEnAttente, Instant depuis) {
        String webhook = webhookGlobal();
        if (webhook == null) {
            return;
        }
        String message = "Agent « " + nom + " » hors ligne depuis " + depuis + " : " + runsEnCours
                + " run(s) en cours et " + runsEnAttente + " en attente de son retour";
        AlertPayload p = new AlertPayload("agent " + nom, 0L, 0L, "AGENT_HORS_LIGNE", message, clock.now());
        envoyerHistorique(webhook, p, "[ORDONNANCEUR] " + message);
    }

    /** Webhook global, ou {@code null} s'il n'est pas configuré. */
    String webhookGlobal() {
        String webhook = properties.getNotifications().getWebhookUrl();
        return webhook == null || webhook.isBlank() ? null : webhook;
    }

    static String messageEchec(Run run) {
        return "Échec du run " + run.getId() + " (job " + run.getJob().getName()
                + ", code retour " + run.getExitCode() + ")";
    }

    static AlertPayload payloadProduction(Production production, Object statut, Instant date) {
        String message = "Production " + production.getId() + " " + statut
                + " — chaîne " + production.getChain().getName()
                + " (date de production " + production.getDateProduction() + ")";
        return new AlertPayload(production.getChain().getName(), production.getId(), 0L,
                String.valueOf(statut), message, date);
    }

    private void envoyerHistorique(String webhook, AlertPayload p, String texte) {
        try {
            Map<String, Object> corps = new LinkedHashMap<>();
            corps.put("text", texte);
            corps.putAll(champs(p));
            String json = MAPPER.writeValueAsString(corps);
            soumettre(() -> livrer(webhook, json, p.message()));
        } catch (Exception e) {
            log.warn("Notification webhook non envoyée : {}", e.getClass().getSimpleName());
        }
    }

    private static Map<String, Object> champs(AlertPayload p) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("chaine", p.chaine());
        m.put("production", p.production());
        m.put("run", p.run());
        m.put("etat", p.etat());
        m.put("message", p.message());
        m.put("date", p.date() == null ? null : p.date().toString());
        return m;
    }

    /** Exécute une tâche sur l'exécuteur des notifications ; file pleine = tâche abandonnée (avertissement). */
    void soumettre(Runnable tache) {
        enCours.incrementAndGet();
        try {
            executor.execute(() -> {
                try {
                    tache.run();
                } catch (Exception e) {
                    log.warn("Tâche de notification en échec : {}", e.getClass().getSimpleName());
                } finally {
                    enCours.decrementAndGet();
                }
            });
        } catch (RejectedExecutionException e) {
            enCours.decrementAndGet();
            log.warn("File des notifications pleine ({} messages) : notification abandonnée", properties.getNotifications().getFile());
        }
    }

    /** Envoi synchrone avec tentatives (exécuté sur l'exécuteur des notifications). */
    private void livrer(String url, String corps, String sujet) {
        URI uri;
        try {
            uri = URI.create(url);
            if (uri.getScheme() == null || uri.getHost() == null) {
                throw new IllegalArgumentException();
            }
        } catch (RuntimeException e) {
            log.warn("Notification webhook non envoyée : URL invalide");
            return;
        }
        String cible = cible(uri);
        long timeoutMs = properties.getNotifications().getTimeoutMs();
        long pause = properties.getNotifications().getRetryPauseMs();
        for (int tentative = 1; tentative <= properties.getNotifications().getTentatives(); tentative++) {
            String erreur;
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(uri)
                        .timeout(Duration.ofMillis(timeoutMs))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(corps))
                        .build();
                int code = client.send(request, HttpResponse.BodyHandlers.discarding()).statusCode();
                if (code >= 200 && code < 300) {
                    log.info("Notification webhook envoyée vers {} : {}", cible, sujet);
                    return;
                }
                erreur = "HTTP " + code;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                erreur = e.getClass().getSimpleName();
            }
            log.warn("Échec de la notification webhook vers {} (tentative {}/{}) : {}",
                    cible, tentative, properties.getNotifications().getTentatives(), erreur);
            if (tentative < properties.getNotifications().getTentatives() && pause > 0) {
                try {
                    Thread.sleep(pause);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                pause *= 2;
            }
        }
    }

    /** Forme journalisable d'une URL : schéma, hôte et port seulement (ni identifiants, ni chemin, ni requête). */
    static String cible(URI uri) {
        return uri.getScheme() + "://" + uri.getHost() + (uri.getPort() >= 0 ? ":" + uri.getPort() : "");
    }

    /**
     * Attend que toutes les notifications en file ou en cours soient traitées (outil de test et d'arrêt).
     * Renvoie {@code false} si le délai expire avant.
     */
    public boolean attendreFileVide(Duration delai) {
        long limite = System.nanoTime() + delai.toNanos();
        while (System.nanoTime() < limite) {
            if (enCours.get() == 0) {
                return true;
            }
            try {
                Thread.sleep(10);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return false;
    }
}
