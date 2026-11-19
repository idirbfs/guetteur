package com.homelab.app.scheduler;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.interceptor.TransactionAspectSupport;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Optional;

/**
 * Crée, adopte ou reprend la production fille d'une étape SUB_CHAIN, en une transaction dédiée
 * (REQUIRES_NEW : elle est commitée avant que l'exécuteur ne rende la main, comme les transitions CAS de
 * {@link com.homelab.app.scheduler.run.RunStateService}). Le lien {@code run.output_ref} est posé dans la
 * même transaction : il y a toujours une fille ET un lien, ou ni l'un ni l'autre.
 * <p>
 * Ordre de verrous : la ligne de la chaîne CIBLE d'abord (comme le déclencheur qui crée sa production), puis la
 * production fille, puis ses runs. Aucun autre verrou de chaîne n'est tenu : un seul verrou de chaîne à la fois,
 * pas d'interblocage entre niveaux d'imbrication.
 */
@Service
public class SousChaineLanceur {

    private static final Logger LOG = LoggerFactory.getLogger(SousChaineLanceur.class);

    /** Ce que l'exécuteur doit faire de l'étape après la tentative de lancement. */
    public enum Issue {
        /** La fille tourne (créée, adoptée ou reprise) : le poll la suivra. */
        ATTENDRE,
        /** La fille est déjà terminée OK : l'étape est OK. */
        TERMINE_OK,
        /** Échec qu'une nouvelle tentative de l'étape peut corriger. */
        ECHEC,
        /** Échec déterministe (payload, cible, cycle, profondeur) : inutile de recommencer. */
        ECHEC_DEFINITIF,
        /** Le run n'est plus RUNNING (arrêté entre-temps) : rien n'a été écrit. */
        ABANDON
    }

    public record Resultat(Issue issue, Long productionId, String message) {
        String ref() {
            return productionId == null ? null : SousChaineService.PREFIXE_REF + productionId;
        }
    }

    private final RunRepository runRepository;
    private final ProductionRepository productionRepository;
    private final ChainRepository chainRepository;
    private final ChainStepRepository stepRepository;
    private final SousChaineService sousChaines;
    private final AuditService audit;
    private final ClockService clock;
    private final VariableService variables;

    public SousChaineLanceur(RunRepository runRepository, ProductionRepository productionRepository,
                             ChainRepository chainRepository, ChainStepRepository stepRepository,
                             SousChaineService sousChaines, AuditService audit, ClockService clock,
                             VariableService variables) {
        this.variables = variables;
        this.runRepository = runRepository;
        this.productionRepository = productionRepository;
        this.chainRepository = chainRepository;
        this.stepRepository = stepRepository;
        this.sousChaines = sousChaines;
        this.audit = audit;
        this.clock = clock;
    }

    /** Efface le lien du run PENDING vers la fille de l'essai précédent (transaction dédiée : requête de mise à jour). */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void effacerLeLien(Long runId) {
        runRepository.clearOutputRef(runId, RunStatus.PENDING);
    }

    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Resultat lancerOuAdopter(Long runId) {
        Run run = runRepository.findById(runId).orElse(null);
        if (run == null || run.getStatus() != RunStatus.RUNNING) {
            return new Resultat(Issue.ABANDON, null, "Le run " + runId + " n'est plus en cours");
        }
        SousChaineCible cible;
        Chain chaineCible;
        try {
            cible = SousChaineCible.analyser(run.getJob().getTaskPayload());
            chaineCible = sousChaines.resoudreALExecution(cible, run.getProduction().getChain().getApplication());
            sousChaines.verifierALExecution(run.getProduction().getChain(), chaineCible);
        } catch (SousChaineInvalide e) {
            return new Resultat(Issue.ECHEC_DEFINITIF, null, e.getMessage());
        }

        // verrou de la chaîne cible AVANT toute lecture de ses productions et de ses étapes (comme le tick) :
        // une publication en cours est attendue, et un déclencheur simultané est sérialisé avec nous
        Optional<Chain> verrouillee = chainRepository.lockById(chaineCible.getId());
        if (verrouillee.isEmpty()) {
            return new Resultat(Issue.ECHEC_DEFINITIF, null, "Chaîne cible introuvable : id " + chaineCible.getId());
        }
        Chain chain = verrouillee.get();
        LocalDate date = run.getProduction().getDateProduction().plusDays(cible.offsetDays());
        String libelleFille = "chaîne « " + chain.getName() + " », date de production " + date;

        Optional<Production> existante = productionRepository.findByChainIdAndDateProduction(chain.getId(), date);
        Production fille;
        String message;
        if (existante.isEmpty()) {
            List<ChainStep> etapes = stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId());
            if (etapes.isEmpty()) {
                return new Resultat(Issue.ECHEC_DEFINITIF, null,
                        "La chaîne cible « " + chain.getName() + " » n'a aucune étape active : rien à lancer");
            }
            // variables du parent transmises à la fille (à sa création seulement) : source absente ou secrète = échec définitif
            java.util.Map<String, String> entrees = new java.util.LinkedHashMap<>();
            if (!cible.variables().isEmpty()) {
                java.util.Map<String, String> disponibles = variables.transmissibles(run);
                for (java.util.Map.Entry<String, String> e : cible.variables().entrySet()) {
                    if (!disponibles.containsKey(e.getValue())) {
                        return new Resultat(Issue.ECHEC_DEFINITIF, null, "Variable « " + e.getValue()
                                + " » introuvable (ou secrète) : transmission à « " + e.getKey() + " » impossible");
                    }
                    entrees.put(e.getKey(), disponibles.get(e.getValue()));
                }
            }
            fille = creer(chain, date, run, etapes);
            variables.enregistrerEntrees(fille.getId(), entrees);
            message = "Production fille " + fille.getId() + " créée (" + libelleFille + ")";
        } else {
            fille = existante.get();
            switch (fille.getStatus()) {
                case DONE_OK -> {
                    String deja = "Production fille " + fille.getId() + " déjà terminée OK (" + libelleFille + ")";
                    return lier(run, fille, deja) ? new Resultat(Issue.TERMINE_OK, fille.getId(), deja) : abandon(run);
                }
                case DONE_KO, ABORTED -> {
                    if (!creeeParEtape(fille, run)) {
                        return new Resultat(Issue.ECHEC, fille.getId(), "La production " + fille.getId()
                                + " (" + libelleFille + ") est terminée en " + fille.getStatus()
                                + " et n'a pas été créée par cette étape : elle n'est pas reprise automatiquement"
                                + " (la reprendre, puis reprendre ou forcer cette étape)");
                    }
                    reprendre(fille, run);
                    message = "Production fille " + fille.getId() + " reprise (" + libelleFille + ")";
                }
                default -> message = "Production fille " + fille.getId() + " adoptée, statut "
                        + fille.getStatus() + " (" + libelleFille + ")";
            }
        }
        if (!lier(run, fille, message)) {
            return abandon(run);
        }
        LOG.info("Run {} : {}", run.getId(), message);
        return new Resultat(Issue.ATTENDRE, fille.getId(), message);
    }

    private static Resultat abandon(Run run) {
        return new Resultat(Issue.ABANDON, null, "Le run " + run.getId() + " n'est plus en cours");
    }

    /** Production PENDING de la chaîne cible, un run WAITING par étape active (comme le fait le tick). */
    private Production creer(Chain chain, LocalDate date, Run parent, List<ChainStep> etapes) {
        Production fille = new Production();
        fille.setChain(chain);
        fille.setDateProduction(date);
        fille.setStatus(ProductionStatus.PENDING);
        fille.setParentRunId(parent.getId());
        fille = productionRepository.save(fille);
        Instant maintenant = clock.now();
        for (ChainStep etape : etapes) {
            Run run = new Run();
            run.setProduction(fille);
            run.setChainStep(etape);
            run.setJob(etape.getJob());
            run.setScheduledAt(maintenant);
            run.setStatus(RunStatus.WAITING);
            run.setAttempt(0);
            runRepository.save(run);
        }
        return fille;
    }

    /**
     * Reprise de la fille créée par cette étape : mêmes effets que {@code OperatorService.resumeProduction}
     * (runs en échec, arrêtés ou sautés remis en WAITING, runs DONE_OK conservés), sans en passer par lui
     * (son avancement différé après commit rentrerait dans la boucle de l'exécuteur).
     */
    private void reprendre(Production fille, Run parent) {
        Production verrouillee = productionRepository.findByIdForUpdate(fille.getId()).orElseThrow();
        verrouillee.setStatus(ProductionStatus.RUNNING);
        verrouillee.setEndedAt(null);
        if (verrouillee.getStartedAt() == null) {
            verrouillee.setStartedAt(clock.now());
        }
        productionRepository.save(verrouillee);
        int repris = runRepository.resetForResume(fille.getId(),
                List.of(RunStatus.DONE_KO, RunStatus.ABORTED, RunStatus.SKIPPED), RunStatus.WAITING);
        audit.record("RESUME_PRODUCTION", "production " + fille.getId(), "sous-chaîne (run " + parent.getId() + ")",
                repris + " run(s) repris par l'étape sous-chaîne du run " + parent.getId());
    }

    /** Pose le lien run -> fille ; si le run a été arrêté entre-temps, tout est annulé (aucune fille orpheline). Faux alors. */
    private boolean lier(Run run, Production fille, String details) {
        int lignes = runRepository.setOutputRef(run.getId(), SousChaineService.PREFIXE_REF + fille.getId(),
                details, RunStatus.RUNNING);
        if (lignes == 0) {
            TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();
        }
        return lignes == 1;
    }

    /**
     * Vrai si {@code fille} a été créée par l'étape de {@code run} dans la même production parente : le run
     * créateur peut être un autre run de cette étape (relance {@code rerunRun}, nouvelle tentative).
     */
    public boolean creeeParEtape(Production fille, Run run) {
        if (fille.getParentRunId() == null || run.getChainStep() == null) {
            return false;
        }
        return runRepository.findById(fille.getParentRunId())
                .filter(createur -> createur.getChainStep() != null)
                .filter(createur -> createur.getProduction().getId().equals(run.getProduction().getId()))
                .filter(createur -> createur.getChainStep().getId().equals(run.getChainStep().getId()))
                .isPresent();
    }
}
