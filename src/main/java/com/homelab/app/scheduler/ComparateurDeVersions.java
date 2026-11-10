package com.homelab.app.scheduler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.homelab.app.web.VersionDto.Alerte;
import com.homelab.app.web.VersionDto.Champ;
import com.homelab.app.web.VersionDto.Chaine;
import com.homelab.app.web.VersionDto.Comparaison;
import com.homelab.app.web.VersionDto.Modification;
import com.homelab.app.web.VersionDto.Section;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import static com.homelab.app.web.VersionDto.MASQUE;

/**
 * Différences structurées entre deux instantanés ({@link ChainSnapshotService}), sans accès à la base : étapes,
 * jobs et déclencheurs appariés par {@code id}, liens par (prérequis, étape), variables par nom, règle d'alerte
 * et nom de la chaîne. Les sections absentes d'un des deux instantanés (ancien format) ne sont pas comparées
 * ({@code unavailable}). Les différences sont calculées sur les valeurs réelles ; avec {@code masquer}, le
 * {@code taskPayload} des jobs est remplacé par {@code "***"} dans ce qui est renvoyé (le fait qu'il ait changé
 * reste visible). L'ordre des étapes n'est pas comparé.
 */
final class ComparateurDeVersions {

    private static final JsonNodeFactory NODES = JsonNodeFactory.instance;
    private static final List<String> SECTIONS_FACULTATIVES = List.of("triggers", "variables", "alertRule");

    private ComparateurDeVersions() {
    }

    static Comparaison comparer(long from, long to, JsonNode a, JsonNode b, boolean masquer) {
        List<String> indisponibles = SECTIONS_FACULTATIVES.stream()
                .filter(s -> !a.has(s) || !b.has(s)).toList();
        Map<String, String> nomsA = nomsDesEtapes(a);
        Map<String, String> nomsB = nomsDesEtapes(b);
        UnaryOperator<ObjectNode> sans = UnaryOperator.identity();
        UnaryOperator<Champ> champSans = UnaryOperator.identity();

        Chaine chaine = new Chaine(differences(a.path("chain"), b.path("chain"), Set.of("id")));
        Section etapes = section(a.path("steps"), b.path("steps"), n -> n.path("id").asText(),
                n -> n.path("name").asText(), Set.of("id"), sans, sans, champSans);
        UnaryOperator<ObjectNode> masquerJob = n -> masquer ? masquerLePayload(n) : n;
        Section jobs = section(a.path("jobs"), b.path("jobs"), n -> n.path("id").asText(),
                n -> n.path("name").asText(), Set.of("id"), masquerJob, masquerJob,
                c -> masquer && c.field().equals("taskPayload") ? new Champ(c.field(), masquerValeur(c.from()),
                        masquerValeur(c.to())) : c);
        Section liens = section(a.path("dependencies"), b.path("dependencies"),
                n -> n.path("dependsOnStepId").asText() + ">" + n.path("stepId").asText(),
                n -> nomsB.getOrDefault(n.path("dependsOnStepId").asText(), n.path("dependsOnStepId").asText())
                        + " → " + nomsB.getOrDefault(n.path("stepId").asText(), n.path("stepId").asText()),
                Set.of("stepId", "dependsOnStepId"), n -> avecNoms(n, nomsB), n -> avecNoms(n, nomsA), champSans);
        Section declencheurs = indisponibles.contains("triggers") ? vide()
                : section(a.path("triggers"), b.path("triggers"), n -> n.path("id").asText(),
                n -> "#" + n.path("id").asText() + " " + n.path("scheduleType").asText(), Set.of("id"), sans, sans,
                champSans);
        Section variables = indisponibles.contains("variables") ? vide()
                : section(a.path("variables"), b.path("variables"), n -> n.path("name").asText(),
                n -> n.path("name").asText(), Set.of("id"), sans, sans, champSans);
        Alerte alerte = indisponibles.contains("alertRule") ? new Alerte(false, null, null, List.of())
                : alerte(a.path("alertRule"), b.path("alertRule"));

        boolean identique = chaine.changes().isEmpty() && etapes.vide() && jobs.vide() && liens.vide()
                && declencheurs.vide() && variables.vide() && !alerte.changed();
        return new Comparaison(from, to, identique, masquer, indisponibles, chaine, etapes, jobs, liens,
                declencheurs, variables, alerte);
    }

    // ---- Sections ----

    private static Section vide() {
        return new Section(List.of(), List.of(), List.of());
    }

    /**
     * Apparie les éléments par clé : ajoutés (côté {@code to}, dans son ordre), retirés (côté {@code from}),
     * modifiés (libellé du côté {@code to}). {@code ignores} = champs d'identité, jamais listés comme changés.
     */
    private static Section section(JsonNode a, JsonNode b, Function<JsonNode, String> cle,
                                   Function<JsonNode, String> libelle, Set<String> ignores,
                                   UnaryOperator<ObjectNode> pourAjoute, UnaryOperator<ObjectNode> pourRetire,
                                   UnaryOperator<Champ> pourChamp) {
        Map<String, JsonNode> avant = indexer(a, cle);
        Map<String, JsonNode> apres = indexer(b, cle);
        List<JsonNode> ajoutes = new ArrayList<>();
        List<JsonNode> retires = new ArrayList<>();
        List<Modification> modifies = new ArrayList<>();
        apres.forEach((k, n) -> {
            JsonNode ancien = avant.get(k);
            if (ancien == null) {
                ajoutes.add(pourAjoute.apply(copie(n)));
                return;
            }
            List<Champ> champs = differences(ancien, n, ignores).stream().map(pourChamp).toList();
            if (!champs.isEmpty()) {
                modifies.add(new Modification(k, libelle.apply(n), champs));
            }
        });
        avant.forEach((k, n) -> {
            if (!apres.containsKey(k)) {
                retires.add(pourRetire.apply(copie(n)));
            }
        });
        return new Section(ajoutes, retires, modifies);
    }

    private static Map<String, JsonNode> indexer(JsonNode tableau, Function<JsonNode, String> cle) {
        Map<String, JsonNode> index = new LinkedHashMap<>();
        tableau.forEach(n -> index.put(cle.apply(n), n));
        return index;
    }

    /** Champs qui diffèrent entre deux objets, dans l'ordre de leur apparition (absent = nul). */
    private static List<Champ> differences(JsonNode a, JsonNode b, Set<String> ignores) {
        Set<String> noms = new LinkedHashSet<>();
        a.fieldNames().forEachRemaining(noms::add);
        b.fieldNames().forEachRemaining(noms::add);
        List<Champ> champs = new ArrayList<>();
        for (String nom : noms) {
            if (ignores.contains(nom)) {
                continue;
            }
            JsonNode va = a.get(nom);
            JsonNode vb = b.get(nom);
            if (!egal(va, vb)) {
                champs.add(new Champ(nom, va, vb));
            }
        }
        return champs;
    }

    private static Alerte alerte(JsonNode a, JsonNode b) {
        JsonNode de = a == null || a.isNull() || a.isMissingNode() ? null : a;
        JsonNode vers = b == null || b.isNull() || b.isMissingNode() ? null : b;
        boolean change = !egal(de, vers);
        List<Champ> champs = change
                ? differences(de == null ? NODES.objectNode() : de, vers == null ? NODES.objectNode() : vers, Set.of())
                : List.of();
        return new Alerte(change, de, vers, champs);
    }

    // ---- Outils ----

    /** Égalité JSON, les nombres comparés par valeur (entier ou décimal) ; absent et nul sont égaux. */
    private static boolean egal(JsonNode x, JsonNode y) {
        boolean xNul = x == null || x.isNull() || x.isMissingNode();
        boolean yNul = y == null || y.isNull() || y.isMissingNode();
        if (xNul || yNul) {
            return xNul && yNul;
        }
        if (x.isNumber() && y.isNumber()) {
            return x.decimalValue().compareTo(y.decimalValue()) == 0;
        }
        return x.equals(y);
    }

    private static ObjectNode copie(JsonNode n) {
        return (ObjectNode) n.deepCopy();
    }

    private static Map<String, String> nomsDesEtapes(JsonNode instantane) {
        Map<String, String> noms = new HashMap<>();
        instantane.path("steps").forEach(s -> noms.put(s.path("id").asText(), s.path("name").asText()));
        return noms;
    }

    /** Lien enrichi du nom de ses deux étapes (l'interface n'a pas à les rechercher). */
    private static ObjectNode avecNoms(ObjectNode lien, Map<String, String> noms) {
        ObjectNode enrichi = NODES.objectNode();
        enrichi.set("stepId", lien.get("stepId"));
        enrichi.put("stepName", noms.get(lien.path("stepId").asText()));
        enrichi.set("dependsOnStepId", lien.get("dependsOnStepId"));
        enrichi.put("dependsOnStepName", noms.get(lien.path("dependsOnStepId").asText()));
        enrichi.set("condition", lien.get("condition"));
        return enrichi;
    }

    private static ObjectNode masquerLePayload(ObjectNode job) {
        if (job.hasNonNull("taskPayload") && !job.get("taskPayload").asText().isEmpty()) {
            job.put("taskPayload", MASQUE);
        }
        return job;
    }

    private static JsonNode masquerValeur(JsonNode valeur) {
        return valeur != null && !valeur.isNull() && !valeur.asText().isEmpty() ? NODES.textNode(MASQUE) : valeur;
    }
}
