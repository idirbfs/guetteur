package com.homelab.app.scheduler;

import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainVersion;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.ChainVersionRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.web.AppAuth;
import com.homelab.app.web.ConflictException;
import com.homelab.app.web.DesignDto.DesignRequest;
import com.homelab.app.web.DesignDto.DesignResult;
import com.homelab.app.web.DesignDto.StepDesign;
import com.homelab.app.web.DesignDto.JobDesign;
import com.homelab.app.web.DesignDto.StepRef;
import com.homelab.app.web.JobController.JobRequest;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.JobType;
import com.homelab.app.web.VersionDto.RestoreRequest;
import com.homelab.app.web.VersionDto.RestoreResult;
import com.homelab.app.web.DesignValidationException;
import com.homelab.app.web.DesignValidationException.Problem;
import com.homelab.app.web.OperatorIdentity;
import com.homelab.app.web.ResourceNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Publication atomique de la conception d'une chaîne : l'état voulu est appliqué en une seule
 * transaction, ou pas du tout. Ordre des gardes : chargement, droits, verrou de version (CAS),
 * puis refus si une production concernée est en cours, sauf pour une publication qui ne fait que déplacer des
 * boîtes (voir ci-dessous) ; ensuite
 * validation complète du corps ({@link ChainDesignValidator} pour étapes, jobs et liens,
 * {@link ValidateurDesSections} pour déclencheurs, variables et règle d'alerte) et seulement alors
 * application ({@link ChainDesignApplier}, puis {@link ApplicateurDesSections}, sous le même verrou de chaîne).
 * Un corps qui ne porte que des sections ({@code DesignRequest.etapesInchangees()}) laisse étapes et liens
 * tels quels.
 * Toute exception annule la transaction, y compris l'incrément de version déjà fait par le CAS.
 * Dans la même transaction, après l'application : instantané immuable de la version publiée
 * ({@code chain_version}, voir {@link ChainSnapshotService}) puis une entrée d'audit
 * {@code PUBLISH_CHAIN_DESIGN} listant les changements réels. Une publication en échec ne laisse ni l'un
 * ni l'autre.
 * <p>
 * <b>Déplacements seuls</b> ({@link DetecteurDeDeplacements}) : un corps sans section dont le seul effet est de
 * changer des positions de boîtes n'est pas refusé pendant une production (le moteur ne lit pas les
 * positions), incrémente {@code chain.version} (la détection de version périmée reste cohérente), n'écrit
 * pas d'instantané (ce n'est pas une version de conception) et s'inscrit à l'audit comme
 * {@code MOVE_CHAIN_STEPS}. Voir {@code docs/superpowers/specs/2026-11-09-placement-libre-design.md}.
 * {@link #restaurer} republie l'état d'une version antérieure par ce même chemin (nouvelle version,
 * audit {@code RESTORE_CHAIN_VERSION}).
 */
@Service
public class ChainDesignService {

    /** Statuts non terminaux d'une production : le moteur relit la conception en direct. */
    static final List<ProductionStatus> EN_COURS = List.of(ProductionStatus.PENDING, ProductionStatus.RUNNING);

    /** Longueurs des colonnes {@code chain_version.comment} et {@code chain_version.who} / {@code audit_log.who}. */
    static final int COMMENTAIRE_MAX = 500;
    static final int AUTEUR_MAX = 64;

    private final ChainRepository chainRepository;
    private final ApplicationRepository applicationRepository;
    private final ChainStepRepository stepRepository;
    private final JobRepository jobRepository;
    private final ProductionRepository productionRepository;
    private final AppAuth auth;
    private final ChainDesignValidator validator;
    private final ChainDesignApplier applier;
    private final ValidateurDesSections validateurDesSections;
    private final ApplicateurDesSections applicateurDesSections;
    private final ChainSnapshotService snapshots;
    private final DetecteurDeDeplacements deplacements;
    private final ChainVersionRepository versionRepository;
    private final AuditService audit;
    private final ClockService clock;
    private final ObjectMapper json;
    private final ReconstructeurDeConception reconstructeur;
    private final SchedulerProperties properties;

    public ChainDesignService(ChainRepository chainRepository, ChainStepRepository stepRepository,
                              JobRepository jobRepository, ProductionRepository productionRepository,
                              AppAuth auth, ChainDesignValidator validator, ChainDesignApplier applier,
                              ValidateurDesSections validateurDesSections,
                              ApplicateurDesSections applicateurDesSections, ChainSnapshotService snapshots,
                              DetecteurDeDeplacements deplacements, ChainVersionRepository versionRepository,
                              AuditService audit, ClockService clock, ObjectMapper json,
                              ReconstructeurDeConception reconstructeur,
                              ApplicationRepository applicationRepository, SchedulerProperties properties) {
        this.properties = properties;
        this.applicationRepository = applicationRepository;
        this.reconstructeur = reconstructeur;
        this.snapshots = snapshots;
        this.deplacements = deplacements;
        this.versionRepository = versionRepository;
        this.audit = audit;
        this.clock = clock;
        this.json = json;
        this.chainRepository = chainRepository;
        this.stepRepository = stepRepository;
        this.jobRepository = jobRepository;
        this.productionRepository = productionRepository;
        this.auth = auth;
        this.validator = validator;
        this.applier = applier;
        this.validateurDesSections = validateurDesSections;
        this.applicateurDesSections = applicateurDesSections;
    }

    /**
     * Publication directe. Refusée (403) quand la proposition est obligatoire
     * ({@code scheduler.publication.proposition-obligatoire}, défaut vrai), même pour un administrateur : la conception se
     * propose puis se met en production depuis les MEPs ({@link #publierViaProposition}).
     */
    @Transactional
    public DesignResult publish(Long chainId, DesignRequest req, String who) {
        if (properties.getPublication().isPropositionObligatoire()) {
            throw new org.springframework.security.access.AccessDeniedException(
                    "La publication directe est désactivée : proposez la conception (« Proposer pour la production »), "
                            + "elle sera vérifiée puis mise en production depuis les MEPs");
        }
        return publierViaProposition(chainId, req, who);
    }

    /**
     * Valide une conception sans rien écrire (étapes, liens, sections) : même validation que la publication, sans verrou,
     * sans changement de version ni audit. Sert à proposer (import, promotion) sans publier ; réservé à {@code CHAINE:WRITE}.
     * Les droits propres à la mise en production (MEP, jobs, sections) sont exigés au moment de publier.
     */
    @Transactional(readOnly = true)
    public void validerSansEcrire(Long chainId, DesignRequest req) {
        Chain chain = chainRepository.findById(chainId)
                .orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + chainId));
        auth.assertDroit(chain, TypeDroit.CHAINE, ActionDroit.WRITE);
        List<Problem> problemes = new ArrayList<>();
        if (!req.etapesInchangees()) {
            validator.valider(chain, req, problemes);
        }
        validateurDesSections.valider(chain, req, problemes);
        if (!problemes.isEmpty()) {
            throw new DesignValidationException(problemes);
        }
    }

    /** Publication issue d'une proposition vérifiée (droits, version attendue, validation et écriture inchangés). */
    @Transactional
    public DesignResult publierViaProposition(Long chainId, DesignRequest req, String who) {
        Chain chain = chainRepository.findById(chainId)
                .orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + chainId));
        auth.assertDroit(chain, TypeDroit.CHAINE, ActionDroit.WRITE);
        // publier = mettre en production : droit MEP (sans lui, on propose seulement)
        auth.assertDroit(chain, TypeDroit.MEP, ActionDroit.EXECUTE);
        // sans JOB:READ le front ne reçoit pas les payloads : un payload absent veut dire « inchangé »
        req = reinjecterPayloadsMasques(chain, req);
        verifierDroitsDesSections(chain, req);
        if (req.version() == null) {
            throw new DesignValidationException(List.of(
                    new Problem(null, "version", "La version attendue de la chaîne est obligatoire")));
        }
        if (req.comment() != null && req.comment().length() > COMMENTAIRE_MAX) {
            throw new DesignValidationException(List.of(new Problem(null, "comment",
                    "Le commentaire de version dépasse " + COMMENTAIRE_MAX + " caractères")));
        }

        // Verrou de version dès que le corps a une version et un commentaire valides (sinon 400 ci-dessus) :
        // une version périmée donne alors 409 « modifiée ailleurs » avant toute autre vérification, et la
        // ligne de la chaîne reste verrouillée jusqu'au commit (publications sérialisées).
        long nouvelleVersion = verrouiller(chain, req.version());

        // Production en cours : refus 409, sauf pour une publication qui ne fait que déplacer des boîtes (le
        // moteur ne lit jamais les positions). Une section présente = publication normale, refusée sans même
        // valider ; sinon les étapes sont validées (lectures seules) pour classer le corps avant de décider.
        Optional<Production> enCours = premiereEnCours(chain.getId());
        if (enCours.isPresent() && sectionsPresentes(req)) {
            throw refusProductionEnCours(chain, enCours.get());
        }

        Appliquee appliquee = validerEtAppliquer(chain, req, enCours);

        String auteur = auteur(who);
        String commentaire = req.comment() == null || req.comment().isBlank() ? null : req.comment();
        ChangementsDePublication changements = appliquee.changements();
        if (appliquee.deplacementsSeuls()) {
            // Garde-fou : la classification et l'applicateur doivent s'accorder. Sinon du contenu aurait été
            // publié sans la garde 409 : on annule tout.
            if (changements.aDesChangements() || !changements.aDesDeplacements()) {
                throw new IllegalStateException("Publication classée « déplacements seuls » mais l'application a"
                        + " changé du contenu : " + changements.libelles());
            }
            // Ni instantané (pas une version de conception) ni PUBLISH_CHAIN_DESIGN : une trace à part.
            audit.record("MOVE_CHAIN_STEPS", "chain " + chainId, auteur,
                    detailsDAudit(req.version(), nouvelleVersion, changements.libellesDeDeplacement(), commentaire));
            return new DesignResult(nouvelleVersion, appliquee.etapes(), appliquee.ids().declencheurs(),
                    appliquee.ids().variables());
        }

        // Instantané puis audit, dans la même transaction : tout ou rien avec l'application.
        enregistrerVersion(chainId, nouvelleVersion, auteur, commentaire);
        audit.record("PUBLISH_CHAIN_DESIGN", "chain " + chainId, auteur,
                detailsDAudit(req.version(), nouvelleVersion, changements.libellesDePublication(), null));
        return new DesignResult(nouvelleVersion, appliquee.etapes(), appliquee.ids().declencheurs(),
                appliquee.ids().variables());
    }

    /**
     * Publication : une section présente exige le droit d'écriture de son type, même sans changement (les jobs, et
     * toute section modifiée par un retour arrière, sont contrôlés après application sur ce qui a changé).
     */
    private void verifierDroitsDesSections(Chain chain, DesignRequest req) {
        if (req.triggers() != null) {
            auth.assertDroit(chain, TypeDroit.DECLENCHEUR, ActionDroit.WRITE);
        }
        if (req.variables() != null) {
            auth.assertDroit(chain, TypeDroit.VARIABLE, ActionDroit.WRITE);
        }
        if (req.alertRule() != null) {
            auth.assertDroit(chain, TypeDroit.ALERTE, ActionDroit.WRITE);
        }
        verifierDroitsDesJobs(chain, req);
    }

    /**
     * Droits exigés avant toute validation ou écriture : {@code JOB:WRITE} si un job est créé, dupliqué ou
     * réellement modifié (un job renvoyé tel quel n'en exige pas), {@code CHAINE:READ} sur l'application cible
     * de chaque étape SUB_CHAIN (403 et non 400 : le droit manquant est nommé).
     */
    private void verifierDroitsDesJobs(Chain chain, DesignRequest req) {
        boolean jobEcrit = false;
        boolean codeEcrit = false;
        for (StepDesign step : req.steps()) {
            JobDesign job = step == null ? null : step.job();
            if (job == null) {
                continue;
            }
            if (job.fields() != null && (job.id() == null || Boolean.TRUE.equals(job.duplicate())
                    || validator.modifieReellementUnJob(job))) {
                jobEcrit = true;
                // le type voulu OU l'ancien type du job est un type de code : droit dédié en plus de JOB:WRITE
                Job existant = job.id() == null ? null : jobRepository.findById(job.id()).orElse(null);
                if ((job.fields().type() != null && job.fields().type().executeDuCode())
                        || (existant != null && existant.getType().executeDuCode())) {
                    codeEcrit = true;
                }
            }
        }
        if (jobEcrit) {
            auth.assertDroit(chain, TypeDroit.JOB, ActionDroit.WRITE);
        }
        if (codeEcrit) {
            auth.assertDroit(chain, TypeDroit.JOB, ActionDroit.EXECUTE_CODE);
        }
        for (StepDesign step : req.steps()) {
            JobDesign job = step == null ? null : step.job();
            if (job == null) {
                continue;
            }
            // une étape SUB_CHAIN inchangée (même job, même cible) ne revérifie pas sa cible : déplacer des boîtes
            // reste possible ; seules une étape nouvelle ou dont la cible change sont contrôlées
            Application cible = applicationCibleDeSousChaine(chain, job);
            if (cible != null && ciblesChangee(step, job, cible)) {
                Chain chaineCible = chaineCibleDeSousChaine(job);
                if (chaineCible != null) {
                    auth.assertDroit(chaineCible, TypeDroit.CHAINE, ActionDroit.READ); // règle (a, b) de la chaîne désignée
                } else {
                    // cible désignée par nom dans une application héritée : au moins une chaîne de ce nom, lisible
                    String nom = nomChaineCible(chain, job);
                    List<Chain> homonymes = nom == null ? List.of() : chainRepository.findByApplicationIdAndName(cible.getId(), nom);
                    if (homonymes.stream().noneMatch(c -> auth.possede(c, TypeDroit.CHAINE, ActionDroit.READ))) {
                        auth.assertDroit(homonymes.isEmpty() ? null : homonymes.get(0), TypeDroit.CHAINE, ActionDroit.READ);
                    }
                }
            }
        }
    }

    /** Vrai si l'étape est nouvelle, ou si son job est nouveau/dupliqué, ou si la cible diffère de l'actuelle. */
    private boolean ciblesChangee(StepDesign step, JobDesign job, Application cible) {
        if (step.id() == null || job.id() == null || Boolean.TRUE.equals(job.duplicate())) {
            return true;
        }
        Job existant = jobRepository.findById(job.id()).orElse(null);
        if (existant == null || existant.getType() != JobType.SUB_CHAIN) {
            return true;
        }
        try {
            SousChaineCible actuelle = SousChaineCible.analyser(existant.getTaskPayload());
            Application actuelleApp;
            if (actuelle.chainId() != null) {
                actuelleApp = chainRepository.findById(actuelle.chainId()).map(Chain::getApplication).orElse(null);
            } else {
                actuelleApp = actuelle.application() == null ? existant.getApplication()
                        : applicationRepository.findByCode(actuelle.application()).orElse(null);
            }
            return actuelleApp == null || !actuelleApp.getId().equals(cible.getId());
        } catch (SousChaineInvalide e) {
            return true;
        }
    }

    /** Application de la chaîne visée par le job SUB_CHAIN voulu de l'étape ; null si autre type ou irrésoluble. */
    /** Chaîne désignée par {@code chainId} dans le payload d'une étape SUB_CHAIN (nul si désignée par son nom ou introuvable). */
    private Chain chaineCibleDeSousChaine(JobDesign job) {
        String payload = job.fields() != null ? job.fields().taskPayload()
                : job.id() == null ? null : jobRepository.findById(job.id()).map(Job::getTaskPayload).orElse(null);
        if (payload == null) {
            return null;
        }
        try {
            SousChaineCible cible = SousChaineCible.analyser(payload);
            return cible.chainId() == null ? null : chainRepository.findById(cible.chainId()).orElse(null);
        } catch (SousChaineInvalide e) {
            return null;
        }
    }

    /** Nom de la chaîne visée par un job SUB_CHAIN désigné par nom ; nul si le payload est invalide ou désigne un identifiant. */
    private String nomChaineCible(Chain chain, JobDesign job) {
        Job existant = job.id() == null ? null : jobRepository.findById(job.id()).orElse(null);
        String payload = job.fields() != null ? job.fields().taskPayload() : existant == null ? null : existant.getTaskPayload();
        if (payload == null) {
            return null;
        }
        try {
            return SousChaineCible.analyser(payload).chain();
        } catch (SousChaineInvalide e) {
            return null;
        }
    }

    private Application applicationCibleDeSousChaine(Chain chain, JobDesign job) {
        JobType type;
        String payload;
        Application appDuJob;
        Job existant = job.id() == null ? null : jobRepository.findById(job.id()).orElse(null);
        if (job.fields() != null) {
            type = job.fields().type();
            payload = job.fields().taskPayload();
            appDuJob = existant != null && !Boolean.TRUE.equals(job.duplicate())
                    ? existant.getApplication() : chain.getApplication();
        } else if (existant != null) {
            type = existant.getType();
            payload = existant.getTaskPayload();
            appDuJob = existant.getApplication();
        } else {
            return null;
        }
        if (type != JobType.SUB_CHAIN) {
            return null;
        }
        try {
            SousChaineCible cible = SousChaineCible.analyser(payload);
            if (cible.chainId() != null) {
                return chainRepository.findById(cible.chainId()).map(Chain::getApplication).orElse(null);
            }
            return cible.application() == null ? appDuJob
                    : applicationRepository.findByCode(cible.application()).orElse(null);
        } catch (SousChaineInvalide e) {
            return null; // payload invalide : la validation répondra 400
        }
    }

    /**
     * Sans {@code JOB:READ}, un job existant renvoyé avec un payload nul garde son payload (la lecture le masque :
     * ce que le front renvoie n'est pas une demande d'effacement).
     */
    private DesignRequest reinjecterPayloadsMasques(Chain chain, DesignRequest req) {
        if (req.etapesInchangees() || auth.possede(chain, TypeDroit.JOB, ActionDroit.READ)) {
            return req;
        }
        boolean change = false;
        List<StepDesign> steps = new ArrayList<>();
        for (StepDesign s : req.steps()) {
            JobDesign j = s == null ? null : s.job();
            if (j != null && j.id() != null && j.fields() != null && j.fields().taskPayload() == null) {
                Job existant = jobRepository.findById(j.id()).orElse(null);
                if (existant != null && existant.getTaskPayload() != null) {
                    JobRequest f = j.fields();
                    JobRequest garde = new JobRequest(f.applicationId(), f.name(), f.description(), f.type(),
                            existant.getTaskPayload(), f.timeoutSeconds(), f.retryCount(), f.retryDelaySeconds(),
                            f.enabled(), f.agentId(), f.propagerErreur(), f.priorite(), f.ressources(), f.sorties());
                    s = new StepDesign(s.ref(), s.id(), s.name(),
                            new JobDesign(j.id(), garde, j.confirmShared(), j.duplicate()), s.x(), s.y());
                    change = true;
                }
            }
            steps.add(s);
        }
        if (!change) {
            return req;
        }
        return new DesignRequest(req.version(), req.comment(), steps, req.dependencies(),
                req.triggers(), req.variables(), req.alertRule());
    }

    private static boolean sectionsPresentes(DesignRequest req) {
        return req.triggers() != null || req.variables() != null || req.alertRule() != null;
    }

    /**
     * Retour arrière : republie l'état de la version {@code numero} comme NOUVELLE version de la chaîne (la
     * version courante + 1 ; l'historique n'est jamais réécrit). Mêmes gardes et même ordre que
     * {@link #publish} : chargement, droits (écriture), version source (404), version attendue et
     * options (400), verrou de version (409), refus si une production est en cours (409) ; l'état voulu est
     * ensuite reconstruit sous verrou ({@link ReconstructeurDeConception}) puis validé et appliqué par les mêmes
     * validateurs et applicateurs que la publication, dans la même transaction. Audit
     * {@code RESTORE_CHAIN_VERSION} avec la version source ; ni secret, ni payload, ni webhook.
     */
    @Transactional
    public RestoreResult restaurer(Long chainId, Long numero, RestoreRequest req, String who) {
        Chain chain = chainRepository.findById(chainId)
                .orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + chainId));
        auth.assertDroit(chain, TypeDroit.CHAINE, ActionDroit.WRITE);
        auth.assertDroit(chain, TypeDroit.MEP, ActionDroit.EXECUTE);
        ChainVersion source = versionRepository.findByChainIdAndNumero(chainId, numero)
                .orElseThrow(() -> new ResourceNotFoundException("Version " + numero + " introuvable pour la chaîne "
                        + chainId));
        RestoreRequest demande = req == null ? new RestoreRequest(null, null, null, null) : req;
        if (demande.version() == null) {
            throw new DesignValidationException(List.of(
                    new Problem(null, "version", "La version courante attendue de la chaîne est obligatoire")));
        }
        if (demande.comment() != null && demande.comment().length() > COMMENTAIRE_MAX) {
            throw new DesignValidationException(List.of(new Problem(null, "comment",
                    "Le commentaire de version dépasse " + COMMENTAIRE_MAX + " caractères")));
        }
        ReconstructeurDeConception.JobsPartages politique = ReconstructeurDeConception.JobsPartages
                .de(demande.sharedJobs());
        if (politique == null) {
            throw new DesignValidationException(List.of(new Problem(null, "sharedJobs",
                    "sharedJobs doit valoir REFUSE, MODIFY ou DUPLICATE : " + demande.sharedJobs())));
        }

        long nouvelleVersion = verrouiller(chain, demande.version());
        refuserSiProductionEnCours(chain);

        // l'état courant est lu sous le verrou de la chaîne : plus aucune publication ne peut le changer
        List<String> avertissements = new ArrayList<>();
        DesignRequest voulu;
        try {
            voulu = reconstructeur.reconstruire(chain, json.readTree(source.getSnapshot()), numero,
                    demande.version(), politique, demande.secretValues(), avertissements);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Instantané illisible : chaîne " + chainId + ", version " + numero, e);
        }
        verifierDroitsDesJobs(chain, voulu); // avant validation : le validateur ne contrôle plus les droits
        Appliquee appliquee = validerEtAppliquer(chain, voulu, Optional.empty());

        String auteur = auteur(who);
        String commentaire = demande.comment() == null || demande.comment().isBlank()
                ? "Retour à la version " + numero : demande.comment();
        enregistrerVersion(chainId, nouvelleVersion, auteur, commentaire);
        audit.record("RESTORE_CHAIN_VERSION", "chain " + chainId, auteur,
                detailsDAuditDeRetour(numero, demande.version(), nouvelleVersion,
                        appliquee.changements().libellesDePublication(), avertissements));
        return new RestoreResult(nouvelleVersion, numero, List.copyOf(avertissements));
    }

    /** Résultat de l'application d'une conception : identifiants résolus et changements réels. */
    private record Appliquee(List<StepRef> etapes, ApplicateurDesSections.Identifiants ids,
                             ChangementsDePublication changements, boolean deplacementsSeuls) {
    }

    /**
     * Verrou de version (CAS) puis refus si une production est en cours ; renvoie la nouvelle version.
     * Toute exception annule aussi l'incrément.
     */
    private long verrouiller(Chain chain, long versionAttendue) {
        if (chainRepository.compareAndBump(chain.getId(), versionAttendue) == 0) {
            throw new ConflictException("La chaîne a été modifiée ailleurs (version attendue " + versionAttendue
                    + ", actuelle " + chainRepository.currentVersion(chain.getId()) + ")");
        }
        long nouvelleVersion = versionAttendue + 1;
        // le champ n'est jamais réécrit (updatable = false) : seulement pour garder le contexte cohérent.
        // Ne pas relire chain.getVersion() pour l'ancienne version : prendre la version attendue.
        chain.setVersion(nouvelleVersion);

        return nouvelleVersion;
    }

    /**
     * Tout est validé avant la première écriture de conception ; une erreur annule aussi le CAS.
     * Validation avant la garde des jobs partagés : un job d'une autre application qu'on tenterait de
     * modifier donne 400 (job.id) et non un 409 nommant une chaîne de cette autre application.
     * Problèmes des étapes, des liens et des sections réunis dans une seule réponse 400.
     */
    private Appliquee validerEtAppliquer(Chain chain, DesignRequest req, Optional<Production> enCours) {
        List<Problem> problemes = new ArrayList<>();
        boolean etapesInchangees = req.etapesInchangees();
        PlanDePublication plan = etapesInchangees ? null : validator.valider(chain, req, problemes);
        boolean deplacementsSeuls = !sectionsPresentes(req) && problemes.isEmpty()
                && deplacements.neFaitQueDeplacer(chain, plan);
        if (enCours.isPresent() && !deplacementsSeuls) {
            throw refusProductionEnCours(chain, enCours.get());
        }
        PlanDesSections sections = validateurDesSections.valider(chain, req, problemes);
        if (!problemes.isEmpty()) {
            throw new DesignValidationException(problemes);
        }
        refuserSiJobPartageEnCours(chain, req.steps());
        ChangementsDePublication changements = new ChangementsDePublication();
        List<StepRef> etapes = etapesInchangees ? List.of() : applier.appliquer(chain, plan, changements);
        ApplicateurDesSections.Identifiants ids = applicateurDesSections.appliquer(chain, sections, changements);
        // droits sur ce qui a réellement changé (le retour arrière reconstruit toutes les sections) ; tout est
        // écrit dans une seule transaction : le refus l'annule en entier
        if (changements.aEcritDesJobs()) {
            auth.assertDroit(chain, TypeDroit.JOB, ActionDroit.WRITE);
        }
        if (changements.aEcritDuCode()) {
            auth.assertDroit(chain, TypeDroit.JOB, ActionDroit.EXECUTE_CODE);
        }
        if (changements.aEcritDesDeclencheurs()) {
            auth.assertDroit(chain, TypeDroit.DECLENCHEUR, ActionDroit.WRITE);
        }
        if (changements.aEcritDesVariables()) {
            auth.assertDroit(chain, TypeDroit.VARIABLE, ActionDroit.WRITE);
        }
        if (changements.aEcritLAlerte()) {
            auth.assertDroit(chain, TypeDroit.ALERTE, ActionDroit.WRITE);
        }
        return new Appliquee(etapes, ids, changements, deplacementsSeuls);
    }

    private static String auteur(String who) {
        String auteur = OperatorIdentity.resolve(who);
        return auteur.length() > AUTEUR_MAX ? auteur.substring(0, AUTEUR_MAX) : auteur;
    }

    /** Instantané immuable de l'état qui vient d'être appliqué ({@code chain_version}). */
    private void enregistrerVersion(Long chainId, long numero, String auteur, String commentaire) {
        versionRepository.save(new ChainVersion(chainId, numero, snapshots.snapshot(chainId), auteur, commentaire,
                "PUBLISHED", clock.now()));
    }

    /** {@code {"versionSource": S, "versionAvant": N, "versionApres": N+1, "changes": [...], "warnings": [...]}}. */
    private String detailsDAuditDeRetour(long source, long avant, long apres, List<String> changes,
                                         List<String> avertissements) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("versionSource", source);
        details.put("versionAvant", avant);
        details.put("versionApres", apres);
        details.put("changes", changes);
        details.put("warnings", avertissements);
        try {
            return json.writeValueAsString(details);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Détail d'audit impossible à sérialiser", e);
        }
    }

    /**
     * {@code {"versionAvant": N, "versionApres": N+1, "changes": [...]}}, plus {@code "comment"} s'il est
     * fourni (déplacements seuls : le commentaire n'a pas d'instantané où aller).
     */
    private String detailsDAudit(long avant, long apres, List<String> changes, String commentaire) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("versionAvant", avant);
        details.put("versionApres", apres);
        details.put("changes", changes);
        if (commentaire != null) {
            details.put("comment", commentaire);
        }
        try {
            return json.writeValueAsString(details);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Détail d'audit impossible à sérialiser", e);
        }
    }

    private void refuserSiProductionEnCours(Chain chain) {
        premiereEnCours(chain.getId()).ifPresent(p -> {
            throw refusProductionEnCours(chain, p);
        });
    }

    private ConflictException refusProductionEnCours(Chain chain, Production p) {
        return new ConflictException("Publication refusée : la production " + p.getId() + " de la chaîne « "
                + chain.getName() + " » (id " + chain.getId() + ") est en cours (" + p.getStatus()
                + ") ; attendre sa fin ou l'arrêter (POST /productions/" + p.getId() + "/abort)");
    }

    /**
     * Un job existant réellement modifié par la publication (champs différents de l'existant, pas en copie)
     * ne doit pas servir à une autre chaîne en cours d'exécution.
     */
    private void refuserSiJobPartageEnCours(Chain chain, List<StepDesign> steps) {
        Set<Long> jobsModifies = new LinkedHashSet<>();
        for (StepDesign step : steps) {
            if (step != null && validator.modifieReellementUnJob(step.job())) {
                jobsModifies.add(step.job().id());
            }
        }
        for (Long jobId : jobsModifies) {
            for (Long autreChaineId : stepRepository.findChainIdsUsingJob(jobId)) {
                if (autreChaineId.equals(chain.getId())) {
                    continue;
                }
                premiereEnCours(autreChaineId).ifPresent(p -> {
                    String nomJob = jobRepository.findById(jobId).map(Job::getName).orElse("?");
                    Chain autre = p.getChain();
                    throw new ConflictException("Publication refusée : le job « " + nomJob + " » (id " + jobId
                            + ") est aussi utilisé par la chaîne « " + autre.getName() + " » (id " + autre.getId()
                            + ") dont la production " + p.getId() + " est en cours (" + p.getStatus()
                            + ") ; attendre sa fin, l'arrêter (POST /productions/" + p.getId()
                            + "/abort) ou dupliquer le job pour cette étape");
                });
            }
        }
    }

    private Optional<Production> premiereEnCours(Long chainId) {
        // une production anticipée (créneau futur, rien démarré) ne bloque jamais : la publication l'annule, le moteur la recrée
        Instant maintenant = clock.now();
        return productionRepository.findByChainIdAndStatusIn(chainId, EN_COURS).stream()
                .filter(p -> !ProductionsAnticipees.estAnticipee(p, maintenant))
                .min(Comparator.comparing(Production::getId));
    }
}
