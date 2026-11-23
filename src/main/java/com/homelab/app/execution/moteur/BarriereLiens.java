package com.homelab.app.execution.moteur;

import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.scheduler.ClockService;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Barrière des liens entre applications du moteur Redis (mêmes règles que {@code RunScheduler.appliquerLaBarriereDesLiens}) :
 * une production {@code PENDING} dont la chaîne a des liens entrants attend que les productions sources de la même date soient
 * terminées. Une fille de sous-chaîne et une production déjà démarrée y échappent.
 *
 * <p>Aucune réévaluation perdue : la production s'inscrit dans l'index des dépendantes de chaque source AVANT de lire leur
 * état ; la clôture d'une source la réinscrit parmi les productions à évaluer dans le script qui change son statut.
 */
public class BarriereLiens {

    public enum Issue { SATISFAITE, ATTENTE, NON_SATISFAITE }

    private final MagasinExecutions magasin;
    private final SourceConfiguration source;
    private final ClockService clock;

    public BarriereLiens(MagasinExecutions magasin, SourceConfiguration source, ClockService clock) {
        this.magasin = magasin;
        this.source = source;
        this.clock = clock;
    }

    public Issue evaluer(EtatProduction p) {
        if (p.statut() != ProductionStatus.PENDING || p.parentRunId() != null) {
            return Issue.SATISFAITE;
        }
        List<SourceConfiguration.LienEntrant> liens = source.liensEntrants(p.chaineId());
        if (liens.isEmpty()) {
            return Issue.SATISFAITE;
        }
        // inscription AVANT la lecture : une clôture survenue entre les deux réveillerait sinon personne
        for (SourceConfiguration.LienEntrant l : liens) {
            magasin.inscrireDependante(p.id(), l.departId(), p.date());
        }
        LocalDate aujourdhui = clock.today();
        boolean attente = false;
        boolean nonSatisfaite = false;
        boolean sansProduction = false;
        for (SourceConfiguration.LienEntrant l : liens) {
            Optional<ProductionStatus> pred = statutDuPredecesseur(l.departId(), p);
            if (pred.isEmpty()) {
                if (aujourdhui.isAfter(p.date())) {
                    nonSatisfaite = true; // la date est passée : le prédécesseur n'aura pas de production
                } else {
                    attente = true;
                    sansProduction = true;
                }
                continue;
            }
            ProductionStatus st = pred.get();
            if (st == ProductionStatus.PENDING || st == ProductionStatus.RUNNING) {
                attente = true;
                continue;
            }
            DependencyCondition c = l.condition() != null ? l.condition() : DependencyCondition.ON_SUCCESS;
            boolean ok = switch (c) {
                case ON_SUCCESS -> st == ProductionStatus.DONE_OK;
                case ON_FAILURE -> st == ProductionStatus.DONE_KO || st == ProductionStatus.ABORTED;
                case ALWAYS -> true;
            };
            nonSatisfaite |= !ok;
        }
        if (attente) {
            if (sansProduction) {
                // une source sans production n'est sautée qu'une fois la date passée : réveil au début du jour suivant
                magasin.reinscrire(p.id(), p.date().plusDays(1).atStartOfDay(clock.zone()).toInstant());
            }
            return Issue.ATTENTE;
        }
        for (SourceConfiguration.LienEntrant l : liens) {
            magasin.retirerDependante(p.id(), l.departId(), p.date());
        }
        return nonSatisfaite ? Issue.NON_SATISFAITE : Issue.SATISFAITE;
    }

    /** Prédécesseur de MÊME occurrence, à défaut sa dernière occurrence de rang inférieur ; magasin d'abord, puis hors magasin. */
    private Optional<ProductionStatus> statutDuPredecesseur(long chaineSource, EtatProduction p) {
        OptionalInt derniere = magasin.derniereOccurrence(chaineSource, p.date());
        if (derniere.isPresent()) {
            for (int occ = Math.min(p.occurrence(), derniere.getAsInt()); occ >= 0; occ--) {
                var id = magasin.idProduction(chaineSource, p.date(), occ);
                if (id.isPresent()) {
                    Optional<EtatProduction> pred = magasin.production(id.getAsLong());
                    if (pred.isPresent()) {
                        return Optional.of(pred.get().statut());
                    }
                }
            }
        }
        return source.statutArchive(chaineSource, p.date(), p.occurrence());
    }
}
