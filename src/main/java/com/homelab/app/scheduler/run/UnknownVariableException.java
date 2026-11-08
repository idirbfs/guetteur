package com.homelab.app.scheduler.run;

/** Un payload référence {@code {{NOM}}} alors qu'aucune variable NOM n'est définie pour le run. */
public class UnknownVariableException extends RuntimeException {

    private final String variable;

    public UnknownVariableException(String variable) {
        super("Variable inconnue : " + variable);
        this.variable = variable;
    }

    public String getVariable() {
        return variable;
    }
}
