package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.agent.AuthentificationSupervision;
import com.homelab.app.agent.SupervisionNonAuthentifie;
import com.homelab.app.agent.SupervisionOrdre;
import com.homelab.app.agent.SupervisionOrdre.OrdreVue;
import com.homelab.app.agent.SupervisionOrdre.RapportSupervision;
import com.homelab.app.domain.AgentPaquet;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestAttribute;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.StreamingResponseBody;

/**
 * API du superviseur d'un agent (ordre, paquet, rapport). Authentifiée par le jeton de l'agent
 * ({@link AuthentificationSupervision}) : l'identité vient de l'attribut de requête, jamais d'un paramètre. Pas de
 * droits OIDC (routes ouvertes dans {@code SecurityConfig}).
 */
@Tag(name = "Agents — superviseur", description = "Routes appelées par le superviseur d'un agent (authentification par le jeton de l'agent)")
@RestController
@RequestMapping("/api/v1/agents/supervision")
public class SupervisionAgentController {

    private final SupervisionOrdre ordres;

    public SupervisionAgentController(SupervisionOrdre ordres) {
        this.ordres = ordres;
    }

    /** Agent supprimé en cours de requête : même réponse qu'un jeton inconnu (401, aucun corps). */
    @ExceptionHandler(SupervisionNonAuthentifie.class)
    public ResponseEntity<Void> nonAuthentifie() {
        return ResponseEntity.status(401).header(HttpHeaders.WWW_AUTHENTICATE, "Bearer").build();
    }

    @GetMapping("/ordre")
    public OrdreVue ordre(@RequestAttribute(AuthentificationSupervision.ATTRIBUT_AGENT_ID) Long agentId,
                          @RequestParam(value = "version", required = false) String version) {
        return ordres.interroger(agentId, version);
    }

    /** Uniquement le paquet de la version cible de l'agent du jeton ; 404 sinon. Contenu en flux. */
    @GetMapping("/paquets/{version}")
    public ResponseEntity<StreamingResponseBody> paquet(
            @RequestAttribute(AuthentificationSupervision.ATTRIBUT_AGENT_ID) Long agentId,
            @PathVariable String version) {
        AgentPaquet p = ordres.paquetDeLaCible(agentId, version);
        StreamingResponseBody corps = sortie -> ordres.ecrirePaquet(p.getVersion(), sortie);
        return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/java-archive"))
                .contentLength(p.getTaille()).header("X-Sha256", p.getSha256()).body(corps);
    }

    @PostMapping("/rapport")
    public ResponseEntity<Void> rapport(@RequestAttribute(AuthentificationSupervision.ATTRIBUT_AGENT_ID) Long agentId,
                                        @RequestBody RapportSupervision rapport) {
        ordres.rapporter(agentId, rapport);
        return ResponseEntity.noContent().build();
    }
}
