package com.homelab.app.web;

import com.homelab.app.domain.CatchUpPolicy;
import com.homelab.app.domain.Calendar;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.scheduler.Engine;
import com.homelab.app.repository.CalendarRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobTriggerRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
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

    public TriggerController(JobTriggerRepository repository, CalendarRepository calendarRepository,
                             Engine engine, AppAuth auth, ChainRepository chainRepository) {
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
    public JobTrigger create(@Valid @RequestBody TriggerRequest req) {
        assertOperateTarget(req.targetId());
        JobTrigger trigger = new JobTrigger();
        apply(trigger, req);
        return repository.save(trigger);
    }

    @PutMapping("/{id}")
    public JobTrigger update(@PathVariable Long id, @Valid @RequestBody TriggerRequest req) {
        JobTrigger trigger = find(id);
        assertOperateTarget(req.targetId());
        apply(trigger, req);
        return repository.save(trigger);
    }

    @DeleteMapping("/{id}")
    public void delete(@PathVariable Long id) {
        assertOperateTarget(find(id).getTargetId());
        repository.deleteById(id);
    }

    /** Lancement manuel immédiat (contourne calendrier et créneaux). */
    @PostMapping("/{id}/fire")
    public Production fire(@PathVariable Long id) {
        return engine.fire(id);
    }

    private void apply(JobTrigger trigger, TriggerRequest req) {
        trigger.setTargetId(req.targetId());
        if (req.calendarId() != null) {
            trigger.setCalendar(calendarRepository.findById(req.calendarId())
                    .orElseThrow(() -> new ResourceNotFoundException("Calendrier introuvable : " + req.calendarId())));
        } else {
            trigger.setCalendar(null);
        }
        if (req.productionDateOffset() != null) {
            trigger.setProductionDateOffset(req.productionDateOffset());
        }
        trigger.setScheduleType(req.scheduleType());

        if (req.scheduleType() == ScheduleType.CRON) {
            if (req.cronExpression() == null || req.cronExpression().isBlank()) {
                throw new IllegalArgumentException("cron_expression obligatoire pour un déclencheur CRON");
            }
            trigger.setCronExpression(req.cronExpression());
            trigger.setCycleSeconds(null);
        } else if (req.scheduleType() == ScheduleType.CYCLIC) {
            if (req.cycleSeconds() == null || req.cycleSeconds() < 1) {
                throw new IllegalArgumentException("cycle_seconds obligatoire pour un déclencheur CYCLIC");
            }
            trigger.setCycleSeconds(req.cycleSeconds());
            trigger.setCronExpression(null);
        } else {
            trigger.setCronExpression(null);
            trigger.setCycleSeconds(null);
        }
        trigger.setWindowStartTime(req.windowStartTime());
        trigger.setWindowEndTime(req.windowEndTime());

        if (req.catchUpPolicy() != null) {
            trigger.setCatchUpPolicy(req.catchUpPolicy());
        }
        if (req.enabled() != null) {
            trigger.setEnabled(req.enabled());
        }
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
