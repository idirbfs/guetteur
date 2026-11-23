package com.homelab.app.scheduler;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.execution.Attendant;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.moteur.GardeRedis;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.scheduler.SousChaineLanceur.Issue;
import com.homelab.app.scheduler.SousChaineLanceur.Resultat;
import com.homelab.app.scheduler.creation.RegistreProductions;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * Crée, adopte ou reprend la production fille d'une étape SUB_CHAIN dans le magasin d'exécution (mode redis) : mêmes règles
 * que {@link SousChaineLanceur} (cible, cycles et profondeur à l'exécution, date + {@code offsetDays}, fille existante :
 * {@code DONE_OK} adoptée, en cours adoptée, {@code DONE_KO}/{@code ABORTED} reprise seulement si créée par cette étape).
 * Le lien {@code subchain:<id>} est la référence de sortie du run ; le run s'inscrit parmi les attendants de la fille, dont la
 * clôture conclut le run parent ({@code ConclusionSousChaines}).
 *
 * <p>Limites : les variables transmises ({@code variables}) et les sorties ({@code sorties}) sont refusées (les variables de
 * production n'ont pas de place dans le magasin : lots 9 et 10) ; l'arrêt de la fille avec son parent et la reprise opérateur
 * sont au lot 12. Pas de verrou de chaîne : l'unicité (chaîne, date, occurrence) du magasin sérialise les créations
 * concurrentes, la perdante adopte.
 */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class LanceurSousChaineRedis {

    private static final Logger log = LoggerFactory.getLogger(LanceurSousChaineRedis.class);

    private final MagasinExecutions magasin;
    private final RegistreProductions registre;
    private final SousChaineService sousChaines;
    private final ChainStepRepository etapes;
    private final GardeRedis garde;
    private final ClockService clock;
    private final org.springframework.transaction.support.TransactionTemplate tx;

    public LanceurSousChaineRedis(MagasinExecutions magasin, RegistreProductions registre, SousChaineService sousChaines,
                                  ChainStepRepository etapes, GardeRedis garde, ClockService clock,
                                  org.springframework.transaction.support.TransactionTemplate tx) {
        this.tx = tx;
        this.magasin = magasin;
        this.registre = registre;
        this.sousChaines = sousChaines;
        this.etapes = etapes;
        this.garde = garde;
        this.clock = clock;
    }

    /** Efface le lien laissé par l'essai précédent (le run est déjà RUNNING) : un nouvel essai ne relit jamais l'ancienne fille. */
    public void effacerLeLien(Run run) {
        garde.referencer(run.getId(), "");
    }

    /** Lien {@code subchain:<id>} du run, s'il est posé. */
    private Optional<String> lien(Run run) {
        return magasin.sortie(run.getProduction().getId(), run.getId()).filter(r -> r.startsWith(SousChaineService.PREFIXE_REF));
    }

    /** Lance, adopte ou reprend la fille puis pose le lien et l'inscription d'attendant. */
    public Resultat lancer(Run run) {
        if (magasin.run(run.getProduction().getId(), run.getId()).filter(r -> r.statut() == com.homelab.app.domain.RunStatus.RUNNING).isEmpty()) {
            return abandon(run);
        }
        SousChaineCible cible;
        Chain chaineCible;
        try {
            cible = SousChaineCible.analyser(run.getJob().getTaskPayload());
            if (!cible.variables().isEmpty() || !cible.sorties().isEmpty()) {
                return new Resultat(Issue.ECHEC_DEFINITIF, null, "Variables et sorties de sous-chaîne non gérées par le moteur"
                        + " Redis (les variables de production n'y ont pas de support) : retirer « variables » et « sorties » du payload");
            }
            chaineCible = sousChaines.resoudreALExecution(cible, run.getProduction().getChain().getEnvironment());
            sousChaines.verifierALExecution(run.getProduction().getChain(), chaineCible);
        } catch (SousChaineInvalide e) {
            return new Resultat(Issue.ECHEC_DEFINITIF, null, e.getMessage());
        }
        LocalDate date = run.getProduction().getDateProduction().plusDays(cible.offsetDays());
        String libelle = "chaîne « " + chaineCible.getName() + " », date de production " + date;

        Optional<Production> existante = registre.derniere(chaineCible.getId(), date);
        String message;
        long filleId;
        if (existante.isEmpty()) {
            List<ChainStep> actives = etapes.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chaineCible.getId());
            if (actives.isEmpty()) {
                return new Resultat(Issue.ECHEC_DEFINITIF, null,
                        "La chaîne cible « " + chaineCible.getName() + " » n'a aucune étape active : rien à lancer");
            }
            // transaction : la consommation des sauts prévus (postgres) accompagne la création dans le magasin
            Production creee = tx.execute(st -> registre.creerFille(chaineCible, date, run.getProduction().getId(),
                    run.getId(), run.getChainStep().getId(), clock.now()));
            filleId = creee.getId();
            message = "Production fille " + filleId + " créée (" + libelle + ")";
        } else {
            filleId = existante.get().getId();
            Optional<EtatProduction> etat = magasin.production(filleId);
            ProductionStatus statut = etat.map(EtatProduction::statut).orElse(existante.get().getStatus());
            switch (statut) {
                case DONE_OK -> {
                    String deja = "Production fille " + filleId + " déjà terminée OK (" + libelle + ")";
                    return lier(run, filleId, deja) ? new Resultat(Issue.TERMINE_OK, filleId, deja) : abandon(run);
                }
                case DONE_KO, ABORTED -> {
                    if (etat.isEmpty() || !creeeParEtape(etat.get(), run)) {
                        return new Resultat(Issue.ECHEC, filleId, "La production " + filleId + " (" + libelle
                                + ") est terminée en " + statut + " et n'a pas été créée par cette étape : elle n'est pas"
                                + " reprise automatiquement (la reprendre, puis reprendre ou forcer cette étape)");
                    }
                    if (!magasin.reouvrirProduction(filleId, clock.now())) {
                        return new Resultat(Issue.ECHEC, filleId, "Production fille " + filleId + " non reprise (état changé)");
                    }
                    message = "Production fille " + filleId + " reprise (" + libelle + ")";
                }
                default -> {
                    if (etat.isEmpty()) {
                        return new Resultat(Issue.ECHEC_DEFINITIF, filleId, "La production " + filleId + " (" + libelle
                                + ") d'avant la bascule du moteur n'est pas suivie par le moteur Redis");
                    }
                    message = "Production fille " + filleId + " adoptée, statut " + statut + " (" + libelle + ")";
                }
            }
        }
        if (!lier(run, filleId, message)) {
            return abandon(run);
        }
        magasin.attendreFille(filleId, new Attendant(run.getProduction().getId(), run.getId(), run.getAttempt() + 1));
        log.info("Run {} : {}", run.getId(), message);
        return new Resultat(Issue.ATTENDRE, filleId, message);
    }

    /**
     * Sonde d'un run RUNNING : lien absent = lancement perdu, relancé (idempotent) ; sinon statut de la fille. La conclusion
     * normale se fait par la clôture de la fille ; la sonde n'est qu'un filet.
     */
    public Resultat sonder(Run run) {
        Optional<String> ref = lien(run);
        if (ref.isEmpty()) {
            return lancer(run);
        }
        long filleId;
        try {
            filleId = Long.parseLong(ref.get().substring(SousChaineService.PREFIXE_REF.length()));
        } catch (NumberFormatException e) {
            return new Resultat(Issue.ECHEC_DEFINITIF, null, "Lien de production fille illisible : " + ref.get());
        }
        Optional<EtatProduction> fille = magasin.production(filleId);
        if (fille.isEmpty()) {
            return new Resultat(Issue.ECHEC_DEFINITIF, filleId, "Production fille " + filleId + " introuvable");
        }
        return switch (fille.get().statut()) {
            case DONE_OK -> new Resultat(Issue.TERMINE_OK, filleId, "Production fille " + filleId + " terminée OK");
            case DONE_KO -> new Resultat(Issue.ECHEC, filleId, "Production fille " + filleId + " terminée en DONE_KO");
            case ABORTED, SKIPPED -> new Resultat(Issue.ECHEC_DEFINITIF, filleId,
                    "Production fille " + filleId + " arrêtée (" + fille.get().statut() + ")");
            default -> new Resultat(Issue.ATTENDRE, filleId, null);
        };
    }

    /** Vrai si la fille a été créée par l'étape de {@code run} dans la même production parente (relance, nouvelle tentative). */
    private static boolean creeeParEtape(EtatProduction fille, Run run) {
        return fille.parentRunId() != null && run.getChainStep() != null
                && fille.parentProductionId() != null && fille.parentProductionId().equals(run.getProduction().getId())
                && fille.parentEtapeId() != null && fille.parentEtapeId().equals(run.getChainStep().getId());
    }

    /** Pose le lien ; faux si le run n'est plus RUNNING (arrêté entre-temps). */
    private boolean lier(Run run, long filleId, String message) {
        boolean ok = garde.referencer(run.getId(), SousChaineService.PREFIXE_REF + filleId);
        if (!ok) {
            log.warn("Run {} : arrêté avant la pose du lien vers la production fille {} (non annulée : lot 12)", run.getId(), filleId);
        }
        return ok;
    }

    private static Resultat abandon(Run run) {
        return new Resultat(Issue.ABANDON, null, "Le run " + run.getId() + " n'est plus en cours");
    }
}
