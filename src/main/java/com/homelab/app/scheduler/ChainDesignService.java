package com.homelab.app.scheduler;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainVersion;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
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
import com.homelab.app.web.DesignDto.StepRef;
import com.homelab.app.web.VersionDto.RestoreRequest;
import com.homelab.app.web.VersionDto.RestoreResult;
import com.homelab.app.web.DesignValidationException;
import com.homelab.app.web.DesignValidationException.Problem;
import com.homelab.app.web.OperatorIdentity;
import com.homelab.app.web.ResourceNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Publication atomique de la conception d'une chaîne : l'état voulu est appliqué en une seule
 * transaction, ou pas du tout. Ordre des gardes : chargement, droits, verrou de version (CAS),
 * puis refus si une production concernée est en cours (quelles que soient les sections publiées) ; ensuite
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
    private final ChainStepRepository stepRepository;
    private final JobRepository jobRepository;
    private final ProductionRepository productionRepository;
    private final AppAuth auth;
    private final ChainDesignValidator validator;
    private final ChainDesignApplier applier;
    private final ValidateurDesSections validateurDesSections;
    private final ApplicateurDesSections applicateurDesSections;
    private final ChainSnapshotService snapshots;
    private final ChainVersionRepository versionRepository;
    private final AuditService audit;
    private final ClockService clock;
    private final ObjectMapper json;
    private final ReconstructeurDeConception reconstructeur;

    public ChainDesignService(ChainRepository chainRepository, ChainStepRepository stepRepository,
                              JobRepository jobRepository, ProductionRepository productionRepository,
                              AppAuth auth, ChainDesignValidator validator, ChainDesignApplier applier,
                              ValidateurDesSections validateurDesSections,
                              ApplicateurDesSections applicateurDesSections, ChainSnapshotService snapshots, ChainVersionRepository versionRepository,
                              AuditService audit, ClockService clock, ObjectMapper json,
                              ReconstructeurDeConception reconstructeur) {
        this.reconstructeur = reconstructeur;
        this.snapshots = snapshots;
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

    @Transactional
    public DesignResult publish(Long chainId, DesignRequest req, String who) {
        Chain chain = chainRepository.findById(chainId)
                .orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + chainId));
        auth.assertOperate(chain.getApplication());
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

        Appliquee appliquee = validerEtAppliquer(chain, req);

        // Instantané puis audit, dans la même transaction : tout ou rien avec l'application.
        String auteur = auteur(who);
        enregistrerVersion(chainId, nouvelleVersion, auteur,
                req.comment() == null || req.comment().isBlank() ? null : req.comment());
        audit.record("PUBLISH_CHAIN_DESIGN", "chain " + chainId, auteur,
                detailsDAudit(req.version(), nouvelleVersion, appliquee.changements().libelles()));
        return new DesignResult(nouvelleVersion, appliquee.etapes(), appliquee.ids().declencheurs(),
                appliquee.ids().variables());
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
        auth.assertOperate(chain.getApplication());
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

        // l'état courant est lu sous le verrou de la chaîne : plus aucune publication ne peut le changer
        List<String> avertissements = new ArrayList<>();
        DesignRequest voulu;
        try {
            voulu = reconstructeur.reconstruire(chain, json.readTree(source.getSnapshot()), numero,
                    demande.version(), politique, demande.secretValues(), avertissements);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Instantané illisible : chaîne " + chainId + ", version " + numero, e);
        }
        Appliquee appliquee = validerEtAppliquer(chain, voulu);

        String auteur = auteur(who);
        String commentaire = demande.comment() == null || demande.comment().isBlank()
                ? "Retour à la version " + numero : demande.comment();
        enregistrerVersion(chainId, nouvelleVersion, auteur, commentaire);
        audit.record("RESTORE_CHAIN_VERSION", "chain " + chainId, auteur,
                detailsDAuditDeRetour(numero, demande.version(), nouvelleVersion,
                        appliquee.changements().libelles(), avertissements));
        return new RestoreResult(nouvelleVersion, numero, List.copyOf(avertissements));
    }

    /** Résultat de l'application d'une conception : identifiants résolus et changements réels. */
    private record Appliquee(List<StepRef> etapes, ApplicateurDesSections.Identifiants ids,
                             ChangementsDePublication changements) {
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

        refuserSiProductionEnCours(chain);
        return nouvelleVersion;
    }

    /**
     * Tout est validé avant la première écriture de conception ; une erreur annule aussi le CAS.
     * Validation avant la garde des jobs partagés : un job d'une autre application qu'on tenterait de
     * modifier donne 400 (job.id) et non un 409 nommant une chaîne de cette autre application.
     * Problèmes des étapes, des liens et des sections réunis dans une seule réponse 400.
     */
    private Appliquee validerEtAppliquer(Chain chain, DesignRequest req) {
        List<Problem> problemes = new ArrayList<>();
        boolean etapesInchangees = req.etapesInchangees();
        PlanDePublication plan = etapesInchangees ? null : validator.valider(chain, req, problemes);
        PlanDesSections sections = validateurDesSections.valider(chain, req, problemes);
        if (!problemes.isEmpty()) {
            throw new DesignValidationException(problemes);
        }
        refuserSiJobPartageEnCours(chain, req.steps());
        ChangementsDePublication changements = new ChangementsDePublication();
        List<StepRef> etapes = etapesInchangees ? List.of() : applier.appliquer(chain, plan, changements);
        ApplicateurDesSections.Identifiants ids = applicateurDesSections.appliquer(chain, sections, changements);
        return new Appliquee(etapes, ids, changements);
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

    /** {@code {"versionAvant": N, "versionApres": N+1, "changes": [...]}}. */
    private String detailsDAudit(long avant, long apres, List<String> changes) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("versionAvant", avant);
        details.put("versionApres", apres);
        details.put("changes", changes);
        try {
            return json.writeValueAsString(details);
        } catch (JsonProcessingException e) {
            throw new IllegalStateException("Détail d'audit impossible à sérialiser", e);
        }
    }

    private void refuserSiProductionEnCours(Chain chain) {
        premiereEnCours(chain.getId()).ifPresent(p -> {
            throw new ConflictException("Publication refusée : la production " + p.getId() + " de la chaîne « "
                    + chain.getName() + " » (id " + chain.getId() + ") est en cours (" + p.getStatus()
                    + ") ; attendre sa fin ou l'arrêter (POST /productions/" + p.getId() + "/abort)");
        });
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

    private java.util.Optional<Production> premiereEnCours(Long chainId) {
        return productionRepository.findByChainIdAndStatusIn(chainId, EN_COURS).stream()
                .min(Comparator.comparing(Production::getId));
    }
}
