package com.homelab.app.scheduler;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.PlanDePublication.ActionJob;
import com.homelab.app.scheduler.PlanDePublication.EtapeVoulue;
import com.homelab.app.scheduler.PlanDePublication.LienVoulu;
import com.homelab.app.web.DesignDto.StepRef;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Écritures d'une publication déjà validée ({@link PlanDePublication}), dans la transaction de
 * {@link ChainDesignService#publish} : jobs, étapes, retrait ou suppression des étapes absentes, puis liens
 * (différence avec les liens actifs existants). Toute exception annule l'ensemble.
 */
@Component
class ChainDesignApplier {

    private final ChainStepRepository stepRepository;
    private final ChainDependencyRepository dependencyRepository;
    private final JobRepository jobRepository;
    private final RunRepository runRepository;

    ChainDesignApplier(ChainStepRepository stepRepository, ChainDependencyRepository dependencyRepository,
                       JobRepository jobRepository, RunRepository runRepository) {
        this.stepRepository = stepRepository;
        this.dependencyRepository = dependencyRepository;
        this.jobRepository = jobRepository;
        this.runRepository = runRepository;
    }

    /** Applique le plan et renvoie, pour chaque étape du corps (dans l'ordre), son id et celui de son job. */
    List<StepRef> appliquer(Chain chain, PlanDePublication plan) {
        Map<Long, Job> modifies = new HashMap<>();
        Map<String, ChainStep> parRef = new LinkedHashMap<>();
        for (EtapeVoulue e : plan.etapes()) {
            Job job = job(chain, e.job(), modifies);
            ChainStep step = e.existante() != null ? e.existante() : nouvelleEtape(chain);
            step.setName(e.nom());
            step.setJob(job);
            step.setOrderHint(e.ordre());
            parRef.put(e.ref(), stepRepository.save(step));
        }
        retirerOuSupprimerLesAbsentes(chain, parRef.values());
        appliquerLiens(chain, plan.liens(), parRef);
        return parRef.entrySet().stream()
                .map(en -> new StepRef(en.getKey(), en.getValue().getId(), en.getValue().getJob().getId()))
                .toList();
    }

    private Job job(Chain chain, ActionJob action, Map<Long, Job> modifies) {
        return switch (action.mode()) {
            case UTILISER -> action.existant();
            case MODIFIER -> modifies.computeIfAbsent(action.existant().getId(), id -> {
                action.champs().appliquerA(action.existant());
                return jobRepository.save(action.existant());
            });
            case CREER -> {
                Job neuf = new Job();
                neuf.setApplication(chain.getApplication());
                action.champs().appliquerA(neuf);
                yield jobRepository.save(neuf);
            }
            case DUPLIQUER -> {
                Job copie = copier(action.existant());
                action.champs().appliquerA(copie);
                copie.setName(nomDeCopie(copie.getApplication().getId(), action.champs().name()));
                yield jobRepository.save(copie);
            }
        };
    }

    /** Copie de départ : les champs non envoyés (compteurs, enabled) gardent la valeur du job d'origine. */
    private static Job copier(Job origine) {
        Job copie = new Job();
        copie.setApplication(origine.getApplication());
        copie.setName(origine.getName());
        copie.setDescription(origine.getDescription());
        copie.setType(origine.getType());
        copie.setTaskPayload(origine.getTaskPayload());
        copie.setTimeoutSeconds(origine.getTimeoutSeconds());
        copie.setRetryCount(origine.getRetryCount());
        copie.setRetryDelaySeconds(origine.getRetryDelaySeconds());
        copie.setEnabled(origine.getEnabled());
        return copie;
    }

    /** « nom (copie) », puis « nom (copie 2) », « nom (copie 3) »… si le nom est déjà pris dans l'application. */
    private String nomDeCopie(Long applicationId, String nom) {
        String candidat = nom + " (copie)";
        for (int n = 2; jobRepository.existsByApplicationIdAndNameIgnoreCase(applicationId, candidat); n++) {
            candidat = nom + " (copie " + n + ")";
        }
        return candidat;
    }

    private static ChainStep nouvelleEtape(Chain chain) {
        ChainStep step = new ChainStep();
        step.setChain(chain);
        return step;
    }

    /**
     * Étapes actives absentes du corps : retirées si elles ont des runs (leurs liens sont conservés pour le
     * graphe des productions passées), sinon supprimées avec tous leurs liens.
     */
    private void retirerOuSupprimerLesAbsentes(Chain chain, java.util.Collection<ChainStep> gardees) {
        Set<Long> idsGardes = gardees.stream().map(ChainStep::getId).collect(Collectors.toSet());
        for (ChainStep step : stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId())) {
            if (idsGardes.contains(step.getId())) {
                continue;
            }
            if (runRepository.existsByChainStepId(step.getId())) {
                step.setRetired(true);
                stepRepository.save(step);
            } else {
                dependencyRepository.deleteAll(dependencyRepository.findByStepChainId(chain.getId()).stream()
                        .filter(d -> d.getStep().getId().equals(step.getId())
                                || d.getDependsOnStep().getId().equals(step.getId()))
                        .toList());
                stepRepository.delete(step);
            }
        }
    }

    /**
     * Différence avec les liens actifs (les deux étapes non retirées) : condition mise à jour sur la même
     * ligne, liens absents du corps supprimés, liens nouveaux créés. Les liens des étapes retirées ne sont
     * pas touchés.
     */
    private void appliquerLiens(Chain chain, List<LienVoulu> liens, Map<String, ChainStep> parRef) {
        Map<String, LienVoulu> voulus = new LinkedHashMap<>();
        for (LienVoulu l : liens) {
            voulus.put(cle(parRef.get(l.fromRef()), parRef.get(l.toRef())), l);
        }
        List<ChainDependency> aSupprimer = new ArrayList<>();
        // la requête flushe d'abord retraits et suppressions : seuls restent les liens réellement actifs
        for (ChainDependency dep : dependencyRepository.findActiveByChainId(chain.getId())) {
            LienVoulu voulu = voulus.remove(cle(dep.getDependsOnStep(), dep.getStep()));
            if (voulu == null) {
                aSupprimer.add(dep);
            } else if (voulu.condition() != dep.getCondition()) {
                dep.setCondition(voulu.condition());
                dependencyRepository.save(dep);
            }
        }
        dependencyRepository.deleteAll(aSupprimer);
        for (LienVoulu l : voulus.values()) {
            ChainDependency dep = new ChainDependency();
            dep.setDependsOnStep(parRef.get(l.fromRef()));
            dep.setStep(parRef.get(l.toRef()));
            dep.setCondition(l.condition() == null ? DependencyCondition.ON_SUCCESS : l.condition());
            dependencyRepository.save(dep);
        }
    }

    /** Clé d'un lien : prérequis puis étape dépendante. */
    private static String cle(ChainStep prerequis, ChainStep step) {
        return prerequis.getId() + ">" + step.getId();
    }
}
