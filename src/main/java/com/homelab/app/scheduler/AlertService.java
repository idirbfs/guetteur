package com.homelab.app.scheduler;

import com.homelab.app.domain.AlertRule;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.AlertRuleRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.NotificationService.AlertPayload;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Alertes par chaîne ({@link AlertRule}) : échec d'un run et dépassement de durée.
 * <p>
 * <b>Échec</b> : chaîne avec règle {@code on_failure} → webhook de la règle (repli : webhook global) ;
 * règle sans {@code on_failure} → rien ; chaîne sans règle → notification historique (webhook global).
 * Même aiguillage pour l'échec d'une production. La lecture de la règle et l'envoi se font sur
 * l'exécuteur des notifications, après le commit de la transaction appelante : ni l'un ni l'autre ne
 * peut faire échouer ou annuler une transition d'état.
 * <p>
 * <b>Dépassement</b> ({@link #checkOverruns}, appelé à chaque tick) : run RUNNING dont la durée écoulée
 * dépasse strictement durée prévue × facteur. Une alerte au plus par run, réservée par l'UPDATE
 * conditionnel {@link RunRepository#claimOverrunAlert} (seul celui qui pose le drapeau envoie).
 */
@Service
public class AlertService {

    private static final Logger log = LoggerFactory.getLogger(AlertService.class);

    private final AlertRuleRepository ruleRepository;
    private final RunRepository runRepository;
    private final ExpectedDurationService expectedDuration;
    private final NotificationService notifications;
    private final ClockService clock;
    private final TransactionTemplate nouvelleTransaction;

    public AlertService(AlertRuleRepository ruleRepository, RunRepository runRepository,
                        ExpectedDurationService expectedDuration, NotificationService notifications,
                        ClockService clock, PlatformTransactionManager transactionManager) {
        this.ruleRepository = ruleRepository;
        this.runRepository = runRepository;
        this.expectedDuration = expectedDuration;
        this.notifications = notifications;
        this.clock = clock;
        this.nouvelleTransaction = new TransactionTemplate(transactionManager);
        this.nouvelleTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
    }

    // ---- Échec ----

    /** Run passé en DONE_KO (appelé depuis la transition d'état ; ne lève jamais d'exception). */
    public void runFailed(Run run) {
        try {
            Long chainId = run.getProduction().getChain().getId();
            AlertPayload p = new AlertPayload(run.getProduction().getChain().getName(),
                    run.getProduction().getId(), run.getId(), String.valueOf(run.getStatus()),
                    NotificationService.messageEchec(run), clock.now());
            apresCommit(() -> notifications.soumettre(() -> aiguillerEchec(chainId, p,
                    () -> notifications.runFailed(run))));
        } catch (Exception e) {
            log.warn("Alerte d'échec du run {} non émise : {}", run.getId(), e.getClass().getSimpleName());
        }
    }

    /**
     * Production terminée en échec ({@code statut} = statut final posé par le CAS, l'entité pouvant
     * porter encore l'ancien). Ne lève jamais d'exception.
     * <p>
     * Soumission directe, sans attendre de commit : le CAS de fin de production est déjà commité
     * (REQUIRES_NEW). Surtout, cet appel a lieu depuis {@code RunScheduler.advance()}, lequel peut
     * tourner dans le rappel {@code afterCommit} d'une action opérateur : la synchronisation y est
     * encore « active » mais Spring a déjà copié la liste des synchronisations, une synchronisation
     * enregistrée à ce moment ne serait jamais exécutée (alerte perdue en silence).
     */
    public void productionFailed(Production production, ProductionStatus statut) {
        try {
            Long chainId = production.getChain().getId();
            AlertPayload p = NotificationService.payloadProduction(production, statut, clock.now());
            notifications.soumettre(() -> aiguillerEchec(chainId, p,
                    () -> notifications.historiqueProduction(p)));
        } catch (Exception e) {
            log.warn("Alerte d'échec de la production {} non émise : {}",
                    production.getId(), e.getClass().getSimpleName());
        }
    }

    /** Exécuté sur l'exécuteur des notifications : lit la règle de la chaîne et choisit la destination. */
    private void aiguillerEchec(Long chainId, AlertPayload p, Runnable historique) {
        Optional<AlertRule> regle = ruleRepository.findById(chainId);
        if (regle.isEmpty()) {
            historique.run();
            return;
        }
        if (!regle.get().isOnFailure()) {
            return;
        }
        envoyer(regle.get(), p);
    }

    // ---- Dépassement ----

    /**
     * Détecte les dépassements de durée des runs RUNNING et émet une alerte au plus par run.
     * Rapide (une requête de durée prévue par job distinct, envoi asynchrone) et ne lève jamais d'exception.
     */
    public void checkOverruns(Instant now) {
        try {
            List<Run> runs = runRepository.findByStatusAndOverrunAlertedFalse(RunStatus.RUNNING);
            if (runs.isEmpty()) {
                return;
            }
            Map<Long, Optional<AlertRule>> regles = new HashMap<>();
            Map<Long, Optional<Long>> durees = new HashMap<>();
            for (Run run : runs) {
                try {
                    verifierDepassement(run, now, regles, durees);
                } catch (Exception e) {
                    log.warn("Contrôle de dépassement du run {} en échec : {}", run.getId(), e.getClass().getSimpleName());
                }
            }
        } catch (Exception e) {
            log.warn("Contrôle des dépassements de durée en échec : {}", e.getClass().getSimpleName());
        }
    }

    private void verifierDepassement(Run run, Instant now, Map<Long, Optional<AlertRule>> regles,
                                     Map<Long, Optional<Long>> durees) {
        if (run.getStartedAt() == null) {
            return;
        }
        Long chainId = run.getProduction().getChain().getId();
        Optional<AlertRule> regle = regles.computeIfAbsent(chainId, ruleRepository::findById);
        if (regle.isEmpty() || !regle.get().isOnOverrun()) {
            return;
        }
        Optional<Long> prevue = durees.computeIfAbsent(run.getJob().getId(), expectedDuration::expectedSeconds);
        if (prevue.isEmpty() || prevue.get() == 0) {
            return;
        }
        BigDecimal facteur = regle.get().getOverrunFactor();
        long ecouleMs = Duration.between(run.getStartedAt(), now).toMillis();
        BigDecimal seuilMs = facteur.multiply(BigDecimal.valueOf(prevue.get() * 1000L));
        if (BigDecimal.valueOf(ecouleMs).compareTo(seuilMs) <= 0) {
            return;
        }
        Integer reserve = nouvelleTransaction.execute(s -> runRepository.claimOverrunAlert(run.getId()));
        if (reserve == null || reserve != 1) {
            return; // déjà alerté (autre tick ou autre réplique)
        }
        String message = "Dépassement de durée : " + (ecouleMs / 1000) + " s écoulées pour une durée prévue de "
                + prevue.get() + " s (facteur " + facteur.toPlainString() + ")";
        log.warn("Run {} : {}", run.getId(), message);
        envoyer(regle.get(), new AlertPayload(run.getProduction().getChain().getName(),
                run.getProduction().getId(), run.getId(), RunStatus.RUNNING.name(), message, now));
    }

    // ---- Outils ----

    /** Envoi vers le webhook de la règle, sinon le webhook global ; rien si aucun n'est configuré. */
    private void envoyer(AlertRule regle, AlertPayload p) {
        String webhook = regle.getWebhookUrl();
        if (webhook == null || webhook.isBlank()) {
            webhook = notifications.webhookGlobal();
        }
        if (webhook == null) {
            log.info("Alerte de la chaîne {} sans webhook configuré : {}", regle.getChainId(), p.message());
            return;
        }
        notifications.send(webhook, p);
    }

    /**
     * Exécute l'action après le commit de la transaction courante (tout de suite s'il n'y en a pas).
     * À n'utiliser que depuis une transaction réellement en cours (ex. le REQUIRES_NEW de
     * {@code RunStateService.markTerminal}) : appelée pendant un rappel {@code afterCommit}, la
     * synchronisation enregistrée serait ignorée.
     */
    private static void apresCommit(Runnable action) {
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    action.run();
                }
            });
        } else {
            action.run();
        }
    }
}
