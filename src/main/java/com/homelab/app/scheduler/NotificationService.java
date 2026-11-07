package com.homelab.app.scheduler;

import com.homelab.app.domain.Production;
import com.homelab.app.domain.Run;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Notification des échecs vers un webhook (au format JSON).
 * Configuré via scheduler.notifications.webhook-url (vide = désactivé).
 */
@Service
public class NotificationService {

    private static final Logger log = LoggerFactory.getLogger(NotificationService.class);

    private final SchedulerProperties properties;

    public NotificationService(SchedulerProperties properties) {
        this.properties = properties;
    }

    public void runFailed(Run run) {
        String webhook = properties.getNotifications().getWebhookUrl();
        if (webhook == null || webhook.isBlank()) {
            return;
        }
        String subject = "Run " + run.getId() + " en échec (production " + run.getProduction().getId() + ")";
        String details = "{\"text\":\"[ORDONNANCEUR] Échec : " + jsonEscape(subject)
                + " — job " + jsonEscape(run.getJob().getName())
                + " (exit " + run.getExitCode() + ")\"}";
        send(webhook, subject, details);
    }

    public void productionFailed(Production production) {
        String webhook = properties.getNotifications().getWebhookUrl();
        if (webhook == null || webhook.isBlank()) {
            return;
        }
        String subject = "Production " + production.getId() + " " + production.getStatus()
                + " — chaîne " + production.getChain().getName()
                + " (date de production " + production.getDateProduction() + ")";
        send(webhook, subject, "{}");
    }

    private void send(String url, String subject, String body) {
        Thread.ofVirtual().name("notify").start(() -> {
            try {
                HttpRequest request = HttpRequest.newBuilder()
                        .uri(URI.create(url))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build();
                HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.discarding());
                log.info("Notification webhook envoyée : {}", subject);
            } catch (Exception e) {
                log.warn("Échec de la notification webhook : {}", e.getMessage());
            }
        });
    }

    private static String jsonEscape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n");
    }
}
