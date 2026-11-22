package com.homelab.app.tempsreel;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.homelab.app.scheduler.LeaseService;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.List;
import java.util.function.Consumer;

/**
 * Fan-out des indices temps réel entre répliques par Redis Pub/Sub (#152), à la place de l'écriture dans
 * {@code realtime_event} (6,7 écritures PostgreSQL par run terminé au test de charge du 21/11/2026). Actif seulement si
 * {@code scheduler.realtime.relais=redis}.
 *
 * <p>Un lot d'indices = un message JSON {@code {"o": origine, "e": [indices]}} sur un canal unique. La réplique qui
 * publie ignore ses propres messages (déjà diffusés localement) ; l'origine est l'identifiant d'instance du lease, comme
 * dans l'outbox. Mêmes champs qu'une ligne de l'outbox, jamais de donnée métier ni de secret. Si la publication échoue,
 * {@link #publier} rend faux et l'appelant écrit le lot dans l'outbox (dont la lecture reste active) : rien n'est perdu
 * par une coupure de Redis, au pire on retrouve le coût d'avant.
 */
@Component
@ConditionalOnProperty(name = "scheduler.realtime.relais", havingValue = "redis")
public class RelaisRedis {

    private static final Logger log = LoggerFactory.getLogger(RelaisRedis.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final CanalRepliques canal;
    private final String instance;
    private final Consumer<EvenementTempsReel> diffusionLocale;
    private final TempsReelMetrics metrics;

    @Autowired
    RelaisRedis(CanalRepliques canal, LeaseService lease, ConcentrateurSessions concentrateur, TempsReelMetrics metrics,
                org.springframework.beans.factory.ObjectProvider<Abonnes> abonnes) {
        this(canal, lease.instanceId(), e -> {
            concentrateur.diffuser(e);
            Abonnes a = abonnes.getIfAvailable();
            if (a != null) {
                a.notifier(e); // réveil de la remise des agents : dépose seulement un travail
            }
        }, metrics);
    }

    RelaisRedis(CanalRepliques canal, String instance, Consumer<EvenementTempsReel> diffusionLocale, TempsReelMetrics metrics) {
        this.canal = canal;
        this.instance = instance;
        this.diffusionLocale = diffusionLocale;
        this.metrics = metrics;
    }

    /**
     * Abonnement au canal une fois l'application prête (#172), jamais pendant la création du contexte : un indice reçu de
     * l'autre réplique est traité sur le fil du client Redis, qui créait alors des beans (remise des agents, livraison des
     * mises à jour du superviseur) en même temps que le fil principal, et le démarrage échouait
     * ({@code BeanCurrentlyInCreationException}). Les indices publiés avant l'abonnement sont perdus : ce ne sont que des
     * indices, le client relit en REST à sa connexion.
     */
    @org.springframework.context.event.EventListener(org.springframework.boot.context.event.ApplicationReadyEvent.class)
    void demarrer() {
        canal.abonner(this::recevoir);
    }

    @PreDestroy
    void arreter() {
        canal.fermer();
    }

    /** Publie un lot pour les autres répliques ; faux si le lot doit partir par l'outbox. Ne lève jamais. */
    public boolean publier(List<EvenementTempsReel> evenements) {
        if (evenements.isEmpty()) {
            return true;
        }
        if (!canal.connecte()) {
            metrics.relais("repli", evenements.size());
            return false;
        }
        String message;
        try {
            message = JSON.writeValueAsString(lot(evenements));
        } catch (Exception e) {
            metrics.relais("repli", evenements.size());
            return false;
        }
        boolean ok = canal.publier(message);
        metrics.relais(ok ? "redis" : "repli", evenements.size());
        return ok;
    }

    private ObjectNode lot(List<EvenementTempsReel> evenements) {
        ObjectNode racine = JSON.createObjectNode();
        racine.put("o", instance);
        ArrayNode e = racine.putArray("e");
        for (EvenementTempsReel ev : evenements) {
            ObjectNode n = e.addObject();
            n.put("t", ev.type().name());
            if (ev.chainId() != null) n.put("c", ev.chainId());
            if (ev.productionId() != null) n.put("p", ev.productionId());
            if (ev.runId() != null) n.put("r", ev.runId());
            if (ev.statut() != null) n.put("s", ev.statut());
            if (ev.ts() != null) n.put("ts", ev.ts().toString());
            if (ev.agentId() != null) n.put("a", ev.agentId());
            if (ev.codeEnvironnement() != null) n.put("env", ev.codeEnvironnement());
        }
        return racine;
    }

    /** Message reçu du canal : diffusé aux clients de cette réplique s'il vient d'une autre. Ne lève jamais. */
    void recevoir(String message) {
        JsonNode racine;
        try {
            racine = JSON.readTree(message);
        } catch (Exception e) {
            log.warn("Message du relais temps réel illisible, ignoré");
            return;
        }
        if (racine == null || instance.equals(racine.path("o").asText(null))) {
            return;
        }
        for (JsonNode n : racine.path("e")) {
            EvenementTempsReel.Type type = RelaisOutbox.type(n.path("t").asText(null));
            if (type == null) {
                continue; // type d'une version plus récente : ignoré, jamais bloquant (comme l'outbox)
            }
            try {
                EvenementTempsReel ev = new EvenementTempsReel(type, entier(n, "c"), entier(n, "p"), entier(n, "r"),
                        n.hasNonNull("s") ? n.get("s").asText() : null,
                        n.hasNonNull("ts") ? Instant.parse(n.get("ts").asText()) : null,
                        entier(n, "a"), n.hasNonNull("env") ? n.get("env").asText() : null);
                diffusionLocale.accept(ev);
            } catch (RuntimeException e) {
                log.warn("Indice du relais temps réel ignoré ({})", e.getClass().getSimpleName());
            }
        }
    }

    private static Long entier(JsonNode n, String champ) {
        return n.hasNonNull(champ) ? n.get(champ).asLong() : null;
    }
}
