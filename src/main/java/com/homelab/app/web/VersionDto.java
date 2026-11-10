package com.homelab.app.web;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;

/**
 * Contrat des routes {@code /chains/{id}/versions} : liste, lecture, comparaison et retour arrière.
 * Aucune valeur de secret ni URL de webhook n'y figure jamais ; le {@code taskPayload} des jobs est masqué
 * ({@code "***"}) pour qui n'a pas le droit d'écriture sur l'application ({@code payloadsMasked}).
 */
public final class VersionDto {

    private VersionDto() {
    }

    /** Valeur qui remplace un {@code taskPayload} masqué. */
    public static final String MASQUE = "***";

    /** Natures d'une version : publication de l'éditeur ou retour arrière. */
    public static final String PUBLICATION = "PUBLISH";
    public static final String RETOUR_ARRIERE = "RESTORE";

    /**
     * Version dans une liste : sans contenu. {@code changes} = les premiers libellés lisibles des changements
     * (issus de l'audit), {@code changeCount} = leur nombre total. {@code restoredFrom} = numéro de la version
     * rétablie (nul pour une publication). {@code current} = c'est la version courante de la chaîne.
     */
    public record Resume(long numero, Instant createdAt, String who, String comment, String status, String kind,
                         Long restoredFrom, boolean current, int changeCount, List<String> changes) {
    }

    /** Page de versions, plus récente d'abord ; {@code currentVersion} = version courante de la chaîne. */
    public record PageDeVersions(List<Resume> items, int page, int size, long total, long currentVersion) {
    }

    /** Une version : métadonnées (libellés complets) et instantané ({@code ChainSnapshotService}). */
    public record Detail(long numero, Instant createdAt, String who, String comment, String status, String kind,
                         Long restoredFrom, boolean current, int changeCount, List<String> changes,
                         boolean payloadsMasked, JsonNode snapshot) {
    }

    /** Un champ qui diffère : valeur dans la version {@code from} puis dans {@code to} (nulle si absente). */
    public record Champ(String field, JsonNode from, JsonNode to) {
    }

    /** Élément présent des deux côtés mais modifié : clé d'appariement, libellé lisible et champs changés. */
    public record Modification(String key, String label, List<Champ> changes) {
    }

    /** Différences d'une liste d'éléments : ajoutés (dans {@code to}), retirés (dans {@code from}), modifiés. */
    public record Section(List<JsonNode> added, List<JsonNode> removed, List<Modification> modified) {

        public boolean vide() {
            return added.isEmpty() && removed.isEmpty() && modified.isEmpty();
        }
    }

    /** Règle d'alerte : {@code from} / {@code to} nuls = pas de règle ; {@code changes} = champs qui diffèrent. */
    public record Alerte(boolean changed, JsonNode from, JsonNode to, List<Champ> changes) {
    }

    /** Champs de la chaîne elle-même (nom) qui diffèrent. */
    public record Chaine(List<Champ> changes) {
    }

    /**
     * Comparaison de deux versions. {@code unavailable} : sections absentes d'un des deux instantanés (ancien
     * format) et donc non comparées.
     */
    public record Comparaison(long from, long to, boolean identical, boolean payloadsMasked,
                              List<String> unavailable, Chaine chain, Section steps, Section jobs,
                              Section dependencies, Section triggers, Section variables, Alerte alertRule) {
    }

    /**
     * Corps du retour arrière. {@code version} = version courante de la chaîne lue par l'appelant (verrou
     * optimiste, obligatoire) ; {@code comment} facultatif ; {@code sharedJobs} = que faire d'un job partagé avec
     * une autre chaîne dont les champs ont changé depuis la version : {@code REFUSE} (défaut), {@code MODIFY}
     * ou {@code DUPLICATE} ; {@code secretValues} = valeurs (par nom) des variables secrètes qui n'existent
     * plus et que l'instantané ne peut pas fournir.
     */
    public record RestoreRequest(Long version, String comment, String sharedJobs, Map<String, String> secretValues) {
    }

    /** Réponse du retour arrière : nouvelle version, version rétablie, avertissements non bloquants. */
    public record RestoreResult(long version, long restoredFrom, List<String> warnings) {
    }
}
