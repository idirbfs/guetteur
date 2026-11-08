package com.homelab.app.scheduler;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.VariableRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashSet;
import java.util.LinkedHashMap;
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
            DATE_PRODUCTION, CHAINE, RUN_ID);

    public static final Pattern NAME_PATTERN = Pattern.compile("[A-Z_][A-Z0-9_]{0,79}");

    private final VariableRepository repository;

    public VariableService(VariableRepository repository) {
        this.repository = repository;
    }

    /** Lève IllegalArgumentException (HTTP 400) si le nom est mal formé ou réservé. */
    public static void validateName(String name) {
        if (name == null || !NAME_PATTERN.matcher(name).matches()) {
            throw new IllegalArgumentException(
                    "Nom de variable invalide (attendu : [A-Z_][A-Z0-9_]{0,79}) : " + name);
        }
        if (RESERVED.contains(name)) {
            throw new IllegalArgumentException("Nom de variable réservé : " + name);
        }
    }

    /** Variables à injecter : prédéfinies, puis application, puis chaîne (la chaîne l'emporte). */
    @Transactional(readOnly = true)
    public Map<String, String> resolve(Run run) {
        Chain chain = run.getProduction().getChain();
        Map<String, String> result = new LinkedHashMap<>();
        result.put(DATE_PRODUCTION, run.getProduction().getDateProduction().toString());
        result.put(CHAINE, chain.getName());
        result.put(RUN_ID, String.valueOf(run.getId()));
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

    private Map<String, Variable> effective(Chain chain) {
        Map<String, Variable> byName = new LinkedHashMap<>();
        repository.findByScopeAndScopeIdOrderByName(VariableScope.APPLICATION, chain.getApplication().getId())
                .forEach(v -> byName.put(v.getName(), v));
        repository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId())
                .forEach(v -> byName.put(v.getName(), v));
        return byName;
    }
}
