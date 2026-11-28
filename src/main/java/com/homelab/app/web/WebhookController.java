package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.scheduler.AppelWebhookRefuse;
import com.homelab.app.scheduler.WebhookService;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Appel d'un déclencheur WEBHOOK. Ouverte sans OIDC (voir {@code SecurityConfig}) : l'authentification est le jeton du
 * déclencheur, en-tête {@code X-Hook-Token} (pas {@code Authorization}, lu comme un JWT quand l'OIDC est activé).
 */
@Tag(name = "Webhooks", description = "Déclenchement par webhook")
@RestController
@RequestMapping("/api/v1/hooks")
public class WebhookController {

    /** Préfixes de la route, ouverts sans OIDC par la configuration de sécurité. */
    public static final String[] CHEMINS = {"/api/v1/hooks/*"};

    private final WebhookService webhooks;

    public WebhookController(WebhookService webhooks) {
        this.webhooks = webhooks;
    }

    @PostMapping("/{id}")
    public ResponseEntity<Map<String, Object>> appeler(
            @PathVariable Long id,
            @RequestHeader(value = "X-Hook-Token", required = false) String jeton,
            @RequestHeader(value = "Idempotency-Key", required = false) String cle,
            @RequestBody(required = false) String corps, HttpServletRequest requete) {
        WebhookService.Appel appel = webhooks.appeler(id, jeton, cle, corps, origine(requete));
        Map<String, Object> reponse = new LinkedHashMap<>();
        reponse.put("productionId", appel.production().getId());
        reponse.put("dateProduction", appel.production().getDateProduction().toString());
        reponse.put("rejoue", !appel.creee());
        return ResponseEntity.status(appel.creee() ? HttpStatus.CREATED : HttpStatus.OK).body(reponse);
    }

    /**
     * Origine de l'appel pour la limite des échecs d'authentification : premier élément de {@code X-Forwarded-For} si
     * un proxy en fournit un (l'ingress), sinon l'adresse distante. Falsifiable sans proxy de confiance : cette limite
     * n'est qu'une hygiène (le jeton, 256 bits aléatoires, n'est pas devinable), jamais la défense.
     */
    private static String origine(HttpServletRequest requete) {
        String transmis = requete.getHeader("X-Forwarded-For");
        if (transmis != null && !transmis.isBlank()) {
            String premier = transmis.split(",")[0].strip();
            if (!premier.isEmpty() && premier.length() <= 64) {
                return premier;
            }
        }
        return requete.getRemoteAddr();
    }

    @ExceptionHandler(AppelWebhookRefuse.class)
    public ResponseEntity<Map<String, String>> refuse(AppelWebhookRefuse e) {
        return ResponseEntity.status(e.statut()).body(Map.of("error", e.getMessage()));
    }
}
