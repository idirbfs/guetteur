package com.homelab.app.web;

import com.homelab.app.domain.CatchUpPolicy;
import com.homelab.app.domain.Calendar;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.Engine;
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

@RestController
@RequestMapping({"/api/v1/triggers", "/api/triggers"})
public class TriggerController {

    public record TriggerRequest(@NotNull Long targetId, Long calendarId, @Min(-365) @Max(0) Integer productionDateOffset,
                                 @NotNull ScheduleType scheduleType, String cronExpression,
                                 @Min(1) Integer cycleSeconds, LocalTime windowStartTime, LocalTime windowEndTime,
                                 CatchUpPolicy catchUpPolicy, Boolean enabled) {
    }

    private final JobTriggerRepository repository;
    private final CalendarRepository calendarRepository;
    private final Engine engine;
    private final AppAuth auth;
    private final ChainRepository chainRepository;
    private final AuditService audit;

    public TriggerController(JobTriggerRepository repository, CalendarRepository calendarRepository,
                             Engine engine, AppAuth auth, ChainRepository chainRepository,
                             AuditService audit) {
        this.audit = audit;
        this.repository = repository;
        this.calendarRepository = calendarRepository;
        this.engine = engine;
        this.auth = auth;
        this.chainRepository = chainRepository;
    }

    @GetMapping
    public List<JobTrigger> list(@RequestParam(required = false) Long targetId) {
        if (targetId != null) {
            return repository.findByTargetId(targetId);
        }
        return repository.findAll();
    }

    @GetMapping("/{id}")
    public JobTrigger get(@PathVariable Long id) {
        return find(id);
    }

    @PostMapping
    @Transactional
    public JobTrigger create(@Valid @RequestBody TriggerRequest req, @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateTarget(req.targetId());
        JobTrigger trigger = new JobTrigger();
        apply(trigger, req);
        JobTrigger saved = repository.save(trigger);
        audit.record("CREATE_TRIGGER", cible(saved.getId()), OperatorIdentity.resolve(who),
                "déclencheur " + saved.getScheduleType() + " créé (id " + saved.getId() + ", chaîne " + saved.getTargetId() + ")");
        return saved;
    }

    @PutMapping("/{id}")
    @Transactional
    public JobTrigger update(@PathVariable Long id, @Valid @RequestBody TriggerRequest req, @RequestHeader(value = "X-Operator", required = false) String who) {
        JobTrigger trigger = find(id);
        assertOperateTarget(req.targetId());
        ReglesDeDeclencheur.Etat avant = ReglesDeDeclencheur.Etat.de(trigger);
        apply(trigger, req);
        JobTrigger saved = repository.save(trigger);
        String details = avant.differences(ReglesDeDeclencheur.Etat.de(saved));
        audit.record("UPDATE_TRIGGER", cible(id), OperatorIdentity.resolve(who), details);
        return saved;
    }

    @DeleteMapping("/{id}")
    @Transactional
    public void delete(@PathVariable Long id, @RequestHeader(value = "X-Operator", required = false) String who) {
        JobTrigger trigger = find(id);
        assertOperateTarget(trigger.getTargetId());
        Long chaine = trigger.getTargetId();
        ScheduleType type = trigger.getScheduleType();
        repository.deleteById(id);
        audit.record("DELETE_TRIGGER", cible(id), OperatorIdentity.resolve(who),
                "déclencheur " + type + " supprimé (id " + id + ", chaîne " + chaine + ")");
    }

    private static String cible(Long id) {
        return "trigger " + id;
    }

    /** Lancement manuel immédiat (contourne calendrier et créneaux). */
    @PostMapping("/{id}/fire")
    public Production fire(@PathVariable Long id) {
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

    /** L'application d'une cible CHAIN est déduite de la chaîne ; lecture filtrée/faible tolérés. */
    private void assertOperateTarget(Long chainId) {
        chainRepository.findById(chainId).ifPresentOrElse(
                chain -> auth.assertOperate(chain.getApplication()),
                () -> { throw new ResourceNotFoundException("Chaîne introuvable : " + chainId); });
    }
}
