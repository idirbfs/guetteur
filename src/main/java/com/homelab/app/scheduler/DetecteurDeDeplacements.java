package com.homelab.app.scheduler;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.scheduler.PlanDePublication.ActionJob;
import com.homelab.app.scheduler.PlanDePublication.EtapeVoulue;
import com.homelab.app.scheduler.PlanDePublication.LienVoulu;
import com.homelab.app.scheduler.PlanDePublication.ModeJob;
import org.springframework.stereotype.Component;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Reconnaît une publication qui ne fait que déplacer des boîtes (voir la spec du placement libre, §3.1) :
 * lectures seules, avant toute écriture. Seule une conception déjà validée est classée. Ce test sert à
 * autoriser la publication pendant une production en cours : il doit donc être strict. Au moindre
 * changement de contenu (étape ajoutée, retirée, renommée ou changeant de job, job créé, modifié ou
 * dupliqué, lien ajouté, retiré ou changeant de condition), ou sans aucun déplacement réel, la réponse est
 * non ; les sections (déclencheurs, variables, alerte) sont écartées par l'appelant.
 */
@Component
class DetecteurDeDeplacements {

    private final ChainStepRepository stepRepository;
    private final ChainDependencyRepository dependencyRepository;

    DetecteurDeDeplacements(ChainStepRepository stepRepository, ChainDependencyRepository dependencyRepository) {
        this.stepRepository = stepRepository;
        this.dependencyRepository = dependencyRepository;
    }

    /** Vrai si le plan désigne exactement les étapes et liens actifs, inchangés, avec au moins une position nouvelle. */
    boolean neFaitQueDeplacer(Chain chain, PlanDePublication plan) {
        List<ChainStep> actives = stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId());
        if (actives.size() != plan.etapes().size()) {
            return false;
        }
        Set<Long> idsActifs = new HashSet<>();
        actives.forEach(s -> idsActifs.add(s.getId()));
        Set<Long> vus = new HashSet<>();
        Map<String, Long> idParRef = new HashMap<>();
        boolean deplace = false;
        for (EtapeVoulue e : plan.etapes()) {
            ChainStep step = e.existante();
            if (step == null || !idsActifs.contains(step.getId()) || !vus.add(step.getId())) {
                return false;
            }
            if (!e.nom().equals(step.getName()) || !jobInchange(e.job(), step) || consigneChangee(e, step)) {
                return false;
            }
            idParRef.put(e.ref(), step.getId());
            if (e.x() != null && e.y() != null
                    && (!e.x().equals(step.getPosX()) || !e.y().equals(step.getPosY()))) {
                deplace = true;
            }
        }
        return deplace && liensInchanges(chain, plan.liens(), idParRef);
    }

    /** Consigne ou geste conseillé modifiés : publication normale (instantané), pas un simple déplacement. */
    private static boolean consigneChangee(EtapeVoulue e, ChainStep step) {
        return (e.consigne() != null && !java.util.Objects.equals(e.consigne().isEmpty() ? null : e.consigne(), step.getConsigne()))
                || (e.action() != null
                && !java.util.Objects.equals(e.action().isEmpty() ? null : e.action(), step.getActionConseillee()));
    }

    /** Job désigné tel quel (ou à champs identiques : le validateur l'a déjà ramené à « utiliser ») et déjà celui de l'étape. */
    private static boolean jobInchange(ActionJob job, ChainStep step) {
        return job != null && job.mode() == ModeJob.UTILISER && job.existant() != null
                && job.existant().getId().equals(step.getJob().getId());
    }

    /** Mêmes paires (prérequis, étape) et mêmes conditions que les liens actifs, sans doublon en base. */
    private boolean liensInchanges(Chain chain, List<LienVoulu> voulus, Map<String, Long> idParRef) {
        List<ChainDependency> actifs = dependencyRepository.findActiveByChainId(chain.getId());
        if (actifs.size() != voulus.size()) {
            return false;
        }
        Map<String, DependencyCondition> attendus = new HashMap<>();
        for (LienVoulu l : voulus) {
            attendus.put(idParRef.get(l.fromRef()) + ">" + idParRef.get(l.toRef()), l.condition());
        }
        Map<String, DependencyCondition> existants = new HashMap<>();
        for (ChainDependency d : actifs) {
            existants.put(d.getDependsOnStep().getId() + ">" + d.getStep().getId(), d.getCondition());
        }
        return attendus.equals(existants);
    }
}
