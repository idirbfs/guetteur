package com.homelab.app.scheduler;

import com.homelab.app.agent.ValidationJobAgent;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.scheduler.PlanDePublication.ActionJob;
import com.homelab.app.scheduler.PlanDePublication.EtapeVoulue;
import com.homelab.app.scheduler.PlanDePublication.LienVoulu;
import com.homelab.app.scheduler.PlanDePublication.ModeJob;
import com.homelab.app.scheduler.SousChaineService.ProblemeGraphe;
import com.homelab.app.scheduler.SousChaineService.VueJob;
import com.homelab.app.web.DesignDto.DependencyDesign;
import com.homelab.app.web.DesignDto.DesignRequest;
import com.homelab.app.web.DesignDto.JobDesign;
import com.homelab.app.web.DesignDto.StepDesign;
import com.homelab.app.web.DesignValidationException;
import com.homelab.app.web.DesignValidationException.Problem;
import com.homelab.app.web.JobController.JobRequest;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Validation des étapes, jobs et liens d'une conception, sans aucune écriture : tous les problèmes sont
 * collectés, avec ceux des sections ({@link ValidateurDesSections}), puis renvoyés ensemble par
 * {@link ChainDesignService} ({@link DesignValidationException}, HTTP 400). Chaque problème désigne l'élément
 * fautif : {@code ref} de l'étape, ou {@code "fromRef>toRef"} pour un lien ; {@code field} = champ
 * concerné ({@code job.<champ>} pour un champ de job, {@code x} ou {@code y} pour une position).
 */
@Component
class ChainDesignValidator {

    /** Longueur des colonnes {@code chain_step.name} et {@code job.name}. */
    private static final int NOM_MAX = 128;

    /** Borne des coordonnées d'une boîte (valeur absolue) ; même valeur que la contrainte de la migration V10. */
    static final double POSITION_MAX = ChainDesignService.POSITION_MAX;

    private final ChainStepRepository stepRepository;
    private final JobRepository jobRepository;
    private final SousChaineService sousChaines;
    private final ValidationJobAgent validationAgent;
    private final LiensRessourcesJob liensRessources;
    private final SchedulerProperties properties;

    ChainDesignValidator(ChainStepRepository stepRepository, JobRepository jobRepository,
                         SousChaineService sousChaines, ValidationJobAgent validationAgent,
                         LiensRessourcesJob liensRessources, SchedulerProperties properties) {
        this.properties = properties;
        this.liensRessources = liensRessources;
        this.validationAgent = validationAgent;
        this.stepRepository = stepRepository;
        this.jobRepository = jobRepository;
        this.sousChaines = sousChaines;
    }

    /**
     * Vrai si la publication modifie réellement ce job existant en place : job désigné par id avec des
     * champs qui diffèrent de l'existant, et pas en copie. Renvoyer un job tel quel ne le modifie pas.
     */
    boolean modifieReellementUnJob(JobDesign job) {
        if (job == null || !job.modifieUnJobExistant()) {
            return false;
        }
        return jobRepository.findById(job.id())
                .map(j -> job.fields().differeDe(j) || liensRessources.differe(j.getId(), job.fields().ressources()))
                .orElse(false);
    }

    /**
     * Valide étapes, jobs et liens ; les problèmes trouvés s'ajoutent à {@code problemes} (l'appelant y joint
     * ceux des autres sections et lève une seule {@link DesignValidationException}). Le plan n'est utilisable
     * que si aucun problème n'a été ajouté.
     */
    PlanDePublication valider(Chain chain, DesignRequest req, List<Problem> problemes) {
        List<EtapeVoulue> etapes = validerEtapes(chain, req.steps(), problemes);
        List<LienVoulu> liens = validerLiens(etapes, req.dependencies(), problemes);
        detecterCycles(etapes, liens, problemes);
        validerSousChaines(chain, etapes, problemes);
        validerPortes(chain, etapes, liens, problemes);
        validerErreursApplication(chain, etapes, problemes);
        validerSimules(chain, etapes, problemes);
        return new PlanDePublication(etapes, liens);
    }

    // ---- Portes logiques ----

    /**
     * Étapes dont le job est une porte (GATE) : opérateur lisible et nombre de liens entrants adapté (NON : un seul ; les
     * autres : au moins deux). Les problèmes portent sur la {@code ref} de l'étape, champ {@code job.taskPayload}.
     */
    private void validerPortes(Chain chain, List<EtapeVoulue> etapes, List<LienVoulu> liens, List<Problem> problemes) {
        Map<String, Long> entrants = liens.stream().collect(Collectors.groupingBy(LienVoulu::toRef, Collectors.counting()));
        for (EtapeVoulue e : etapes) {
            VueJob vue = e.job() == null ? null : vueVoulue(chain, e.job());
            if (vue == null || vue.type() != JobType.GATE) {
                continue;
            }
            try {
                String probleme = PorteLogique.problemeArite(PorteLogique.lire(vue.payload()), entrants.getOrDefault(e.ref(), 0L).intValue());
                if (probleme != null) {
                    problemes.add(new Problem(e.ref(), "job.taskPayload", probleme));
                }
            } catch (IllegalArgumentException ex) {
                problemes.add(new Problem(e.ref(), "job.taskPayload", ex.getMessage()));
            }
        }
    }

    // ---- Erreur d'application ----

    /** Étapes dont le job est ERREUR_APPLICATION : payload {"message":…} obligatoire, 500 caractères au plus. */
    private void validerErreursApplication(Chain chain, List<EtapeVoulue> etapes, List<Problem> problemes) {
        for (EtapeVoulue e : etapes) {
            VueJob vue = e.job() == null ? null : vueVoulue(chain, e.job());
            if (vue == null || vue.type() != JobType.ERREUR_APPLICATION) {
                continue;
            }
            try {
                ErreurApplication.lireMessage(vue.payload());
            } catch (IllegalArgumentException ex) {
                problemes.add(new Problem(e.ref(), "job.taskPayload", ex.getMessage()));
            }
        }
    }

    // ---- Jobs simulés ----

    /** Étapes dont le job est SIMULE (tests de charge) : réglage actif et payload valide. */
    private void validerSimules(Chain chain, List<EtapeVoulue> etapes, List<Problem> problemes) {
        for (EtapeVoulue e : etapes) {
            VueJob vue = e.job() == null ? null : vueVoulue(chain, e.job());
            if (vue == null || vue.type() != JobType.SIMULE) {
                continue;
            }
            try {
                Simulation.verifierActive(properties.getSimulation().isEnabled());
                Simulation.lire(vue.payload());
            } catch (IllegalArgumentException ex) {
                problemes.add(new Problem(e.ref(), "job.taskPayload", ex.getMessage()));
            }
        }
    }

    // ---- Sous-chaînes ----

    /**
     * Étapes dont le job (tel qu'il sera après la publication) est SUB_CHAIN : payload, cible existante et
     * autorisée, puis graphe des sous-chaînes (cycle, profondeur) avec les arcs voulus de cette chaîne et les jobs
     * modifiés vus tels qu'ils seront (les autres chaînes qui les partagent sont contrôlées aussi). Les problèmes
     * portent sur la {@code ref} de l'étape fautive, champ {@code job.taskPayload}.
     */
    private void validerSousChaines(Chain chain, List<EtapeVoulue> etapes, List<Problem> problemes) {
        Map<String, VueJob> vues = new LinkedHashMap<>();
        for (EtapeVoulue e : etapes) {
            VueJob vue = e.job() == null ? null : vueVoulue(chain, e.job());
            if (vue != null && vue.type() == JobType.SUB_CHAIN) {
                vues.put(e.ref(), vue);
            }
        }
        if (vues.isEmpty()) {
            return; // retirer un arc ne peut pas créer de cycle : rien à contrôler (et pas de verrou du graphe)
        }
        sousChaines.verrouillerLeGraphe();
        Map<String, Long> cibleParRef = new LinkedHashMap<>();
        for (Map.Entry<String, VueJob> v : vues.entrySet()) {
            try {
                cibleParRef.put(v.getKey(),
                        sousChaines.controlerJobSansDroit(v.getValue().environment(), v.getValue().payload()).getId());
            } catch (SousChaineInvalide e) {
                problemes.add(new Problem(v.getKey(), "job.taskPayload", e.getMessage()));
            }
        }
        Map<Long, VueJob> surcharges = new HashMap<>();
        List<String> refsDeJobsModifies = new ArrayList<>();
        for (EtapeVoulue e : etapes) {
            if (e.job() != null && e.job().mode() == ModeJob.MODIFIER) {
                surcharges.put(e.job().existant().getId(), vueVoulue(chain, e.job()));
                refsDeJobsModifies.add(e.ref());
            }
        }
        Map<Long, Set<Long>> arcs = sousChaines.arcs(surcharges, chain.getId(), new HashSet<>(cibleParRef.values()));
        Set<Long> affectees = sousChaines.chainesUtilisant(surcharges.keySet());
        affectees.add(chain.getId());
        String premiereRef = vues.keySet().iterator().next();
        for (ProblemeGraphe p : sousChaines.problemes(arcs, affectees)) {
            if (p.chaineId().equals(chain.getId())) {
                List<String> refs = p.cibleId() == null ? List.of(premiereRef) : cibleParRef.entrySet().stream()
                        .filter(en -> en.getValue().equals(p.cibleId())).map(Map.Entry::getKey).toList();
                refs.forEach(ref -> problemes.add(new Problem(ref, "job.taskPayload", p.message())));
            } else {
                // une chaîne qui partage un job modifié : le problème est causé par la modification de ce job
                String ref = refsDeJobsModifies.isEmpty() ? premiereRef : refsDeJobsModifies.get(0);
                problemes.add(new Problem(ref, "job.taskPayload", "La modification de ce job partagé touche la chaîne « "
                        + sousChaines.nomDeChaine(p.chaineId()) + " » : " + p.message()));
            }
        }
    }

    /** Le job de l'étape tel qu'il sera après la publication (type, payload, application de rattachement). */
    private static VueJob vueVoulue(Chain chain, ActionJob action) {
        return switch (action.mode()) {
            case UTILISER -> VueJob.de(action.existant(), chain.getEnvironment());
            case CREER -> new VueJob(action.champs().type(), action.champs().taskPayload(), chain.getEnvironment());
            case MODIFIER, DUPLIQUER -> new VueJob(action.champs().type(), action.champs().taskPayload(),
                    chain.getEnvironment());
        };
    }

    // ---- Étapes ----

    private List<EtapeVoulue> validerEtapes(Chain chain, List<StepDesign> steps, List<Problem> problemes) {
        List<ChainStep> toutes = stepRepository.findByChainIdOrderByOrderHintAscNameAsc(chain.getId());
        Map<Long, ChainStep> actives = toutes.stream().filter(s -> !s.isRetired())
                .collect(Collectors.toMap(ChainStep::getId, Function.identity()));
        Set<Long> retirees = toutes.stream().filter(ChainStep::isRetired).map(ChainStep::getId)
                .collect(Collectors.toSet());
        Set<String> refs = new HashSet<>();
        Set<String> noms = new HashSet<>();
        Set<Long> ids = new HashSet<>();
        Map<Long, JobRequest> modifications = new HashMap<>();
        Set<String> nomsDeJobs = new HashSet<>();
        Map<Long, String> renommes = renommagesVoulus(steps);
        List<EtapeVoulue> etapes = new ArrayList<>();

        for (int i = 0; i < steps.size(); i++) {
            StepDesign step = steps.get(i);
            if (step == null) {
                problemes.add(new Problem(null, "steps", "L'étape n° " + (i + 1) + " du corps est vide"));
                continue;
            }
            String ref = step.ref();
            if (vide(ref)) {
                problemes.add(new Problem(null, "ref", "L'étape n° " + (i + 1) + " n'a pas de référence (ref)"));
            } else if (ValidateurDesSections.refReservee(ref)) {
                problemes.add(new Problem(ref, "ref", "La référence « " + ref + " » est réservée aux problèmes des"
                        + " sections (trigger:…, variable:…, alertRule) : choisir une autre référence d'étape"));
            } else if (!refs.add(ref)) {
                problemes.add(new Problem(ref, "ref", "Référence « " + ref + " » en double dans le corps"));
            }

            String nom = step.name() == null ? null : step.name().trim();
            if (vide(nom)) {
                problemes.add(new Problem(ref, "name", "Le nom de l'étape est obligatoire"));
            } else if (nom.length() > NOM_MAX) {
                problemes.add(new Problem(ref, "name", "Le nom de l'étape dépasse " + NOM_MAX + " caractères"));
            } else if (!noms.add(nom.toLowerCase(Locale.ROOT))) {
                problemes.add(new Problem(ref, "name", "Nom d'étape « " + nom + " » en double dans la chaîne"));
            }

            ChainStep existante = null;
            if (step.id() != null) {
                existante = actives.get(step.id());
                if (existante == null) {
                    problemes.add(new Problem(ref, "id", retirees.contains(step.id())
                            ? "L'étape " + step.id() + " est retirée : elle ne peut plus être modifiée"
                            : "L'étape " + step.id() + " n'appartient pas à cette chaîne"));
                } else if (!ids.add(step.id())) {
                    problemes.add(new Problem(ref, "id", "L'étape " + step.id() + " est désignée deux fois"));
                }
            }

            boolean positionValide = validerPosition(ref, step.x(), step.y(), problemes);
            ActionJob job = validerJob(chain, ref, step.job(), modifications, nomsDeJobs, renommes, problemes);
            // -0.0 + 0.0 = 0.0 : un zéro négatif ne doit pas passer pour un déplacement
            String consigne = step.consigne() == null ? null : step.consigne().strip();
            if (consigne != null && consigne.length() > CONSIGNE_MAX) {
                problemes.add(new Problem(ref, "consigne", "La consigne dépasse " + CONSIGNE_MAX + " caractères"));
            }
            String action = step.actionConseillee() == null ? null : step.actionConseillee().strip();
            if (action != null && !action.isEmpty() && !ACTIONS_CONSEILLEES.contains(action)) {
                problemes.add(new Problem(ref, "actionConseillee", "Geste conseillé inconnu : " + action
                        + " (permis : " + String.join(", ", ACTIONS_CONSEILLEES) + ")"));
            }
            etapes.add(new EtapeVoulue(ref, existante, nom, i, job,
                    positionValide && step.x() != null ? step.x() + 0.0 : null,
                    positionValide && step.y() != null ? step.y() + 0.0 : null, consigne, action));
        }
        return etapes;
    }

    static final int CONSIGNE_MAX = 2000;
    /** Gestes que la conception peut mettre en avant (ceux de l'écran Exploitation, hors prise en charge). */
    static final List<String> ACTIONS_CONSEILLEES =
            List.of("RELANCER", "LANCER", "REPRENDRE", "FORCER", "SAUTER", "RETENIR", "LIBERER", "ARRETER");

    /**
     * Position d'une boîte : les deux coordonnées absentes (inchangée) ou les deux présentes, finies, de
     * valeur absolue au plus {@link #POSITION_MAX}. Faux si un problème a été ajouté.
     */
    private boolean validerPosition(String ref, Double x, Double y, List<Problem> problemes) {
        if (x == null && y == null) {
            return true;
        }
        if (x == null || y == null) {
            problemes.add(new Problem(ref, x == null ? "x" : "y", "La position est incomplète : x et y vont"
                    + " ensemble (les deux absents = position inchangée)"));
            return false;
        }
        int avant = problemes.size();
        validerCoordonnee(ref, "x", x, problemes);
        validerCoordonnee(ref, "y", y, problemes);
        return problemes.size() == avant;
    }

    private void validerCoordonnee(String ref, String champ, double valeur, List<Problem> problemes) {
        if (!Double.isFinite(valeur)) {
            problemes.add(new Problem(ref, champ, "La coordonnée " + champ + " doit être un nombre fini"
                    + " (ni NaN ni infini)"));
        } else if (Math.abs(valeur) > POSITION_MAX) {
            problemes.add(new Problem(ref, champ, "La coordonnée " + champ + " doit être comprise entre -"
                    + (long) POSITION_MAX + " et " + (long) POSITION_MAX + " (reçu " + valeur + ")"));
        }
    }

    /** Décide ce que la publication fait du job de l'étape (voir {@link ModeJob}) ; nul si invalide. */
    private ActionJob validerJob(Chain chain, String ref, JobDesign design, Map<Long, JobRequest> modifications,
                                 Set<String> nomsDeJobs, Map<Long, String> renommes, List<Problem> problemes) {
        if (design == null || (design.id() == null && design.fields() == null)) {
            problemes.add(new Problem(ref, "job",
                    "L'étape doit avoir un job (id d'un job existant ou champs d'un nouveau job)"));
            return null;
        }
        JobRequest champs = design.fields();
        boolean champsValides = champs == null || validerChamps(chain, ref, champs, problemes);
        Job existant = null;
        if (design.id() != null) {
            existant = jobRepository.findById(design.id()).orElse(null);
            if (existant == null) {
                problemes.add(new Problem(ref, "job.id", "Job introuvable : " + design.id()));
                return null;
            }
            if (!chain.getId().equals(existant.getChainId())) {
                // un job appartient à une seule application : une étape ne vise que les jobs de sa propre chaîne
                problemes.add(new Problem(ref, "job.id", "Le job « " + existant.getName()
                        + " » appartient à une autre application : une étape ne peut utiliser que les jobs de sa propre application"));
                return null;
            }
        }
        if (champs == null) {
            return new ActionJob(ModeJob.UTILISER, existant, null);
        }
        if (!champsValides) {
            return null;
        }
        if (existant == null) {
            if (nomDeJobPris(chain, champs.name(), null, nomsDeJobs, renommes)) {
                problemes.add(new Problem(ref, "job.name", "Un job « " + champs.name()
                        + " » existe déjà dans cette application : choisir un autre nom ou utiliser ce job"));
                return null;
            }
            return new ActionJob(ModeJob.CREER, null, champs);
        }
        if (!champs.differeDe(existant) && !liensRessources.differe(existant.getId(), champs.ressources())) {
            // renvoyé tel quel : ce n'est pas une modification (ni confirmation ni copie nécessaire)
            return new ActionJob(ModeJob.UTILISER, existant, null);
        }
        if (Boolean.TRUE.equals(design.duplicate())) {
            // « dupliquer pour cette étape » : copie même si aucune autre chaîne n'utilise le job (il peut
            // servir à d'autres étapes de cette chaîne, qui ne doivent pas changer)
            return new ActionJob(ModeJob.DUPLIQUER, existant, champs);
        }
        if (!modifications.containsKey(existant.getId()) && !champs.name().equalsIgnoreCase(existant.getName())
                && nomDeJobPris(chain, champs.name(), existant, nomsDeJobs, renommes)) {
            problemes.add(new Problem(ref, "job.name", "Un job « " + champs.name()
                    + " » existe déjà dans cette application : choisir un autre nom"));
            return null;
        }
        JobRequest deja = modifications.putIfAbsent(existant.getId(), champs);
        if (deja != null && !deja.equals(champs)) {
            problemes.add(new Problem(ref, "job", "Le job « " + existant.getName()
                    + " » est modifié de deux façons différentes dans la même publication"));
            return null;
        }
        return new ActionJob(ModeJob.MODIFIER, existant, champs);
    }

    /** Nom (insensible à la casse) déjà porté par un autre job de la chaîne, ou déjà voulu par un autre job de cette conception. */
    private boolean nomDeJobPris(Chain chain, String nom, Job sauf, Set<String> nomsDeJobs, Map<Long, String> renommes) {
        if (!nomsDeJobs.add(nom.toLowerCase(Locale.ROOT))) {
            return true;
        }
        // état final voulu : un job de la chaîne qui porte ce nom mais en change dans cette publication le libère
        return jobRepository.findByChainIdOrderByName(chain.getId()).stream()
                .anyMatch(j -> j.getName().equalsIgnoreCase(nom) && (sauf == null || !j.getId().equals(sauf.getId()))
                        && !(renommes.containsKey(j.getId()) && !renommes.get(j.getId()).equalsIgnoreCase(nom)));
    }

    /** Nom final voulu des jobs existants modifiés en place par cette publication (hors duplication, qui crée un autre job). */
    private static Map<Long, String> renommagesVoulus(List<StepDesign> steps) {
        Map<Long, String> r = new HashMap<>();
        for (StepDesign st : steps) {
            JobDesign d = st == null ? null : st.job();
            if (d != null && d.id() != null && d.fields() != null && d.fields().name() != null
                    && !Boolean.TRUE.equals(d.duplicate())) {
                r.putIfAbsent(d.id(), d.fields().name());
            }
        }
        return r;
    }

    /** Mêmes règles que {@code JobRequest} (annotations de validation), en problèmes lisibles. */
    private boolean validerChamps(Chain chain, String ref, JobRequest f, List<Problem> problemes) {
        int avant = problemes.size();
        if (vide(f.name())) {
            problemes.add(new Problem(ref, "job.name", "Le nom du job est obligatoire"));
        } else if (f.name().length() > NOM_MAX) {
            problemes.add(new Problem(ref, "job.name", "Le nom du job dépasse " + NOM_MAX + " caractères"));
        }
        if (f.type() == null) {
            problemes.add(new Problem(ref, "job.type", "Le type du job est obligatoire ("
                    + java.util.Arrays.stream(com.homelab.app.domain.JobType.values()).map(Enum::name)
                            .collect(java.util.stream.Collectors.joining(", ")) + ")"));
        }
        if (f.timeoutSeconds() != null && f.timeoutSeconds() < 1) {
            problemes.add(new Problem(ref, "job.timeoutSeconds", "Le délai maximal doit être d'au moins 1 seconde"));
        }
        String sorties = com.homelab.app.scheduler.run.sorties.DeclarationDeSorties.premierProbleme(f.sorties());
        if (sorties != null) {
            problemes.add(new Problem(ref, "job.sorties", sorties));
        }
        if (f.retryCount() != null && f.retryCount() < 0) {
            problemes.add(new Problem(ref, "job.retryCount", "Le nombre de tentatives ne peut pas être négatif"));
        }
        if (f.retryDelaySeconds() != null && f.retryDelaySeconds() < 0) {
            problemes.add(new Problem(ref, "job.retryDelaySeconds",
                    "Le délai entre tentatives ne peut pas être négatif"));
        }
        if (f.priorite() != null && (f.priorite() < com.homelab.app.web.JobController.PRIORITE_MIN
                || f.priorite() > com.homelab.app.web.JobController.PRIORITE_MAX)) {
            problemes.add(new Problem(ref, "job.priorite", "La priorité doit être comprise entre "
                    + com.homelab.app.web.JobController.PRIORITE_MIN + " et " + com.homelab.app.web.JobController.PRIORITE_MAX));
        }
        for (String probleme : liensRessources.problemes(chain.getEnvironmentId(), f.ressources())) {
            problemes.add(new Problem(ref, "job.ressources", probleme));
        }
        if (f.type() != null) { // type absent : déjà signalé
            String agent = validationAgent.problemeAgent(f.type(), f.agentId());
            if (agent != null) {
                problemes.add(new Problem(ref, "job.agentId", agent));
            }
            String payload = validationAgent.problemePayload(f.type(), f.taskPayload());
            if (payload != null) {
                problemes.add(new Problem(ref, "job.taskPayload", payload));
            }
        }
        return problemes.size() == avant;
    }

    // ---- Liens ----

    private List<LienVoulu> validerLiens(List<EtapeVoulue> etapes, List<DependencyDesign> deps,
                                         List<Problem> problemes) {
        Set<String> refs = etapes.stream().map(EtapeVoulue::ref).filter(r -> !vide(r)).collect(Collectors.toSet());
        Set<String> paires = new HashSet<>();
        List<LienVoulu> liens = new ArrayList<>();
        for (int i = 0; i < deps.size(); i++) {
            DependencyDesign d = deps.get(i);
            if (d == null) {
                problemes.add(new Problem(null, "dependencies", "Le lien n° " + (i + 1) + " du corps est vide"));
                continue;
            }
            String cle = cle(d.fromRef(), d.toRef());
            boolean valide = true;
            if (vide(d.fromRef()) || !refs.contains(d.fromRef())) {
                problemes.add(new Problem(cle, "fromRef", "Lien « " + cle + " » : l'étape de départ « "
                        + d.fromRef() + " » est inconnue"));
                valide = false;
            }
            if (vide(d.toRef()) || !refs.contains(d.toRef())) {
                problemes.add(new Problem(cle, "toRef", "Lien « " + cle + " » : l'étape d'arrivée « "
                        + d.toRef() + " » est inconnue"));
                valide = false;
            }
            if (valide && d.fromRef().equals(d.toRef())) {
                problemes.add(new Problem(cle, null, "Une étape ne peut pas dépendre d'elle-même"));
                valide = false;
            }
            if (valide && !paires.add(cle)) {
                problemes.add(new Problem(cle, null, "Lien « " + cle + " » en double dans le corps"));
                valide = false;
            }
            if (valide) {
                liens.add(new LienVoulu(d.fromRef(), d.toRef(),
                        d.condition() == null ? DependencyCondition.ON_SUCCESS : d.condition()));
            }
        }
        return liens;
    }

    /**
     * Parcours en profondeur du graphe voulu, dans l'ordre du corps : chaque lien qui revient sur une
     * étape en cours de parcours ferme un cycle et est signalé (avec le chemin, en noms d'étapes).
     */
    private void detecterCycles(List<EtapeVoulue> etapes, List<LienVoulu> liens, List<Problem> problemes) {
        Map<String, String> noms = new HashMap<>();
        Map<String, List<LienVoulu>> sortants = new LinkedHashMap<>();
        for (EtapeVoulue e : etapes) {
            if (!vide(e.ref())) {
                noms.putIfAbsent(e.ref(), vide(e.nom()) ? e.ref() : e.nom());
                sortants.putIfAbsent(e.ref(), new ArrayList<>());
            }
        }
        liens.forEach(l -> sortants.get(l.fromRef()).add(l));
        Map<String, Integer> etat = new HashMap<>(); // absent = non visité, 1 = en cours, 2 = terminé
        List<String> chemin = new ArrayList<>();
        for (String ref : sortants.keySet()) {
            if (!etat.containsKey(ref)) {
                parcourir(ref, sortants, etat, chemin, noms, problemes);
            }
        }
    }

    private void parcourir(String ref, Map<String, List<LienVoulu>> sortants, Map<String, Integer> etat,
                           List<String> chemin, Map<String, String> noms, List<Problem> problemes) {
        etat.put(ref, 1);
        chemin.add(ref);
        for (LienVoulu l : sortants.get(ref)) {
            Integer cible = etat.get(l.toRef());
            if (cible == null) {
                parcourir(l.toRef(), sortants, etat, chemin, noms, problemes);
            } else if (cible == 1) {
                String boucle = chemin.subList(chemin.indexOf(l.toRef()), chemin.size()).stream()
                        .map(noms::get).collect(Collectors.joining(" → ")) + " → " + noms.get(l.toRef());
                problemes.add(new Problem(cle(l.fromRef(), l.toRef()), null,
                        "Ce lien fermerait un cycle : " + boucle));
            }
        }
        chemin.remove(chemin.size() - 1);
        etat.put(ref, 2);
    }

    private static String cle(String fromRef, String toRef) {
        return fromRef + ">" + toRef;
    }

    private static boolean vide(String s) {
        return s == null || s.isBlank();
    }
}
