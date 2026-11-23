package com.homelab.app.execution;

/** Demande d'archivage lue dans le flux {@code app0000:archive} : identifiant de l'entrée (pour l'acquitter) et production. */
public record DemandeArchivage(String id, long productionId) {
}
