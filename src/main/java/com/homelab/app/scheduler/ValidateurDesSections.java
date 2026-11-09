package com.homelab.app.scheduler;

import com.homelab.app.domain.Calendar;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.TargetType;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.CalendarRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.scheduler.PlanDesSections.DeclencheurVoulu;
import com.homelab.app.scheduler.PlanDesSections.RegleVoulue;
import com.homelab.app.scheduler.PlanDesSections.VariableVoulue;
import com.homelab.app.web.DesignDto.AlertRuleDesign;
import com.homelab.app.web.DesignDto.DesignRequest;
import com.homelab.app.web.DesignDto.TriggerDesign;
import com.homelab.app.web.DesignDto.VariableDesign;
import com.homelab.app.web.DesignValidationException.Problem;
import com.homelab.app.web.ReglesDAlerte;
import com.homelab.app.web.ReglesDeDeclencheur;
import com.homelab.app.web.TriggerController.TriggerRequest;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Validation des sections déclencheurs, variables et règle d'alerte d'une publication, sans aucune écriture :
 * les problèmes s'ajoutent à ceux des étapes et des liens, pour une seule réponse 400. Chaque problème désigne
 * l'élément par sa position dans le corps ({@code trigger:<i>}, {@code variable:<i>}) ou {@code alertRule},
 * et le champ concerné. Les règles sont celles des écrans existants ({@link ReglesDeDeclencheur},
 * {@link VariableService}, {@link ReglesDAlerte}), appliquées sans les dupliquer.
 */
@Component
class ValidateurDesSections {

    /** Références des problèmes de section : interdites comme {@code ref} d'étape (pas de confusion côté front). */
    static final String REF_DECLENCHEUR = "trigger:";
    static final String REF_VARIABLE = "variable:";
    static final String REF_ALERTE = "alertRule";

    static boolean refReservee(String ref) {
        return ref.startsWith(REF_DECLENCHEUR) || ref.startsWith(REF_VARIABLE) || ref.equals(REF_ALERTE);
    }

    private final JobTriggerRepository triggerRepository;
    private final CalendarRepository calendarRepository;
    private final VariableRepository variableRepository;

    ValidateurDesSections(JobTriggerRepository triggerRepository, CalendarRepository calendarRepository,
                          VariableRepository variableRepository) {
        this.triggerRepository = triggerRepository;
        this.calendarRepository = calendarRepository;
        this.variableRepository = variableRepository;
    }

    PlanDesSections valider(Chain chain, DesignRequest req, List<Problem> problemes) {
        List<DeclencheurVoulu> declencheurs = req.triggers() == null ? null
                : validerDeclencheurs(chain, req.triggers(), problemes);
        List<VariableVoulue> variables = req.variables() == null ? null
                : validerVariables(chain, req.variables(), problemes);
        RegleVoulue alerte = req.alertRule() == null ? null : validerAlerte(req.alertRule(), problemes);
        return new PlanDesSections(declencheurs, variables, alerte);
    }

    // ---- Déclencheurs ----

    private List<DeclencheurVoulu> validerDeclencheurs(Chain chain, List<TriggerDesign> triggers,
                                                       List<Problem> problemes) {
        // verrouillés dès la lecture : état à jour (lastFiredAt) et moteur en attente jusqu'au commit
        Map<Long, JobTrigger> existants = triggerRepository.lockByTarget(TargetType.CHAIN, chain.getId()).stream()
                .collect(Collectors.toMap(JobTrigger::getId, Function.identity()));
        Set<Long> ids = new HashSet<>();
        List<DeclencheurVoulu> voulus = new ArrayList<>();
        for (int i = 0; i < triggers.size(); i++) {
            String ref = REF_DECLENCHEUR + i;
            TriggerDesign d = triggers.get(i);
            if (d == null || d.fields() == null) {
                problemes.add(new Problem(ref, "fields", "Le déclencheur n° " + (i + 1) + " n'a pas de champs"));
                continue;
            }
            int avant = problemes.size();
            JobTrigger existant = null;
            if (d.id() != null) {
                existant = existants.get(d.id());
                if (existant == null) {
                    problemes.add(new Problem(ref, "id", triggerRepository.existsById(d.id())
                            ? "Le déclencheur #" + d.id() + " ne cible pas cette chaîne : il ne peut pas être"
                            + " modifié depuis sa conception"
                            : "Déclencheur introuvable : " + d.id()));
                } else if (!ids.add(d.id())) {
                    problemes.add(new Problem(ref, "id", "Le déclencheur #" + d.id() + " est désigné deux fois"));
                }
            }
            TriggerRequest champs = d.fields();
            if (champs.targetId() != null && !champs.targetId().equals(chain.getId())) {
                problemes.add(new Problem(ref, "targetId", "Un déclencheur de la conception doit cibler cette"
                        + " chaîne (id " + chain.getId() + ") : cible " + champs.targetId() + " refusée"));
            }
            ReglesDeDeclencheur.verifier(champs)
                    .forEach(p -> problemes.add(new Problem(ref, p.champ(), p.message())));
            ReglesDeDeclencheur.Probleme cron = ReglesDeDeclencheur.verifierExpressionCron(champs);
            if (cron != null) {
                problemes.add(new Problem(ref, cron.champ(), cron.message()));
            }
            Calendar calendrier = null;
            if (champs.calendarId() != null) {
                calendrier = calendarRepository.findById(champs.calendarId()).orElse(null);
                if (calendrier == null) {
                    problemes.add(new Problem(ref, "calendarId", "Calendrier introuvable : " + champs.calendarId()));
                }
            }
            if (problemes.size() == avant) {
                voulus.add(new DeclencheurVoulu(existant, champs, calendrier));
            }
        }
        return voulus;
    }

    // ---- Variables ----

    private List<VariableVoulue> validerVariables(Chain chain, List<VariableDesign> variables,
                                                  List<Problem> problemes) {
        Map<Long, Variable> existantes = variableRepository
                .findByScopeAndScopeIdOrderByName(VariableScope.CHAIN, chain.getId()).stream()
                .collect(Collectors.toMap(Variable::getId, Function.identity(), (a, b) -> a, LinkedHashMap::new));
        Map<String, Variable> parNomActuel = existantes.values().stream()
                .collect(Collectors.toMap(Variable::getName, Function.identity()));
        Set<Long> gardees = variables.stream()
                .filter(v -> v != null && v.id() != null && existantes.containsKey(v.id()))
                .map(VariableDesign::id).collect(Collectors.toSet());
        Set<Long> ids = new HashSet<>();
        Map<String, Integer> nomsVoulus = new HashMap<>();
        List<VariableVoulue> voulues = new ArrayList<>();

        for (int i = 0; i < variables.size(); i++) {
            String ref = REF_VARIABLE + i;
            VariableDesign v = variables.get(i);
            if (v == null) {
                problemes.add(new Problem(ref, "variables", "La variable n° " + (i + 1) + " du corps est vide"));
                continue;
            }
            int avant = problemes.size();
            Variable existante = null;
            if (v.id() != null) {
                existante = existantes.get(v.id());
                if (existante == null) {
                    problemes.add(new Problem(ref, "id", variableRepository.existsById(v.id())
                            ? "La variable " + v.id() + " n'est pas une variable de cette chaîne"
                            : "Variable introuvable : " + v.id()));
                } else if (!ids.add(v.id())) {
                    problemes.add(new Problem(ref, "id", "La variable " + v.id() + " est désignée deux fois"));
                }
            }
            String nomInvalide = VariableService.problemeDeNom(v.name());
            if (nomInvalide != null) {
                problemes.add(new Problem(ref, "name", nomInvalide));
            } else if (nomsVoulus.putIfAbsent(v.name(), i) != null) {
                problemes.add(new Problem(ref, "name", "Variable « " + v.name() + " » en double dans la chaîne"));
            } else if (existante != null && !existante.getName().equals(v.name())) {
                // échange ou chaîne de renommages : la contrainte unique (portée, chaîne, nom) serait violée
                // en cours d'application ; refusé plutôt que de passer par des noms provisoires
                Variable porteuse = parNomActuel.get(v.name());
                if (porteuse != null && gardees.contains(porteuse.getId())) {
                    problemes.add(new Problem(ref, "name", "Le nom « " + v.name() + " » est encore porté par une"
                            + " autre variable gardée dans cette publication : renommer en deux publications"));
                }
            }
            boolean secret = Boolean.TRUE.equals(v.secret());
            String valeur = v.value();
            if (existante != null) {
                String retrait = VariableService.problemeDeRetraitDuSecret(existante.isSecret(), secret, valeur);
                if (retrait != null) {
                    problemes.add(new Problem(ref, "value", retrait));
                } else if (VariableService.valeurSecreteInchangee(existante.isSecret(), secret, valeur)) {
                    valeur = null;
                } else if (valeur == null) {
                    problemes.add(new Problem(ref, "value", "La valeur de la variable est obligatoire"));
                }
            } else if (valeur == null) {
                problemes.add(new Problem(ref, "value", "La valeur de la variable est obligatoire"));
            }
            if (problemes.size() == avant) {
                voulues.add(new VariableVoulue(existante, v.name(), valeur, secret));
            }
        }
        return voulues;
    }

    // ---- Règle d'alerte ----

    private static RegleVoulue validerAlerte(AlertRuleDesign a, List<Problem> problemes) {
        BigDecimal facteur = null;
        String webhook = null;
        try {
            facteur = ReglesDAlerte.validerFacteur(a.overrunFactor());
        } catch (IllegalArgumentException e) {
            problemes.add(new Problem(REF_ALERTE, "overrunFactor", e.getMessage()));
        }
        try {
            webhook = ReglesDAlerte.validerWebhook(a.webhookUrl());
        } catch (IllegalArgumentException e) {
            problemes.add(new Problem(REF_ALERTE, "webhookUrl", e.getMessage()));
        }
        return new RegleVoulue(Boolean.TRUE.equals(a.onFailure()), Boolean.TRUE.equals(a.onOverrun()), facteur,
                webhook);
    }
}
