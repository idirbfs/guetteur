package com.homelab.app.web;

import com.homelab.app.repository.JobRepository;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.Application;
import java.util.Set;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.domain.CatchUpPolicy;
import com.homelab.app.domain.Calendar;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.TargetType;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.Engine;
import com.homelab.app.scheduler.WebhookService;
import com.homelab.app.repository.CalendarRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobTriggerRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.LocalTime;
import java.util.List;
import java.util.TreeSet;

@RestController
@RequestMapping({"/api/v1/triggers", "/api/triggers"})
public class TriggerController {

    /**
     * Les annotations de validation sont reprises, en problèmes lisibles, par {@link ReglesDeDeclencheur#verifier}
     * (la publication de conception ne passe pas par {@code @Valid}) : toute règle ajoutée ou modifiée ici doit
     * l'être aussi là-bas.
     */
    public record TriggerRequest(@NotNull Long targetId, Long calendarId, @Min(-365) @Max(0) Integer productionDateOffset,
                                 @NotNull ScheduleType scheduleType, String cronExpression,
                                 @Min(1) Integer cycleSeconds, LocalTime windowStartTime, LocalTime windowEndTime,
                                 CatchUpPolicy catchUpPolicy, Boolean enabled, String webhookMapping) {

        /** Sans {@code webhookMapping} (absent : aucun champ du corps du webhook ne devient variable). */
        public TriggerRequest(Long targetId, Long calendarId, Integer productionDateOffset, ScheduleType scheduleType,
                              String cronExpression, Integer cycleSeconds, LocalTime windowStartTime,
                              LocalTime windowEndTime, CatchUpPolicy catchUpPolicy, Boolean enabled) {
            this(targetId, calendarId, productionDateOffset, scheduleType, cronExpression, cycleSeconds,
                    windowStartTime, windowEndTime, catchUpPolicy, enabled, null);
        }
    }

    private final JobTriggerRepository repository;
    private final CalendarRepository calendarRepository;
    private final Engine engine;
    private final AppAuth auth;
    private final ChainRepository chainRepository;
    private final AuditService audit;
    private final JobRepository jobRepository;
    private final WebhookService webhooks;

    public TriggerController(JobTriggerRepository repository, CalendarRepository calendarRepository,
                             Engine engine, AppAuth auth, ChainRepository chainRepository,
                             AuditService audit, JobRepository jobRepository, WebhookService webhooks) {
        this.webhooks = webhooks;
        this.jobRepository = jobRepository;
        this.audit = audit;
        this.repository = repository;
        this.calendarRepository = calendarRepository;
        this.engine = engine;
        this.auth = auth;
        this.chainRepository = chainRepository;
    }

    @GetMapping
    public Object list(@RequestParam(required = false) Long targetId,
                       @RequestParam(required = false) Integer page, @RequestParam(required = false) Integer size) {
        AppAuth.Acces lisibles = auth.acces(TypeDroit.DECLENCHEUR, ActionDroit.READ);
        List<JobTrigger> tous = targetId != null ? repository.findByTargetId(targetId) : repository.findAll();
        List<JobTrigger> visibles = lisibles.tout() ? tous : tous.stream().filter(t -> t.getTargetType() == TargetType.CHAIN
                ? chainRepository.findById(t.getTargetId()).map(lisibles::permet).orElse(false)
                : jobRepository.findById(t.getTargetId()).map(lisibles::permet).orElse(false)).toList();
        if (page == null && size == null) { // ancien format : tableau
            return visibles;
        }
        org.springframework.data.domain.Pageable pageable = PageResponse.pageable(page, size);
        List<JobTrigger> tries = visibles.stream().sorted(java.util.Comparator.comparing(JobTrigger::getId)).toList();
        int debut = (int) Math.min(pageable.getOffset(), tries.size());
        int fin = Math.min(debut + pageable.getPageSize(), tries.size());
        return new PageResponse<>(tries.subList(debut, fin), pageable.getPageNumber(), pageable.getPageSize(), tries.size());
    }

    @GetMapping("/{id}")
    public JobTrigger get(@PathVariable Long id) {
        JobTrigger trigger = find(id);
        assertSur(trigger, TypeDroit.DECLENCHEUR, ActionDroit.READ);
        return trigger;
    }

    /** Droit sur la cible du déclencheur (chaîne : règle a, b ; job : chaîne propriétaire). Cible disparue : refus. */
    private void assertSur(JobTrigger t, TypeDroit type, ActionDroit action) {
        if (t.getTargetType() == TargetType.CHAIN) {
            Chain chain = chainRepository.findById(t.getTargetId()).orElse(null);
            if (chain == null) {
                auth.assertDroitGlobal(type, action); // cible disparue : jamais de droit (sécurité activée)
            } else {
                auth.assertDroit(chain, type, action);
            }
        } else {
            Job job = jobRepository.findById(t.getTargetId()).orElse(null);
            if (job == null) {
                auth.assertDroitGlobal(type, action); // cible disparue : jamais de droit (sécurité activée)
            } else {
                auth.assertDroit(job, type, action);
            }
        }
    }

    /** Application du déclencheur : celle de sa chaîne ou de son job cible ; null si la cible n'existe plus. */
    private Application applicationDe(JobTrigger t) {
        return t.getTargetType() == TargetType.CHAIN
                ? chainRepository.findById(t.getTargetId()).map(Chain::getApplication).orElse(null)
                : jobRepository.findById(t.getTargetId()).map(Job::getApplication).orElse(null);
    }

    /**
     * Un déclencheur de chaîne fait partie de la conception de la chaîne : chaque écriture verrouille d'abord la
     * chaîne (même ordre que la publication et le tick : chaîne puis déclencheur), incrémente sa version (verrou
     * de l'éditeur, sinon sa prochaine publication supprimerait ce déclencheur sans 409) et s'inscrit dans
     * l'audit sous la cible {@code chain <id>} (onglet Historique). Un déclencheur ciblant un job ne touche
     * aucune chaîne : comportement d'origine, cible {@code trigger <id>}.
     */
    @PostMapping
    @Transactional
    public JobTrigger create(@Valid @RequestBody TriggerRequest req, @RequestHeader(value = "X-Operator", required = false) String who) {
        verrouillerChaine(req.targetId());
        JobTrigger trigger = new JobTrigger();
        apply(trigger, req);
        JobTrigger saved = repository.save(trigger);
        String jeton = null;
        if (saved.getScheduleType() == ScheduleType.WEBHOOK) {
            // le jeton n'est montré qu'ici (et à la rotation) : seul son hachage est conservé ; posé AVANT bumpVersion
            // (requête de mise à jour qui détache les entités : une modification postérieure ne serait pas écrite)
            jeton = webhooks.renouvelerJeton(saved);
        }
        chainRepository.bumpVersion(saved.getTargetId());
        audit.record("CREATE_TRIGGER", "chain " + saved.getTargetId(), OperatorIdentity.resolve(who),
                objet(saved.getId()) + saved.getScheduleType() + " créé");
        saved.setWebhookJeton(jeton);
        return saved;
    }

    @PutMapping("/{id}")
    @Transactional
    public JobTrigger update(@PathVariable Long id, @Valid @RequestBody TriggerRequest req, @RequestHeader(value = "X-Operator", required = false) String who) {
        JobTrigger trigger;
        List<Long> chaines = List.of();
        if (deChaine(id)) {
            // l'ancienne et la nouvelle chaîne, verrouillées par id croissant avant de lire le déclencheur
            Long ancienne = repository.cibleDe(id).map(JobTriggerRepository.Cible::getTargetId).orElseThrow();
            chaines = new TreeSet<>(List.of(ancienne, req.targetId())).stream().toList();
            chaines.forEach(this::verrouillerChaine);
            trigger = find(id);
            if (!ancienne.equals(trigger.getTargetId())) {
                throw new ConflictException("Le déclencheur " + id + " a changé de cible pendant la modification : réessayer");
            }
        } else {
            trigger = find(id);
            assertOperateTarget(req.targetId());
        }
        ReglesDeDeclencheur.Etat avant = ReglesDeDeclencheur.Etat.de(trigger);
        apply(trigger, req);
        JobTrigger saved = repository.save(trigger);
        String details = avant.differences(ReglesDeDeclencheur.Etat.de(saved));
        if (chaines.isEmpty()) {
            audit.record("UPDATE_TRIGGER", cible(id), OperatorIdentity.resolve(who), details);
        }
        for (Long chaine : chaines) {
            chainRepository.bumpVersion(chaine);
            audit.record("UPDATE_TRIGGER", "chain " + chaine, OperatorIdentity.resolve(who), objet(id) + details);
        }
        return saved;
    }

    @DeleteMapping("/{id}")
    @Transactional
    public void delete(@PathVariable Long id, @RequestHeader(value = "X-Operator", required = false) String who) {
        boolean deChaine = deChaine(id);
        Long ancienne = null;
        if (deChaine) {
            // chaîne verrouillée avant de lire le déclencheur ; s'il a changé de chaîne entre les deux lectures,
            // la nouvelle n'est pas verrouillée : 409 plutôt que de la modifier sans son verrou
            ancienne = repository.cibleDe(id).map(JobTriggerRepository.Cible::getTargetId).orElseThrow();
            verrouillerChaine(ancienne);
        }
        JobTrigger trigger = find(id);
        if (deChaine && !ancienne.equals(trigger.getTargetId())) {
            throw new ConflictException("Le déclencheur " + id + " a changé de cible pendant la suppression : réessayer");
        }
        Long chaine = trigger.getTargetId();
        ScheduleType type = trigger.getScheduleType();
        String codeApplication = null;
        if (!deChaine) {
            assertOperateTarget(chaine);
            Application app = applicationDe(trigger);
            codeApplication = app == null ? null : app.getCode();
        }
        repository.deleteById(id);
        if (deChaine) {
            chainRepository.bumpVersion(chaine);
            audit.record("DELETE_TRIGGER", "chain " + chaine, OperatorIdentity.resolve(who),
                    objet(id) + type + " supprimé");
        } else {
            audit.record("DELETE_TRIGGER", cible(id), OperatorIdentity.resolve(who),
                    "déclencheur " + type + " supprimé (id " + id + ", chaîne " + chaine + ")", codeApplication);
        }
    }

    /**
     * Nouveau jeton d'un déclencheur WEBHOOK : l'ancien cesse aussitôt de fonctionner, le nouveau est renvoyé UNE fois
     * (seul son hachage est conservé). Chaîne verrouillée d'abord (ordre de verrous) ; {@code chain.version} n'est pas
     * incrémentée : le jeton n'est ni dans la conception ni dans l'instantané, une publication ne le touche pas.
     * Audit sans le jeton.
     */
    @PostMapping("/{id}/webhook/rotate")
    @Transactional
    public java.util.Map<String, Object> renouvelerJeton(@PathVariable Long id,
                                                         @RequestHeader(value = "X-Operator", required = false) String who) {
        if (!deChaine(id)) {
            throw new IllegalArgumentException("Un webhook cible une chaîne");
        }
        Long chaine = repository.cibleDe(id).map(JobTriggerRepository.Cible::getTargetId).orElseThrow();
        verrouillerChaine(chaine);
        JobTrigger trigger = find(id);
        if (trigger.getScheduleType() != ScheduleType.WEBHOOK) {
            throw new IllegalArgumentException("Le déclencheur " + id + " n'est pas de type WEBHOOK");
        }
        String jeton = webhooks.renouvelerJeton(trigger);
        repository.save(trigger);
        audit.record("ROTATE_WEBHOOK_TOKEN", "chain " + chaine, OperatorIdentity.resolve(who),
                objet(id) + "jeton du webhook renouvelé");
        java.util.Map<String, Object> r = new java.util.LinkedHashMap<>();
        r.put("id", id);
        r.put("webhookJeton", jeton);
        return r;
    }

    /** Vrai si le déclencheur cible une chaîne ; 404 s'il n'existe pas. */
    private boolean deChaine(Long id) {
        return repository.cibleDe(id)
                .orElseThrow(() -> new ResourceNotFoundException("Déclencheur introuvable : " + id))
                .getTargetType() == TargetType.CHAIN;
    }

    /** Préfixe des détails d'audit sous la cible de la chaîne : l'objet concerné. */
    private static String objet(Long id) {
        return "déclencheur #" + id + " : ";
    }

    /** Verrou de ligne sur la chaîne (404 si absente), puis droit d'exploitation sur son application. */
    private void verrouillerChaine(Long chainId) {
        Chain chain = chainRepository.lockById(chainId)
                .orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + chainId));
        auth.assertDroit(chain, TypeDroit.DECLENCHEUR, ActionDroit.WRITE);
    }

    private static String cible(Long id) {
        return "trigger " + id;
    }

    /** Lancement manuel immédiat (contourne calendrier et créneaux). */
    @PostMapping("/{id}/fire")
    public Production fire(@PathVariable Long id) {
        assertSur(find(id), TypeDroit.PRODUCTION, ActionDroit.EXECUTE);
        return engine.fire(id);
    }

    /** Calendrier introuvable : 404 ; règle de planification non respectée : 400 (règles partagées). */
    private void apply(JobTrigger trigger, TriggerRequest req) {
        Calendar calendrier = null;
        if (req.calendarId() != null) {
            calendrier = calendarRepository.findById(req.calendarId())
                    .orElseThrow(() -> new ResourceNotFoundException("Calendrier introuvable : " + req.calendarId()));
        }
        ReglesDeDeclencheur.verifierPlanification(req).stream().findFirst().ifPresent(p -> {
            throw new IllegalArgumentException(p.message());
        });
        ReglesDeDeclencheur.appliquerA(trigger, req, req.targetId(), calendrier);
    }

    private JobTrigger find(Long id) {
        return repository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Déclencheur introuvable : " + id));
    }

    /** L'application d'une cible CHAIN est déduite de la chaîne ; droit d'écriture sur les déclencheurs de cette application. */
    private void assertOperateTarget(Long chainId) {
        chainRepository.findById(chainId).ifPresentOrElse(
                chain -> auth.assertDroit(chain, TypeDroit.DECLENCHEUR, ActionDroit.WRITE),
                () -> { throw new ResourceNotFoundException("Chaîne introuvable : " + chainId); });
    }
}
