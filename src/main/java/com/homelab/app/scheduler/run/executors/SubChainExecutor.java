package com.homelab.app.scheduler.run.executors;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.LanceurSousChaineRedis;
import com.homelab.app.scheduler.OperatorService;
import com.homelab.app.scheduler.SousChaineLanceur;
import com.homelab.app.scheduler.SousChaineLanceur.Resultat;
import com.homelab.app.scheduler.SousChaineCible;
import com.homelab.app.scheduler.SousChaineInvalide;
import com.homelab.app.scheduler.SousChaineService;
import com.homelab.app.scheduler.VariableService;
import com.homelab.app.scheduler.run.ExecutorSupport;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * Exécuteur des étapes SUB_CHAIN : lance (ou adopte, ou reprend) la production d'une autre chaîne et attend sa
 * fin. Aucun fil n'est occupé pendant la durée de la fille : {@link #dispatch} ne fait que quelques requêtes
 * ({@link SousChaineLanceur}), {@link #poll} relit le statut de la production fille à chaque tick. Tout l'état
 * est en base ({@code run.output_ref = subchain:<id de la production fille>}) : un redémarrage de l'orchestrateur
 * ne perd rien, et un lancement interrompu avant d'avoir posé le lien est refait par le poll (idempotent).
 * Règles (date, production déjà existante, échecs, abort) : spec {@code 2026-11-09-sous-chaine-design.md}.
 */
@Component
public class SubChainExecutor extends ExecutorSupport implements RunExecutor {

    private static final Logger LOG = LoggerFactory.getLogger(SubChainExecutor.class);

    private final RunStateService runState;
    private final VariableService variableService;
    private final SousChaineLanceur lanceur;
    private final ProductionRepository productionRepository;
    private final RunRepository runRepository;
    /** Présent seulement en mode redis : la production fille vit alors dans le magasin d'exécution. */
    private LanceurSousChaineRedis lanceurRedis;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setLanceurRedis(LanceurSousChaineRedis lanceurRedis) {
        this.lanceurRedis = lanceurRedis;
    }

    /** Fourni à la demande : OperatorService reçoit déjà la liste des exécuteurs (dépendance circulaire sinon). */
    private final ObjectProvider<OperatorService> operatorService;

    public SubChainExecutor(RunStateService runState, VariableService variableService, SousChaineLanceur lanceur,
                            ProductionRepository productionRepository, RunRepository runRepository,
                            ObjectProvider<OperatorService> operatorService) {
        super(runState, variableService);
        this.variableService = variableService;
        this.runState = runState;
        this.lanceur = lanceur;
        this.productionRepository = productionRepository;
        this.runRepository = runRepository;
        this.operatorService = operatorService;
    }

    @Override
    public boolean sondeParPoll() {
        return true;
    }

    @Override
    public JobType type() {
        return JobType.SUB_CHAIN;
    }

    @Override
    public void dispatch(Run run) {
        // un nouvel essai ne doit jamais relire le lien de l'essai précédent (fille en échec) : on l'efface
        // AVANT le passage en RUNNING ; s'il y avait un arrêt entre les deux, le poll relance (lien absent)
        if (lanceurRedis == null) {
            lanceur.effacerLeLien(run.getId());
        }
        if (!start(run)) {
            return; // CAS PENDING -> RUNNING perdu : rien n'est créé
        }
        if (lanceurRedis != null) {
            lanceurRedis.effacerLeLien(run); // run RUNNING : le lien est écrit dans le magasin
        }
        lancer(run);
    }

    @Override
    public boolean poll(Run run) {
        if (lanceurRedis != null) {
            return appliquer(run, lanceurRedis.sonder(run));
        }
        String ref = run.getOutputRef();
        if (ref == null || !ref.startsWith(SousChaineService.PREFIXE_REF)) {
            // l'entité peut être périmée (cache de premier niveau) : on relit le lien en base
            ref = runRepository.findOutputRefById(run.getId()).orElse(null);
        }
        if (ref == null || !ref.startsWith(SousChaineService.PREFIXE_REF)) {
            return lancer(run); // lancement perdu (arrêt entre RUNNING et la création de la fille)
        }
        Long filleId = identifiant(ref);
        if (filleId == null) {
            runState.markTerminal(run, RunStatus.DONE_KO, 500, null, "Lien de production fille illisible : " + ref);
            return true;
        }
        Optional<ProductionStatus> statut = productionRepository.findStatusById(filleId);
        if (statut.isEmpty()) {
            runState.markTerminal(run, RunStatus.DONE_KO, 500, ref, "Production fille " + filleId + " introuvable");
            return true;
        }
        switch (statut.get()) {
            case DONE_OK:
                terminerOk(run, ref, filleId, "Production fille " + filleId + " terminée OK");
                return true;
            case DONE_KO:
                // retries du job possibles : une nouvelle tentative reprend la fille (voir SousChaineLanceur)
                fail(run, 1, "Production fille " + filleId + " terminée en DONE_KO");
                return true;
            case ABORTED:
                // décision d'un opérateur : pas de nouvelle tentative automatique
                runState.markTerminal(run, RunStatus.DONE_KO, 1, ref,
                        "Production fille " + filleId + " arrêtée (ABORTED)");
                return true;
            default:
                return false; // PENDING / RUNNING : on attend le prochain tick
        }
    }

    /**
     * Arrêt de l'étape (appelé dans la transaction de l'opérateur) : propagé à la production fille si CETTE étape
     * l'a créée et qu'elle tourne encore ; une fille adoptée appartient à autrui et n'est jamais arrêtée.
     */
    @Override
    public boolean abort(Run run) {
        String ref = run.getOutputRef();
        Long filleId = ref != null && ref.startsWith(SousChaineService.PREFIXE_REF) ? identifiant(ref) : null;
        if (filleId == null) {
            return false;
        }
        Production fille = productionRepository.findById(filleId).orElse(null);
        if (fille == null || !lanceur.creeeParEtape(fille, run)) {
            return false;
        }
        if (fille.getStatus() != ProductionStatus.PENDING && fille.getStatus() != ProductionStatus.RUNNING) {
            return false;
        }
        operatorService.getObject().abortProduction(filleId, "sous-chaîne (arrêt du run " + run.getId() + ")");
        LOG.info("Run {} arrêté : production fille {} arrêtée avec lui", run.getId(), filleId);
        return true;
    }

    /** Lance ou relance la fille puis applique le résultat au run. Renvoie vrai si l'état du run a changé. */
    private boolean lancer(Run run) {
        Resultat resultat;
        try {
            resultat = lanceurRedis != null ? lanceurRedis.lancer(run) : lanceur.lancerOuAdopter(run.getId());
        } catch (RuntimeException e) {
            LOG.warn("Run {} : lancement de la production fille impossible", run.getId(), e);
            fail(run, 500, "Lancement de la production fille impossible : " + e.getMessage());
            return true;
        }
        return appliquer(run, resultat);
    }

    /** Applique le résultat d'un lancement ou d'une sonde au run. Renvoie vrai si l'état du run a changé. */
    private boolean appliquer(Run run, Resultat resultat) {
        switch (resultat.issue()) {
            case TERMINE_OK:
                terminerOk(run, SousChaineService.PREFIXE_REF + resultat.productionId(), resultat.productionId(),
                        resultat.message());
                return true;
            case ECHEC:
                fail(run, 1, resultat.message());
                return true;
            case ECHEC_DEFINITIF:
                runState.markTerminal(run, RunStatus.DONE_KO, 400, null, resultat.message());
                return true;
            case ATTENDRE:
            case ABANDON:
            default:
                return false;
        }
    }

    /**
     * Fin OK de la fille : ses variables déclarées dans {@code sorties} du payload deviennent des sorties de l'étape
     * parente (visibles des étapes aval). Source absente : étape KO sans nouvelle tentative (la fille OK serait
     * simplement adoptée à nouveau).
     */
    private void terminerOk(Run run, String ref, Long filleId, String details) {
        Map<String, String> sorties = new LinkedHashMap<>();
        try {
            Map<String, String> declarees = SousChaineCible.analyser(run.getJob().getTaskPayload()).sorties();
            if (!declarees.isEmpty()) {
                Map<String, String> deLaFille = variableService.variablesDeProduction(filleId);
                for (Map.Entry<String, String> e : declarees.entrySet()) {
                    String valeur = deLaFille.get(e.getValue());
                    if (valeur == null) {
                        runState.markTerminal(run, RunStatus.DONE_KO, 400, ref, "Sortie « " + e.getKey()
                                + " » : variable « " + e.getValue() + " » absente de la production fille " + filleId);
                        return;
                    }
                    sorties.put(e.getKey(), valeur);
                }
            }
        } catch (SousChaineInvalide e) {
            runState.markTerminal(run, RunStatus.DONE_KO, 400, ref, e.getMessage());
            return;
        }
        succeed(run, 0, ref, details, Integer.MAX_VALUE, false, sorties);
    }

    private static Long identifiant(String ref) {
        try {
            return Long.valueOf(ref.substring(SousChaineService.PREFIXE_REF.length()));
        } catch (NumberFormatException e) {
            return null;
        }
    }
}
