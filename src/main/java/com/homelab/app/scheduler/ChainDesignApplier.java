package com.homelab.app.scheduler;

import com.homelab.app.domain.Agent;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ChangementsDePublication.EtatJob;
import com.homelab.app.scheduler.PlanDePublication.ActionJob;
import com.homelab.app.scheduler.PlanDePublication.EtapeVoulue;
import com.homelab.app.scheduler.PlanDePublication.LienVoulu;
import com.homelab.app.web.DesignDto.StepRef;
import com.homelab.app.web.JobController.JobRequest;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Écritures d'une publication déjà validée ({@link PlanDePublication}), dans la transaction de
 * {@link ChainDesignService#publish} : jobs, étapes, retrait ou suppression des étapes absentes, puis liens
 * (différence avec les liens actifs existants), positions des boîtes comprises. Toute exception annule l'ensemble. Chaque changement réel
 * est noté dans {@link ChangementsDePublication} pour le détail d'audit.
 */
@Component
class ChainDesignApplier {

    private final ChainStepRepository stepRepository;
    private final ChainDependencyRepository dependencyRepository;
    private final JobRepository jobRepository;
    private final RunRepository runRepository;
    private final ChainRepository chainRepository;
    private final AgentRepository agentRepository;
    private final LiensRessourcesJob liensRessources;

    ChainDesignApplier(ChainStepRepository stepRepository, ChainDependencyRepository dependencyRepository,
                       JobRepository jobRepository, RunRepository runRepository, ChainRepository chainRepository,
                       AgentRepository agentRepository, LiensRessourcesJob liensRessources) {
        this.liensRessources = liensRessources;
        this.agentRepository = agentRepository;
        this.chainRepository = chainRepository;
        this.stepRepository = stepRepository;
        this.dependencyRepository = dependencyRepository;
        this.jobRepository = jobRepository;
        this.runRepository = runRepository;
    }

    /**
     * Applique le plan, note les changements réels dans {@code changements} et renvoie, pour chaque étape du
     * corps (dans l'ordre), son id et celui de son job.
     */
    List<StepRef> appliquer(Chain chain, PlanDePublication plan, ChangementsDePublication changements) {
        Map<Long, Job> modifies = new HashMap<>();
        verrouillerLesJobsModifies(plan);
        Map<String, ChainStep> parRef = new LinkedHashMap<>();
        for (EtapeVoulue e : plan.etapes()) {
            Job job = job(chain, e.job(), modifies, changements);
            ChainStep step = e.existante() != null ? e.existante() : nouvelleEtape(chain);
            noterEtape(e, step, job, changements);
            appliquerPosition(e, step, changements);
            step.setName(e.nom());
            step.setJob(job);
            step.setOrderHint(e.ordre());
            parRef.put(e.ref(), stepRepository.save(step));
        }
        retirerOuSupprimerLesAbsentes(chain, parRef.values(), changements);
        appliquerLiens(chain, plan.liens(), parRef, changements);
        return parRef.entrySet().stream()
                .map(en -> new StepRef(en.getKey(), en.getValue().getId(), en.getValue().getJob().getId()))
                .toList();
    }

    /**
     * Verrouille d'abord, par id croissant, les jobs que la publication modifie en place : chaque publication
     * prend ainsi les verrous de ligne des jobs dans le même ordre, et deux publications qui modifient les
     * deux mêmes jobs partagés (dans des ordres d'étapes opposés) ne peuvent pas s'interbloquer. Les copies
     * ne font que lire leur job d'origine (sans verrou de ligne) : rien à ordonner.
     */
    private void verrouillerLesJobsModifies(PlanDePublication plan) {
        plan.etapes().stream()
                .map(EtapeVoulue::job)
                .filter(a -> a != null && a.mode() == PlanDePublication.ModeJob.MODIFIER)
                .map(a -> a.existant().getId())
                .distinct()
                .sorted()
                .forEach(jobRepository::lockById);
    }

    /** Avant écriture : étape ajoutée, renommée, ou qui change de job. */
    private static void noterEtape(EtapeVoulue e, ChainStep step, Job job, ChangementsDePublication changements) {
        if (e.existante() == null) {
            changements.etapeAjoutee(e.nom());
            return;
        }
        if (!e.nom().equals(step.getName())) {
            changements.etapeRenommee(step.getName(), e.nom());
        }
        if (!job.getId().equals(step.getJob().getId())) {
            changements.jobDeLEtapeChange(e.nom(), step.getJob().getName(), job.getName());
        }
    }

    /**
     * Position absente du corps : inchangée (NULL reste NULL). Étape existante dont la position change : notée
     * comme déplacement (pas comme contenu). Étape nouvelle : position écrite, couverte par « étape ajoutée ».
     */
    private static void appliquerPosition(EtapeVoulue e, ChainStep step, ChangementsDePublication changements) {
        if (e.x() == null || e.y() == null) {
            return;
        }
        boolean change = !e.x().equals(step.getPosX()) || !e.y().equals(step.getPosY());
        if (e.existante() != null && change) {
            changements.etapeDeplacee(e.nom(), step.getPosX(), step.getPosY(), e.x(), e.y());
        }
        step.setPosX(e.x());
        step.setPosY(e.y());
    }

    private Job job(Chain chain, ActionJob action, Map<Long, Job> modifies, ChangementsDePublication changements) {
        return switch (action.mode()) {
            case UTILISER -> action.existant();
            case MODIFIER -> {
                Job existant = action.existant();
                if (modifies.containsKey(existant.getId())) {
                    yield modifies.get(existant.getId());
                }
                EtatJob avant = EtatJob.de(existant);
                List<String> autresChaines = autresChainesUtilisant(chain, existant);
                action.champs().appliquerA(existant, agentDe(action.champs()));
                Job sauve = jobRepository.save(existant);
                modifies.put(existant.getId(), sauve);
                changements.codeConcerne(avant.type(), sauve.getType());
                changements.jobModifie(avant, sauve, autresChaines,
                        liensRessources.remplacer(sauve, action.champs().ressources()));
                yield sauve;
            }
            case CREER -> {
                Job neuf = new Job();
                neuf.setApplication(chain.getApplication());
                action.champs().appliquerA(neuf, agentDe(action.champs()));
                Job sauve = jobRepository.save(neuf);
                changements.codeConcerne(sauve.getType());
                liensRessources.remplacer(sauve, action.champs().ressources());
                changements.jobCree(sauve.getName());
                yield sauve;
            }
            case DUPLIQUER -> {
                Job copie = copier(action.existant());
                action.champs().appliquerA(copie, agentDe(action.champs()));
                copie.setName(nomDeCopie(copie.getApplication().getId(), action.champs().name()));
                Job sauve = jobRepository.save(copie);
                changements.codeConcerne(action.existant().getType(), sauve.getType());
                // ressources : celles du job d'origine, sauf état voulu explicite dans le corps
                if (action.champs().ressources() == null) {
                    liensRessources.copier(action.existant().getId(), sauve);
                } else {
                    liensRessources.remplacer(sauve, action.champs().ressources());
                }
                changements.jobDuplique(action.existant().getName(), sauve.getName());
                yield sauve;
            }
        };
    }

    /** Agent désigné par les champs voulus (existence déjà validée) ; nul si le job n'a pas d'agent. */
    private Agent agentDe(JobRequest champs) {
        return champs.agentId() == null ? null : agentRepository.getReferenceById(champs.agentId());
    }

    /** Noms des autres chaînes (étapes non retirées) qui utilisent le job, triés : chaînes touchées. */
    private List<String> autresChainesUtilisant(Chain chain, Job job) {
        List<Long> ids = stepRepository.findChainIdsUsingJob(job.getId()).stream()
                .filter(id -> !id.equals(chain.getId())).toList();
        return chainRepository.findAllById(ids).stream()
                .map(c -> c.getName() + " (id " + c.getId() + ")").sorted().toList();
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
        copie.setPropagerErreur(origine.getPropagerErreur());
        copie.setPriorite(origine.getPriorite());
        copie.setSorties(origine.getSorties());
        copie.setAgent(origine.getAgent());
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
    private void retirerOuSupprimerLesAbsentes(Chain chain, java.util.Collection<ChainStep> gardees,
                                              ChangementsDePublication changements) {
        Set<Long> idsGardes = gardees.stream().map(ChainStep::getId).collect(Collectors.toSet());
        for (ChainStep step : stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId())) {
            if (idsGardes.contains(step.getId())) {
                continue;
            }
            if (runRepository.existsByChainStepId(step.getId())) {
                step.setRetired(true);
                stepRepository.save(step);
                changements.etapeRetiree(step.getName());
            } else {
                dependencyRepository.deleteAll(dependencyRepository.findByStepChainId(chain.getId()).stream()
                        .filter(d -> d.getStep().getId().equals(step.getId())
                                || d.getDependsOnStep().getId().equals(step.getId()))
                        .toList());
                stepRepository.delete(step);
                changements.etapeSupprimee(step.getName());
            }
        }
    }

    /**
     * Différence avec les liens actifs (les deux étapes non retirées) : condition mise à jour sur la même
     * ligne, liens absents du corps supprimés, liens nouveaux créés. Les liens des étapes retirées ne sont
     * pas touchés.
     */
    private void appliquerLiens(Chain chain, List<LienVoulu> liens, Map<String, ChainStep> parRef,
                                ChangementsDePublication changements) {
        Map<String, LienVoulu> voulus = new LinkedHashMap<>();
        for (LienVoulu l : liens) {
            voulus.put(cle(parRef.get(l.fromRef()), parRef.get(l.toRef())), l);
        }
        List<ChainDependency> aSupprimer = new ArrayList<>();
        // la requête flushe d'abord retraits et suppressions : seuls restent les liens réellement actifs
        List<ChainDependency> actifs = dependencyRepository.findActiveByChainId(chain.getId()).stream()
                .sorted(Comparator.comparing(ChainDependency::getId)).toList();
        for (ChainDependency dep : actifs) {
            LienVoulu voulu = voulus.remove(cle(dep.getDependsOnStep(), dep.getStep()));
            if (voulu == null) {
                aSupprimer.add(dep);
                changements.lienSupprime(dep.getDependsOnStep().getName(), dep.getStep().getName());
            } else if (voulu.condition() != dep.getCondition()) {
                changements.conditionModifiee(dep.getDependsOnStep().getName(), dep.getStep().getName(),
                        dep.getCondition(), voulu.condition());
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
            changements.lienAjoute(dep.getDependsOnStep().getName(), dep.getStep().getName(), dep.getCondition());
        }
    }

    /** Clé d'un lien : prérequis puis étape dépendante. */
    private static String cle(ChainStep prerequis, ChainStep step) {
        return prerequis.getId() + ">" + step.getId();
    }
}
