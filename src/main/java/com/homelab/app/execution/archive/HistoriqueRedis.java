package com.homelab.app.execution.archive;

import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.scheduler.ClockService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Instant;
import java.util.List;

/**
 * Productions d'une application encore dans le magasin d'exécution (mode redis), pour la suppression d'une application :
 * elles s'ajoutent à l'historique de postgres dans les comptes du 409 et dans la suppression. Absent en mode postgres.
 */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class HistoriqueRedis {

    /**
     * Ce que le magasin garde pour une chaîne. {@code actives} compte les productions non terminales et non anticipées (une
     * production créée d'avance, jamais démarrée, ne bloque pas la suppression : l'annulation des anticipées la retire).
     */
    public record Compte(long productions, long runs, long actives) {
        public static final Compte VIDE = new Compte(0, 0, 0);
    }

    private final MagasinExecutions magasin;
    private final ClockService horloge;

    public HistoriqueRedis(MagasinExecutions magasin, ClockService horloge) {
        this.magasin = magasin;
        this.horloge = horloge;
    }

    public Compte compter(long chaineId) {
        List<EtatProduction> liste = magasin.productionsDeLaChaine(chaineId);
        if (liste.isEmpty()) {
            return Compte.VIDE;
        }
        Instant maintenant = horloge.now();
        long runs = 0;
        long actives = 0;
        for (EtatProduction p : liste) {
            runs += magasin.runs(p.id()).size();
            boolean anticipee = p.prevueLe() != null && p.prevueLe().isAfter(maintenant);
            if (!ProductionStatus.TERMINAUX.contains(p.statut()) && !anticipee) {
                actives++;
            }
        }
        return new Compte(liste.size(), runs, actives);
    }

    /**
     * Supprime sans archiver les productions de la chaîne APRÈS le commit de la transaction appelante (une suppression annulée
     * ne doit rien purger) ; hors transaction, immédiatement.
     */
    public void supprimerApresCommit(long chaineId) {
        if (!TransactionSynchronizationManager.isSynchronizationActive()) {
            magasin.supprimerProductionsDeLaChaine(chaineId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                magasin.supprimerProductionsDeLaChaine(chaineId);
            }
        });
    }
}
