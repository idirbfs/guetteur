package com.homelab.app.web;

import java.util.List;

/**
 * Conception refusée avant toute écriture (HTTP 400) : la liste des problèmes désigne chaque élément
 * fautif par sa {@code ref} (étape ou lien du corps) et le champ concerné.
 */
public class DesignValidationException extends RuntimeException {

    /** Un problème de conception : {@code ref} de l'élément (nul si global), champ, message lisible. */
    public record Problem(String ref, String field, String message) {
    }

    private final List<Problem> problems;

    public DesignValidationException(List<Problem> problems) {
        super(problems.isEmpty() ? "Conception invalide" : problems.get(0).message());
        this.problems = List.copyOf(problems);
    }

    public List<Problem> getProblems() {
        return problems;
    }
}
