package com.homelab.app.web;

import com.homelab.app.domain.Calendar;
import com.homelab.app.domain.CatchUpPolicy;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.web.TriggerController.TriggerRequest;
import org.springframework.scheduling.support.CronExpression;

import java.time.LocalTime;
import java.util.ArrayList;
import java.util.List;

/**
 * Règles d'un déclencheur, partagées par l'écran Déclencheurs ({@link TriggerController}) et la publication
 * de conception : validation des champs, recopie des champs dans l'entité, résumé des changements pour
 * l'audit. Le contrôleur garde ses annotations de validation (qui répondent avant ces règles) et son 404
 * pour un calendrier introuvable.
 */
public final class ReglesDeDeclencheur {

    /** Longueur de la colonne {@code job_trigger.cron_expression}. */
    static final int CRON_MAX = 64;

    private ReglesDeDeclencheur() {
    }

    /** Un problème de champ : nom du champ de {@link TriggerRequest}, message lisible. */
    public record Probleme(String champ, String message) {
    }

    /**
     * Toutes les règles de l'écran Déclencheurs, sans la cible ni le calendrier (vérifiés par l'appelant) :
     * celles des annotations de {@link TriggerRequest} puis celles de la planification (CRON exige une
     * expression, CYCLIC un intervalle).
     */
    public static List<Probleme> verifier(TriggerRequest req) {
        List<Probleme> problemes = new ArrayList<>();
        if (req.scheduleType() == null) {
            problemes.add(new Probleme("scheduleType", "Le type de planification est obligatoire (CRON, CYCLIC ou MANUAL)"));
        }
        if (req.productionDateOffset() != null && (req.productionDateOffset() < -365 || req.productionDateOffset() > 0)) {
            problemes.add(new Probleme("productionDateOffset",
                    "Le décalage de la date de production doit être compris entre -365 et 0"));
        }
        if (req.cycleSeconds() != null && req.cycleSeconds() < 1) {
            problemes.add(new Probleme("cycleSeconds", "L'intervalle doit être d'au moins 1 seconde"));
        }
        problemes.addAll(verifierPlanification(req));
        return problemes;
    }

    /** Règles de planification de l'écran Déclencheurs (messages d'origine). */
    static List<Probleme> verifierPlanification(TriggerRequest req) {
        if (req.scheduleType() == ScheduleType.CRON && (req.cronExpression() == null || req.cronExpression().isBlank())) {
            return List.of(new Probleme("cronExpression", "cron_expression obligatoire pour un déclencheur CRON"));
        }
        if (req.scheduleType() == ScheduleType.CYCLIC && (req.cycleSeconds() == null || req.cycleSeconds() < 1)) {
            return List.of(new Probleme("cycleSeconds", "cycle_seconds obligatoire pour un déclencheur CYCLIC"));
        }
        if (req.scheduleType() == ScheduleType.WEBHOOK) {
            String mapping = com.homelab.app.scheduler.run.sorties.DeclarationDeSorties.premierProbleme(req.webhookMapping());
            if (mapping != null) {
                return List.of(new Probleme("webhookMapping", "Champs du webhook : " + mapping));
            }
        }
        return List.of();
    }

    /**
     * Règle propre à la publication de conception : l'expression d'un déclencheur CRON doit être lisible par
     * le moteur ({@link CronExpression}, format Spring à 6 champs) et tenir dans sa colonne. L'écran
     * Déclencheurs l'accepte telle quelle (comportement historique conservé) ; le moteur journalise alors une
     * erreur à chaque tick. Nul si l'expression est valide ou absente.
     */
    public static Probleme verifierExpressionCron(TriggerRequest req) {
        if (req.scheduleType() != ScheduleType.CRON || req.cronExpression() == null || req.cronExpression().isBlank()) {
            return null;
        }
        if (req.cronExpression().length() > CRON_MAX) {
            return new Probleme("cronExpression", "L'expression cron dépasse " + CRON_MAX + " caractères");
        }
        try {
            CronExpression.parse(req.cronExpression());
            return null;
        } catch (IllegalArgumentException e) {
            return new Probleme("cronExpression", "Expression cron invalide (format attendu : 6 champs, ex. "
                    + "« 0 0 2 * * * ») : " + req.cronExpression());
        }
    }

    /**
     * Recopie les champs de la requête (déjà validée) dans le déclencheur. Champs absents conservés :
     * décalage de date, politique de rattrapage, activation. Le {@code lastFiredAt} n'est jamais touché.
     */
    public static void appliquerA(JobTrigger trigger, TriggerRequest req, Long cible, Calendar calendrier) {
        trigger.setTargetId(cible);
        trigger.setCalendar(calendrier);
        if (req.productionDateOffset() != null) {
            trigger.setProductionDateOffset(req.productionDateOffset());
        }
        trigger.setScheduleType(req.scheduleType());
        if (req.scheduleType() == ScheduleType.CRON) {
            trigger.setCronExpression(req.cronExpression());
            trigger.setCycleSeconds(null);
        } else if (req.scheduleType() == ScheduleType.CYCLIC) {
            trigger.setCycleSeconds(req.cycleSeconds());
            trigger.setCronExpression(null);
        } else {
            trigger.setCronExpression(null);
            trigger.setCycleSeconds(null);
        }
        if (req.scheduleType() == ScheduleType.WEBHOOK) {
            // le jeton n'est jamais touché ici (création et rotation dédiées) ; le mapping est l'état voulu
            trigger.setWebhookMapping(req.webhookMapping() == null || req.webhookMapping().isBlank()
                    ? null : req.webhookMapping().strip());
        } else {
            trigger.setWebhookMapping(null);
            trigger.setWebhookTokenHash(null); // un déclencheur qui cesse d'être un webhook n'a plus de jeton
        }
        trigger.setWindowStartTime(req.windowStartTime());
        trigger.setWindowEndTime(req.windowEndTime());
        if (req.catchUpPolicy() != null) {
            trigger.setCatchUpPolicy(req.catchUpPolicy());
        }
        if (req.enabled() != null) {
            trigger.setEnabled(req.enabled());
        }
    }

    /** Champs de conception d'un déclencheur, pour comparer avant / après (sans {@code lastFiredAt}). */
    public record Etat(Long targetId, Long calendarId, Integer productionDateOffset, ScheduleType scheduleType,
                       String cronExpression, Integer cycleSeconds, LocalTime windowStartTime,
                       LocalTime windowEndTime, CatchUpPolicy catchUpPolicy, Boolean enabled, String webhookMapping) {

        public static Etat de(JobTrigger t) {
            return new Etat(t.getTargetId(), t.getCalendar() != null ? t.getCalendar().getId() : null,
                    t.getProductionDateOffset(), t.getScheduleType(), t.getCronExpression(), t.getCycleSeconds(),
                    t.getWindowStartTime(), t.getWindowEndTime(), t.getCatchUpPolicy(), t.getEnabled(), t.getWebhookMapping());
        }

        /** Champs changés, « champ ancien → nouveau » séparés par des virgules ; « aucun changement » sinon. */
        public String differences(Etat apres) {
            return new AuditDiff()
                    .champ("targetId", targetId, apres.targetId)
                    .champ("calendarId", calendarId, apres.calendarId)
                    .champ("productionDateOffset", productionDateOffset, apres.productionDateOffset)
                    .champ("scheduleType", scheduleType, apres.scheduleType)
                    .champ("cronExpression", cronExpression, apres.cronExpression)
                    .champ("cycleSeconds", cycleSeconds, apres.cycleSeconds)
                    .champ("windowStartTime", windowStartTime, apres.windowStartTime)
                    .champ("windowEndTime", windowEndTime, apres.windowEndTime)
                    .champ("catchUpPolicy", catchUpPolicy, apres.catchUpPolicy)
                    .champ("enabled", enabled, apres.enabled)
                    .champ("webhookMapping", webhookMapping, apres.webhookMapping)
                    .resume();
        }
    }
}
