package com.homelab.app.agent;

import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Décalage d'horloge de chaque agent (spec §7.4) : heure serveur − heure agent, mesuré à la réception de chaque
 * {@code BONJOUR} et de chaque {@code BATTEMENT} horodatés, lissé par la moyenne des {@value #FENETRE} dernières
 * mesures. Sert à ramener à l'heure du serveur les horodatages remontés par l'agent ({@code DEMARRE.ts},
 * {@code FINI.ts}) : un résultat remonté après une coupure de plusieurs heures garde sa vraie durée.
 *
 * <p>En mémoire, par agent et par réplique : la réplique qui reçoit un résultat est celle qui tient la session, donc
 * celle qui a mesuré le BONJOUR de cette session. La latence réseau (quelques millisecondes) est incluse dans la
 * mesure : négligeable devant la précision attendue (durée prévue, dépassement).
 */
@Component
public class DecalageHorloge {

    /** Nombre de mesures retenues par agent (moyenne glissante). */
    static final int FENETRE = 5;

    /** Dernières mesures de chaque agent, en millisecondes (la plus ancienne en tête). */
    private final Map<Long, Deque<Long>> mesures = new ConcurrentHashMap<>();

    /** Enregistre une mesure ({@code tsServeur − tsAgent}) ; ignorée si une des valeurs manque. */
    public void mesurer(Long agentId, Instant tsAgent, Instant tsServeur) {
        if (agentId == null || tsAgent == null || tsServeur == null) {
            return;
        }
        long ecartMs = Duration.between(tsAgent, tsServeur).toMillis();
        Deque<Long> fenetre = mesures.computeIfAbsent(agentId, id -> new ArrayDeque<>(FENETRE));
        synchronized (fenetre) {
            if (fenetre.size() == FENETRE) {
                fenetre.removeFirst();
            }
            fenetre.addLast(ecartMs);
        }
    }

    /** Horodatage de l'agent ramené à l'heure du serveur ; sans mesure (ou {@code tsAgent} nul), rendu tel quel. */
    public Instant corriger(Long agentId, Instant tsAgent) {
        if (agentId == null || tsAgent == null) {
            return tsAgent;
        }
        Deque<Long> fenetre = mesures.get(agentId);
        if (fenetre == null) {
            return tsAgent;
        }
        long somme;
        int n;
        synchronized (fenetre) {
            n = fenetre.size();
            somme = fenetre.stream().mapToLong(Long::longValue).sum();
        }
        return n == 0 ? tsAgent : tsAgent.plusMillis(Math.round((double) somme / n));
    }
}
