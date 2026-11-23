package com.homelab.app.tempsreel;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.List;

/** Réglages du canal temps réel (préfixe {@code scheduler.realtime}). Voir docs/superpowers/specs/2026-11-09-temps-reel-design.md. */
@ConfigurationProperties(prefix = "scheduler.realtime")
public class TempsReelProperties {

    /** Désactive tout le canal (point d'entrée WebSocket absent, plus aucun événement émis). */
    private boolean enabled = true;

    /** Origines autorisées pour la poignée de main (motifs Spring ; {@code *} = toutes). */
    private List<String> allowedOrigins = List.of("*");

    /** Nombre maximal de sessions simultanées sur une réplique (au-delà : 503 à la poignée de main). */
    private int maxSessions = 500;

    /** Trames en attente par session ; file pleine = client trop lent, déconnecté. */
    private int sessionQueueSize = 1024;

    /** Délai maximal d'un envoi vers un client (ms) ; au-delà la session est fermée. */
    private long sendTimeoutMs = 5000;

    /** Intervalle des Ping WebSocket du serveur (ms) ; une session muette depuis 3 intervalles est fermée. */
    private long heartbeatMs = 25000;

    /** Événements en attente de diffusion ; file pleine = événement perdu (métrique), jamais d'attente de l'appelant. */
    private int publishQueueSize = 10000;

    /** Écrit les événements dans l'outbox pour les autres répliques (inutile avec une seule réplique). */
    private boolean outboxEnabled = true;

    /** Période de lecture de l'outbox (ms) ; borne la latence vers un navigateur connecté à l'autre réplique. */
    private long outboxPollMs = 500;

    /** Durée de conservation des lignes de l'outbox (ms) avant purge. */
    private long outboxRetentionMs = 300000;

    /** Durée de vie du cache chaîne vers code d'application (ms) utilisé par le filtre ACL. */
    private long chainCacheTtlMs = 30000;

    /** Période (ms) d'annonce des instances du serveur aux clients ({@code INSTANCE_UPDATED}). */
    private long instancesMs = 1000;

    /** Période (ms) d'annonce groupée des changements de runs ({@code RUNS_UPDATED}). */
    private long runsMs = 2000;

    public long getInstancesMs() {
        return instancesMs;
    }

    public void setInstancesMs(long instancesMs) {
        this.instancesMs = instancesMs;
    }

    public long getRunsMs() {
        return runsMs;
    }

    public void setRunsMs(long runsMs) {
        this.runsMs = runsMs;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public List<String> getAllowedOrigins() {
        return allowedOrigins;
    }

    public void setAllowedOrigins(List<String> allowedOrigins) {
        this.allowedOrigins = allowedOrigins;
    }

    public int getMaxSessions() {
        return maxSessions;
    }

    public void setMaxSessions(int maxSessions) {
        this.maxSessions = maxSessions;
    }

    public int getSessionQueueSize() {
        return sessionQueueSize;
    }

    public void setSessionQueueSize(int sessionQueueSize) {
        this.sessionQueueSize = sessionQueueSize;
    }

    public long getSendTimeoutMs() {
        return sendTimeoutMs;
    }

    public void setSendTimeoutMs(long sendTimeoutMs) {
        this.sendTimeoutMs = sendTimeoutMs;
    }

    public long getHeartbeatMs() {
        return heartbeatMs;
    }

    public void setHeartbeatMs(long heartbeatMs) {
        this.heartbeatMs = heartbeatMs;
    }

    public int getPublishQueueSize() {
        return publishQueueSize;
    }

    public void setPublishQueueSize(int publishQueueSize) {
        this.publishQueueSize = publishQueueSize;
    }

    public boolean isOutboxEnabled() {
        return outboxEnabled;
    }

    public void setOutboxEnabled(boolean outboxEnabled) {
        this.outboxEnabled = outboxEnabled;
    }

    public long getOutboxPollMs() {
        return outboxPollMs;
    }

    public void setOutboxPollMs(long outboxPollMs) {
        this.outboxPollMs = outboxPollMs;
    }

    public long getOutboxRetentionMs() {
        return outboxRetentionMs;
    }

    public void setOutboxRetentionMs(long outboxRetentionMs) {
        this.outboxRetentionMs = outboxRetentionMs;
    }

    public long getChainCacheTtlMs() {
        return chainCacheTtlMs;
    }

    public void setChainCacheTtlMs(long chainCacheTtlMs) {
        this.chainCacheTtlMs = chainCacheTtlMs;
    }

    /** Fan-out entre répliques (#152) : {@code base} (outbox {@code realtime_event}) ou {@code redis} (Pub/Sub). */
    private String relais = "base";

    /** Redis du relais : hôte (obligatoire en mode {@code redis}), port, base logique, canal, délai d'une commande. */
    private String redisHote = "";
    private int redisPort = 6379;
    private int redisBase = 0;
    private String redisCanal = "app0000:temps-reel";
    private long redisDelaiMs = 500;

    /** Mot de passe Redis, fourni par variable d'environnement depuis un secret Kubernetes ; jamais dans un fichier. */
    @com.fasterxml.jackson.annotation.JsonIgnore
    private String redisMotDePasse = "";

    public String getRelais() { return relais; }
    public void setRelais(String relais) { this.relais = relais; }
    public String getRedisHote() { return redisHote; }
    public void setRedisHote(String redisHote) { this.redisHote = redisHote; }
    public int getRedisPort() { return redisPort; }
    public void setRedisPort(int redisPort) { this.redisPort = redisPort; }
    public int getRedisBase() { return redisBase; }
    public void setRedisBase(int redisBase) { this.redisBase = redisBase; }
    public String getRedisCanal() { return redisCanal; }
    public void setRedisCanal(String redisCanal) { this.redisCanal = redisCanal; }
    /** Mode moteur redis : période (ms) de lecture du stream des événements et événements lus au plus par lecture. */
    private long fluxMs = 100;
    private int fluxLot = 500;

    public long getFluxMs() { return fluxMs; }
    public void setFluxMs(long fluxMs) { this.fluxMs = Math.max(20, fluxMs); }
    public int getFluxLot() { return fluxLot; }
    public void setFluxLot(int fluxLot) { this.fluxLot = Math.max(1, fluxLot); }
    public long getRedisDelaiMs() { return redisDelaiMs; }
    public void setRedisDelaiMs(long redisDelaiMs) { this.redisDelaiMs = Math.max(50, redisDelaiMs); }
    @com.fasterxml.jackson.annotation.JsonIgnore
    public String getRedisMotDePasse() { return redisMotDePasse; }
    public void setRedisMotDePasse(String redisMotDePasse) { this.redisMotDePasse = redisMotDePasse == null ? "" : redisMotDePasse; }
}
