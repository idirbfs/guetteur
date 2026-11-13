package com.homelab.app.scheduler;

/**
 * Un run vient de changer d'état d'une façon qui peut en débloquer d'autres (fin d'exécution, échec définitif, abandon…) :
 * le moteur doit faire avancer les productions tout de suite, sans attendre le prochain tick. Publié par
 * {@link com.homelab.app.scheduler.run.RunStateService} et livré APRÈS le commit de la transition, pour que l'avancement relise l'état à jour.
 *
 * @param runId run concerné (information, le moteur relit tout)
 */
public record AvancementDemande(Long runId) {
}
