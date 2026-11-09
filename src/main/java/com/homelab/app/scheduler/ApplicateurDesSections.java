package com.homelab.app.scheduler;

import com.homelab.app.domain.AlertRule;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.TargetType;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.AlertRuleRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.scheduler.PlanDesSections.DeclencheurVoulu;
import com.homelab.app.scheduler.PlanDesSections.RegleVoulue;
import com.homelab.app.scheduler.PlanDesSections.VariableVoulue;
import com.homelab.app.web.AuditDiff;
import com.homelab.app.web.ConflictException;
import com.homelab.app.web.ReglesDAlerte;
import com.homelab.app.web.ReglesDeDeclencheur;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Écritures des sections déclencheurs, variables et règle d'alerte d'une publication déjà validée
 * ({@link PlanDesSections}), dans la transaction de {@link ChainDesignService#publish}, après les étapes et
 * les liens. Section nulle = inchangée. Chaque changement réel est noté dans {@link ChangementsDePublication}.
 */
@Component
class ApplicateurDesSections {

    private final JobTriggerRepository triggerRepository;
    private final VariableRepository variableRepository;
    private final AlertRuleRepository alertRuleRepository;

    ApplicateurDesSections(JobTriggerRepository triggerRepository, VariableRepository variableRepository,
                           AlertRuleRepository alertRuleRepository) {
        this.triggerRepository = triggerRepository;
        this.variableRepository = variableRepository;
        this.alertRuleRepository = alertRuleRepository;
    }

    /** Identifiants des déclencheurs et variables du corps, dans l'ordre (vides si la section est absente). */
    record Identifiants(List<Long> declencheurs, List<Long> variables) {
    }

    Identifiants appliquer(Chain chain, PlanDesSections plan, ChangementsDePublication changements) {
        List<Long> declencheurs = plan.declencheurs() == null ? List.of()
                : appliquerDeclencheurs(chain, plan.declencheurs(), changements);
        List<Long> variables = plan.variables() == null ? List.of()
                : appliquerVariables(chain, plan.variables(), changements);
        if (plan.alerte() != null) {
            appliquerAlerte(chain, plan.alerte(), changements);
        }
        return new Identifiants(declencheurs, variables);
    }

    // ---- Déclencheurs ----

    /**
     * Déclencheurs de la chaîne absents du corps supprimés (aucune clé étrangère ne les référence, comme pour
     * {@code DELETE /triggers/{id}}), puis création ou modification dans l'ordre du corps. Une modification
     * ne touche ni {@code lastFiredAt} ni ne déclenche quoi que ce soit : le moteur reprend au tick suivant.
     */
    private List<Long> appliquerDeclencheurs(Chain chain, List<DeclencheurVoulu> voulus,
                                             ChangementsDePublication changements) {
        Set<Long> gardes = voulus.stream().map(DeclencheurVoulu::existant).filter(Objects::nonNull)
                .map(JobTrigger::getId).collect(Collectors.toSet());
        for (JobTrigger t : triggerRepository.findByTargetTypeAndTargetId(TargetType.CHAIN, chain.getId()).stream()
                .sorted(Comparator.comparing(JobTrigger::getId)).toList()) {
            if (!gardes.contains(t.getId())) {
                triggerRepository.delete(t);
                changements.declencheurSupprime(t.getId());
            }
        }
        List<Long> ids = new ArrayList<>();
        for (DeclencheurVoulu v : voulus) {
            if (v.existant() == null) {
                JobTrigger neuf = new JobTrigger();
                neuf.setTargetType(TargetType.CHAIN);
                ReglesDeDeclencheur.appliquerA(neuf, v.champs(), chain.getId(), v.calendrier());
                JobTrigger sauve = triggerRepository.save(neuf);
                changements.declencheurAjoute(sauve);
                ids.add(sauve.getId());
            } else {
                JobTrigger t = v.existant();
                ReglesDeDeclencheur.Etat avant = ReglesDeDeclencheur.Etat.de(t);
                ReglesDeDeclencheur.appliquerA(t, v.champs(), chain.getId(), v.calendrier());
                ReglesDeDeclencheur.Etat apres = ReglesDeDeclencheur.Etat.de(t);
                if (!avant.equals(apres)) {
                    triggerRepository.save(t);
                    changements.declencheurModifie(t.getId(), avant.differences(apres));
                }
                ids.add(t.getId());
            }
        }
        return ids;
    }

    // ---- Variables ----

    /**
     * Ordre imposé par la contrainte unique (portée, chaîne, nom) : suppressions d'abord (écrites aussitôt),
     * puis modifications, puis créations. Un renommage sur le nom d'une variable supprimée ou une création
     * sur le nom d'une variable renommée passe donc ; l'échange de noms est refusé à la validation.
     */
    private List<Long> appliquerVariables(Chain chain, List<VariableVoulue> voulues,
                                          ChangementsDePublication changements) {
        Set<Long> gardees = voulues.stream().map(VariableVoulue::existante).filter(Objects::nonNull)
                .map(Variable::getId).collect(Collectors.toSet());
        for (Variable v : variableRepository.findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId())) {
            if (!gardees.contains(v.getId())) {
                variableRepository.delete(v);
                changements.variableSupprimee(v.getName());
            }
        }
        variableRepository.flush();

        Long[] ids = new Long[voulues.size()];
        for (int i = 0; i < voulues.size(); i++) {
            VariableVoulue voulue = voulues.get(i);
            Variable v = voulue.existante();
            if (v == null) {
                continue;
            }
            String ancienNom = v.getName();
            AuditDiff diff = new AuditDiff()
                    .champ("name", ancienNom, voulue.nom())
                    .champ("secret", v.isSecret(), voulue.secret());
            String nouvelleValeur = voulue.valeur() == null ? v.getValue() : voulue.valeur();
            if (v.isSecret() || voulue.secret()) {
                // jamais de valeur en clair dès que la variable est ou était secrète
                diff.champMasque("valeur modifiée", v.getValue(), nouvelleValeur);
            } else {
                diff.champ("valeur", v.getValue(), nouvelleValeur);
            }
            if (!diff.estVide()) {
                v.setName(voulue.nom());
                v.setSecret(voulue.secret());
                v.setValue(nouvelleValeur);
                enregistrer(v);
                changements.variableModifiee(ancienNom, diff.resume());
            }
            ids[i] = v.getId();
        }
        for (int i = 0; i < voulues.size(); i++) {
            VariableVoulue voulue = voulues.get(i);
            if (voulue.existante() != null) {
                continue;
            }
            Variable v = new Variable();
            v.setScope(VariableScope.CHAIN);
            v.setScopeId(chain.getId());
            v.setName(voulue.nom());
            v.setValue(voulue.valeur());
            v.setSecret(voulue.secret());
            ids[i] = enregistrer(v).getId();
            changements.variableAjoutee(voulue.nom());
        }
        return List.of(ids);
    }

    /** Course avec une création par l'écran Variables : la contrainte unique devient un 409 (même règle). */
    private Variable enregistrer(Variable v) {
        try {
            return variableRepository.saveAndFlush(v);
        } catch (DataIntegrityViolationException e) {
            throw new ConflictException("Variable déjà définie : " + v.getName());
        }
    }

    // ---- Règle d'alerte ----

    /** Créée ou remplacée, jamais supprimée ; les drapeaux de dépassement déjà alertés sont sur les runs. */
    private void appliquerAlerte(Chain chain, RegleVoulue voulue, ChangementsDePublication changements) {
        AlertRule r = alertRuleRepository.findById(chain.getId()).orElseGet(AlertRule::new);
        boolean existait = r.getChainId() != null;
        ReglesDAlerte.Etat avant = ReglesDAlerte.Etat.de(r);
        r.setChainId(chain.getId());
        r.setOnFailure(voulue.onFailure());
        r.setOnOverrun(voulue.onOverrun());
        r.setOverrunFactor(voulue.facteur());
        r.setWebhookUrl(voulue.webhook());
        ReglesDAlerte.Etat apres = ReglesDAlerte.Etat.de(r);
        if (avant.differeDe(apres)) {
            alertRuleRepository.save(r);
            changements.regleDAlerte(avant.differences(apres));
        } else if (!existait) {
            alertRuleRepository.save(r);
            changements.regleDAlerteCreeeParDefaut();
        }
    }
}
