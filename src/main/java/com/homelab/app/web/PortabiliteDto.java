package com.homelab.app.web;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/**
 * Contrat du document YAML d'export/import ({@code format: schedctl/1}) et des réponses de l'import et de la
 * promotion. Valeurs énumérées et heures en texte : le document reste lisible et les erreurs de saisie sont
 * rapportées en problèmes, pas en erreurs de désérialisation. Aucun identifiant, secret ni URL de webhook.
 */
public final class PortabiliteDto {

    public static final String FORMAT = "schedctl/1";

    private PortabiliteDto() {
    }

    public record Document(String format, String environment, List<ChaineDoc> chains) {
    }

    /** {@code groupe} (ancien regroupement, archives antérieures à V44) est ignoré à la lecture. */
    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(value = "groupe", allowSetters = true)
    public record ChaineDoc(String name, String description, List<EtapeDoc> steps,
                            List<LienDoc> dependencies, List<DeclencheurDoc> triggers,
                            List<VariableDoc> variables, AlerteDoc alertRule) {
    }

    /** {@code consigne}, {@code actionConseillee} (#274) : absents d'un ancien document = inchangés à l'import. */
    public record EtapeDoc(String ref, String name, Double x, Double y, JobDoc job, String consigne, String actionConseillee) {
    }

    /** {@code agent} = NOM de l'agent (résolu dans l'environnement cible). */
    public record JobDoc(String name, String description, String type, String taskPayload, Integer timeoutSeconds,
                         Integer retryCount, Integer retryDelaySeconds, Boolean enabled, Boolean propagerErreur,
                         String agent) {
    }

    public record LienDoc(String from, String to, String condition) {
    }

    /** {@code calendar} = NOM du calendrier (résolu dans l'environnement cible). */
    public record DeclencheurDoc(String scheduleType, String cronExpression, Integer cycleSeconds,
                                 String windowStartTime, String windowEndTime, String calendar,
                                 String catchUpPolicy, Integer productionDateOffset, Boolean enabled) {
    }

    /** {@code value} absente pour un secret. */
    public record VariableDoc(String name, Boolean secret, String value) {
    }

    public record AlerteDoc(Boolean onFailure, Boolean onOverrun, BigDecimal overrunFactor) {
    }

    /** Corps de {@code POST .../promote} : {@code chains} (noms) restreint la promotion d'un environnement entier. */
    public record PromotionRequest(String to, String comment, Boolean dryRun, Map<String, String> secretValues,
                                   List<String> chains) {
    }

    /**
     * {@code action} : CREEE, MISE_A_JOUR (publication directe) ou PROPOSEE (proposition obligatoire : rien n'est publié,
     * {@code propositionId} désigne la proposition à vérifier puis publier depuis l'écran des MEPs ; {@code version} est
     * alors la version de départ de la proposition). {@code propositionId} absent hors mode proposition et en dry-run.
     */
    public record LigneRapport(String name, String action, Long chainId, Long version, int steps, Long propositionId) {

        public LigneRapport(String name, String action, Long chainId, Long version, int steps) {
            this(name, action, chainId, version, steps, null);
        }
    }

    public record Rapport(boolean dryRun, List<LigneRapport> chains) {
    }
}
