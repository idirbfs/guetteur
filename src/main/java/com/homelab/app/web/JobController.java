package com.homelab.app.web;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.scheduler.ExpectedDurationService;
import java.util.stream.Collectors;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping({"/api/v1/jobs", "/api/jobs"})
public class JobController {

    public record JobRequest(@NotNull Long applicationId, @NotBlank String name, String description,
                             @NotNull JobType type, String taskPayload,
                             @Min(1) Integer timeoutSeconds, @Min(0) Integer retryCount,
                             @Min(0) Integer retryDelaySeconds, Boolean enabled) {
    }

    private final JobRepository jobRepository;
    private final ApplicationRepository applicationRepository;
    private final AppAuth auth;
    private final ExpectedDurationService expectedDuration;

    public JobController(JobRepository jobRepository, ApplicationRepository applicationRepository, AppAuth auth,
                         ExpectedDurationService expectedDuration) {
        this.expectedDuration = expectedDuration;
        this.jobRepository = jobRepository;
        this.applicationRepository = applicationRepository;
        this.auth = auth;
    }

    @GetMapping
    public List<Job> list(@RequestParam(required = false) Long applicationId) {
        if (applicationId != null) {
            Application app = lookupApplicationForRead(applicationId);
            return jobRepository.findByApplicationIdOrderByName(app.getId());
        }
        return jobRepository.findAll().stream()
                .filter(j -> auth.canAccessApplication(j.getApplication().getCode()))
                .collect(Collectors.toList());
    }

    @GetMapping("/{id}")
    public Job get(@PathVariable Long id) {
        return find(id);
    }

    /** Durée prévue (moyenne des 10 derniers DONE_OK, null sous 3 échantillons) et nombre d'échantillons utilisés. */
    public record JobStats(Long expectedSeconds, int samples) {
    }

    @GetMapping("/{id}/stats")
    public JobStats stats(@PathVariable Long id) {
        Job job = find(id);
        auth.assertRead(job.getApplication());
        ExpectedDurationService.Stats s = expectedDuration.stats(id);
        return new JobStats(s.expectedSeconds().orElse(null), s.samples());
    }

    @PostMapping
    public Job create(@Valid @RequestBody JobRequest req) {
        Application app = lookupApplication(req.applicationId());
        auth.assertOperate(app);
        Job job = new Job();
        job.setApplication(app);
        apply(job, req);
        return jobRepository.save(job);
    }

    @PutMapping("/{id}")
    public Job update(@PathVariable Long id, @Valid @RequestBody JobRequest req) {
        Job job = find(id);
        auth.assertOperate(job.getApplication());
        if (!job.getApplication().getId().equals(req.applicationId())) {
            job.setApplication(lookupApplication(req.applicationId()));
        }
        apply(job, req);
        return jobRepository.save(job);
    }

    @DeleteMapping("/{id}")
    public void delete(@PathVariable Long id) {
        Job job = find(id);
        auth.assertOperate(job.getApplication());
        jobRepository.deleteById(id);
    }

    private void apply(Job job, JobRequest req) {
        job.setName(req.name());
        job.setDescription(req.description());
        job.setType(req.type());
        job.setTaskPayload(req.taskPayload());
        if (req.timeoutSeconds() != null) {
            job.setTimeoutSeconds(req.timeoutSeconds());
        }
        if (req.retryCount() != null) {
            job.setRetryCount(req.retryCount());
        }
        if (req.retryDelaySeconds() != null) {
            job.setRetryDelaySeconds(req.retryDelaySeconds());
        }
        if (req.enabled() != null) {
            job.setEnabled(req.enabled());
        }
    }

    private Job find(Long id) {
        return jobRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Job introuvable : " + id));
    }

    private Application lookupApplication(Long applicationId) {
        return applicationRepository.findById(applicationId)
                .orElseThrow(() -> new ResourceNotFoundException("Application introuvable : " + applicationId));
    }

    private Application lookupApplicationForRead(Long applicationId) {
        Application app = lookupApplication(applicationId);
        auth.assertRead(app);
        return app;
    }
}
