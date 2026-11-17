package com.homelab.app.scheduler;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.domain.ProductionVariable;
import com.homelab.app.repository.ProductionVariableRepository;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.scheduler.run.sorties.SortiesShell;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/** Résolution des variables applicables à un run (prédéfinies, application, chaîne). */
@Service
public class VariableService {

    public static final String DATE_PRODUCTION = "DATE_PRODUCTION";
    public static final String CHAINE = "CHAINE";
    public static final String RUN_ID = "RUN_ID";

    /** Noms interdits : variables système sensibles et variables prédéfinies. */
    public static final Set<String> RESERVED = Set.of(
            "PATH", "HOME", "IFS", "USER", "SHELL", "PWD", "LD_PRELOAD", "LD_LIBRARY_PATH",
            DATE_PRODUCTION, CHAINE, RUN_ID, SortiesShell.VARIABLE_FICHIER);

    public static final Pattern NAME_PATTERN = Pattern.compile("[A-Z_][A-Z0-9_]{0,79}");

    /** Valeur renvoyée à la lecture à la place d'un secret ; renvoyée telle quelle, elle vaut « inchangée ». */
    public static final String MASQUE = "***";

    private final VariableRepository repository;
    /** Variables de production (entrées de webhook ou de sous-chaîne, sorties de jobs) ; nul : aucune (tests). */
    private final ProductionVariableRepository productionVariables;

    @Autowired
    public VariableService(VariableRepository repository, ProductionVariableRepository productionVariables) {
        this.repository = repository;
        this.productionVariables = productionVariables;
    }

    public VariableService(VariableRepository repository) {
        this(repository, null);
    }

    /** Source d'une variable de production, pour l'affichage. */
    public record VariableDeProduction(String nom, String valeur, Long runId) {
        public String source() {
            return runId == null ? "ENTREE" : "SORTIE";
        }
    }

    /** Entrées puis sorties (DONE_OK) de la production, dans l'ordre d'enregistrement. */
    @Transactional(readOnly = true)
    public java.util.List<VariableDeProduction> deProduction(Long productionId) {
        java.util.List<VariableDeProduction> liste = new java.util.ArrayList<>();
        if (productionVariables == null || productionId == null) {
            return liste;
        }
        productionVariables.entrees(productionId)
                .forEach(v -> liste.add(new VariableDeProduction(v.getName(), v.getValue(), null)));
        productionVariables.sorties(productionId)
                .forEach(v -> liste.add(new VariableDeProduction(v.getName(), v.getValue(), v.getRunId())));
        return liste;
    }

    /** Variables de production par nom (la sortie la plus récente l'emporte sur l'entrée et sur les sorties plus anciennes). */
    @Transactional(readOnly = true)
    public Map<String, String> variablesDeProduction(Long productionId) {
        Map<String, String> r = new LinkedHashMap<>();
        deProduction(productionId).forEach(v -> r.put(v.nom(), v.valeur()));
        return r;
    }

    /**
     * Enregistre les sorties du run (remplace celles d'un essai précédent). Appelé AVANT la transition DONE_OK : les
     * étapes aval, avancées ensuite, les voient. Valeurs déjà masquées par l'appelant ; bornées ici (50 sorties, 1000 caractères).
     */
    @Transactional
    public void enregistrerSorties(Run run, Map<String, String> sorties) {
        if (productionVariables == null || run.getId() == null) {
            return;
        }
        productionVariables.supprimerDuRun(run.getId());
        if (sorties == null) {
            return;
        }
        int n = 0;
        for (Map.Entry<String, String> e : sorties.entrySet()) {
            if (e.getValue() == null || problemeDeNom(e.getKey()) != null || n >= SortiesShell.MAX_SORTIES) {
                continue;
            }
            productionVariables.save(new ProductionVariable(run.getProduction().getId(), run.getId(), e.getKey(),
                    SortiesShell.borner(e.getValue())));
            n++;
        }
    }

    /** Enregistre des entrées de production (webhook, sous-chaîne parente) ; nom déjà présent : remplacé. */
    @Transactional
    public void enregistrerEntrees(Long productionId, Map<String, String> entrees) {
        if (productionVariables == null || entrees == null) {
            return;
        }
        for (Map.Entry<String, String> e : entrees.entrySet()) {
            productionVariables.save(new ProductionVariable(productionId, null, e.getKey(), e.getValue()));
        }
    }

    /**
     * Variables du run hors secrets (application, chaîne), prédéfinies et de production : ce qu'on peut transmettre à une
     * production fille sans écrire de secret en base.
     */
    @Transactional(readOnly = true)
    public Map<String, String> transmissibles(Run run) {
        Map<String, String> r = resolve(run);
        Chain chain = run.getProduction().getChain();
        effective(chain).values().stream().filter(Variable::isSecret).forEach(v -> r.remove(v.getName()));
        // un nom secret surchargé par une variable de production n'est plus secret : on le garde alors
        variablesDeProduction(run.getProduction().getId()).forEach(r::put);
        return r;
    }

    /** Lève IllegalArgumentException (HTTP 400) si le nom est mal formé ou réservé. */
    public static void validateName(String name) {
        String probleme = problemeDeNom(name);
        if (probleme != null) {
            throw new IllegalArgumentException(probleme);
        }
    }

    /** Message du problème de nom (mal formé ou réservé), nul si le nom est valide. */
    public static String problemeDeNom(String name) {
        if (name == null || !NAME_PATTERN.matcher(name).matches()) {
            return "Nom de variable invalide (attendu : [A-Z_][A-Z0-9_]{0,79}) : " + name;
        }
        if (RESERVED.contains(name)) {
            return "Nom de variable réservé : " + name;
        }
        return null;
    }

    /**
     * Vrai si la valeur envoyée pour une variable signifie « inchangée » : la variable était secrète, le
     * reste, et la valeur est absente ou égale au {@link #MASQUE} que renvoie la lecture.
     */
    public static boolean valeurSecreteInchangee(boolean etaitSecrete, boolean resteSecrete, String valeur) {
        return etaitSecrete && resteSecrete && (valeur == null || MASQUE.equals(valeur));
    }

    /**
     * Problème d'une variable secrète qu'on rend publique sans fournir de nouvelle valeur (absente ou masque) :
     * l'ancienne valeur secrète deviendrait lisible. Nul sinon.
     */
    public static String problemeDeRetraitDuSecret(boolean etaitSecrete, boolean resteSecrete, String valeur) {
        if (etaitSecrete && !resteSecrete && (valeur == null || MASQUE.equals(valeur))) {
            return "Variable secrète : fournir la nouvelle valeur pour retirer le secret";
        }
        return null;
    }

    /** Variables à injecter : prédéfinies, application, chaîne, puis entrées et sorties de la production (la dernière l'emporte). */
    @Transactional(readOnly = true)
    public Map<String, String> resolve(Run run) {
        Chain chain = run.getProduction().getChain();
        Map<String, String> result = new LinkedHashMap<>();
        result.put(DATE_PRODUCTION, run.getProduction().getDateProduction().toString());
        result.put(CHAINE, chain.getName());
        result.put(RUN_ID, String.valueOf(run.getId()));
        effective(chain).values().forEach(v -> result.put(v.getName(), v.getValue()));
        // entrées de production (webhook, sous-chaîne) puis sorties de jobs : sortie > chaîne > application
        variablesDeProduction(run.getProduction().getId()).forEach(result::put);
        return result;
    }

    /**
     * Variables telles qu'un run de cette chaîne les verrait, pour les vérifier avant une mise en production (aucun run :
     * date du jour, identifiant de run fictif).
     */
    @Transactional(readOnly = true)
    public Map<String, String> resolvePourVerification(Chain chain) {
        Map<String, String> result = new LinkedHashMap<>();
        result.put(DATE_PRODUCTION, java.time.LocalDate.now().toString());
        result.put(CHAINE, chain.getName());
        result.put(RUN_ID, "0");
        effective(chain).values().forEach(v -> result.put(v.getName(), v.getValue()));
        return result;
    }

    /** Valeurs réelles des variables secrètes effectivement injectées (pour masquer les sorties). */
    @Transactional(readOnly = true)
    public Set<String> secretValues(Run run) {
        Set<String> secrets = new HashSet<>();
        effective(run.getProduction().getChain()).values().stream()
                .filter(Variable::isSecret)
                .map(Variable::getValue)
                .filter(v -> !v.isEmpty())
                .forEach(secrets::add);
        return secrets;
    }

    /**
     * {@link #resolve} pour plusieurs runs en UNE transaction : les variables de l'application et de la chaîne, et
     * celles de la production, ne sont lues qu'une fois par application, chaîne et production distinctes (au lieu de
     * 4 requêtes et d'une transaction par run). Le résultat de chaque run est identique à celui de {@link #resolve}.
     *
     * @return variables résolues par identifiant de run
     */
    @Transactional(readOnly = true)
    public Map<Long, Map<String, String>> resolveLot(java.util.Collection<Run> runs) {
        Map<Long, List<Variable>> parApplication = new java.util.HashMap<>();
        Map<Long, List<Variable>> parChaine = new java.util.HashMap<>();
        Map<Long, Map<String, String>> parProduction = new java.util.HashMap<>();
        Map<Long, Map<String, String>> resultat = new LinkedHashMap<>();
        for (Run run : runs) {
            Chain chain = run.getProduction().getChain();
            Map<String, String> result = new LinkedHashMap<>();
            result.put(DATE_PRODUCTION, run.getProduction().getDateProduction().toString());
            result.put(CHAINE, chain.getName());
            result.put(RUN_ID, String.valueOf(run.getId()));
            Map<String, Variable> byName = new LinkedHashMap<>();
            parApplication.computeIfAbsent(chain.getApplication().getId(), id ->
                    repository.findByScopeAndScopeIdOrderByName(VariableScope.APPLICATION, id))
                    .forEach(v -> byName.put(v.getName(), v));
            parChaine.computeIfAbsent(chain.getId(), id ->
                    repository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, id))
                    .forEach(v -> byName.put(v.getName(), v));
            byName.values().forEach(v -> result.put(v.getName(), v.getValue()));
            result.putAll(parProduction.computeIfAbsent(run.getProduction().getId(), this::variablesDeProduction));
            resultat.put(run.getId(), result);
        }
        return resultat;
    }

    private Map<String, Variable> effective(Chain chain) {
        Map<String, Variable> byName = new LinkedHashMap<>();
        repository.findByScopeAndScopeIdOrderByName(VariableScope.APPLICATION, chain.getApplication().getId())
                .forEach(v -> byName.put(v.getName(), v));
        repository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId())
                .forEach(v -> byName.put(v.getName(), v));
        return byName;
    }
}
