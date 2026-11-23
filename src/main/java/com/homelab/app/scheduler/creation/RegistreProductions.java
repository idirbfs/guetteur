package com.homelab.app.scheduler.creation;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Production;

import java.time.Instant;
import java.time.LocalDate;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Registre des productions : lectures d'existence et création d'une production avec ses runs.
 * {@code TriggerScheduler} garde les règles (verrou de la chaîne, date de production, cycles, idempotence,
 * graphe des successeurs) ; le registre ne fait que lire et écrire.
 */
public interface RegistreProductions {

    /** Plus grande occurrence existante pour (chaîne, date), vide s'il n'y en a pas. */
    OptionalInt derniereOccurrence(long chaineId, LocalDate date);

    /**
     * Dernière production (plus grande occurrence) pour (chaîne, date). Sert au cas idempotent non cyclique, où
     * l'appelant (lancement manuel, webhook) reçoit la production existante.
     */
    Optional<Production> derniere(long chaineId, LocalDate date);

    /** Production par identifiant (rejeu idempotent d'un webhook) ; vide si elle n'existe nulle part. */
    Optional<Production> parId(long productionId);

    /** Vrai si la chaîne a une production PENDING ou RUNNING. */
    boolean chaineActive(long chaineId);

    /** Vrai si la production (chaîne, date, occurrence) existe déjà. */
    boolean existe(long chaineId, LocalDate date, int occurrence);

    /**
     * Crée la production et ses runs (une par étape active, sauts prévus consommés si occurrence 0) ;
     * renvoie la production créée.
     */
    Production creer(Chain chaine, LocalDate date, int occurrence, Instant creneau, Instant maintenant);
}
