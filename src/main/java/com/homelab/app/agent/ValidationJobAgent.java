package com.homelab.app.agent;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.AgentRepository;
import org.springframework.stereotype.Component;

/**
 * Règles de définition d'un job lié à un agent d'exécution distant, partagées par l'écran hérité des jobs
 * ({@code JobController}, HTTP 400) et par la publication de conception ({@code ChainDesignValidator}, problèmes
 * {@code {ref, field, message}}) :
 * <ul>
 *   <li>type {@code AGENT} : {@code agentId} obligatoire et existant ; payload JSON
 *       {@code {"script": "/chemin/absolu", "args": ["…"]}} ({@code args} facultatif, chaînes seulement) ;</li>
 *   <li>autre type : {@code agentId} doit être absent.</li>
 * </ul>
 * Les méthodes renvoient le message du problème (en français), ou {@code null} si tout est valide. Le script est
 * un chemin absolu au sens de l'agent (système Unix) : il commence par {@code /}.
 */
@Component
public class ValidationJobAgent {

    private final AgentRepository agents;
    private final ObjectMapper json;

    public ValidationJobAgent(AgentRepository agents, ObjectMapper json) {
        this.agents = agents;
        this.json = json;
    }

    /** Premier problème (agent, puis payload) ; {@code null} si le job est valide. */
    public String probleme(JobType type, String taskPayload, Long agentId) {
        String agent = problemeAgent(type, agentId);
        return agent != null ? agent : problemePayload(type, taskPayload);
    }

    /** Problème sur le choix de l'agent ; {@code null} si valide. */
    public String problemeAgent(JobType type, Long agentId) {
        if (type == JobType.AGENT) {
            if (agentId == null) {
                return "Un job de type AGENT doit désigner un agent d'exécution (agentId)";
            }
            if (!agents.existsById(agentId)) {
                return "Agent introuvable : " + agentId;
            }
            return null;
        }
        if (agentId != null) {
            return "Seul un job de type AGENT peut désigner un agent (agentId doit être absent pour un job "
                    + (type == null ? "sans type" : type) + ")";
        }
        return null;
    }

    /** Problème sur le payload ; {@code null} si valide (et toujours pour un job qui n'est pas de type AGENT). */
    public String problemePayload(JobType type, String taskPayload) {
        if (type != JobType.AGENT) {
            return null;
        }
        String attendu = " : {\"script\": \"/chemin/absolu\", \"args\": [\"…\"]}";
        if (taskPayload == null || taskPayload.isBlank()) {
            return "Le payload d'un job AGENT est obligatoire" + attendu;
        }
        JsonNode racine;
        try {
            racine = json.readTree(taskPayload);
        } catch (JsonProcessingException e) {
            return "Le payload d'un job AGENT doit être un JSON valide" + attendu;
        }
        if (racine == null || !racine.isObject()) {
            return "Le payload d'un job AGENT doit être un objet JSON" + attendu;
        }
        JsonNode script = racine.get("script");
        if (script == null || !script.isTextual() || script.asText().isBlank()) {
            return "Le payload d'un job AGENT doit contenir un « script » (chemin absolu non vide)" + attendu;
        }
        if (!script.asText().startsWith("/") || script.asText().length() < 2) {
            return "Le « script » d'un job AGENT doit être un chemin absolu (commençant par /)";
        }
        JsonNode args = racine.get("args");
        if (args != null && !args.isNull()) {
            if (!args.isArray()) {
                return "Les « args » d'un job AGENT doivent être un tableau de chaînes";
            }
            for (JsonNode arg : args) {
                if (!arg.isTextual()) {
                    return "Les « args » d'un job AGENT doivent être un tableau de chaînes";
                }
            }
        }
        return null;
    }
}
