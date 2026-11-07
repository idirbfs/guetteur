package com.homelab.app.web;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.JobRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.*;

import java.util.List;

@RestController
@RequestMapping("/api/jobs")
public class JobController {

    public record JobRequest(@NotNull Long applicationId, @NotBlank String name, String description,
                             @NotNull JobType type, String taskPayload,
                             @Min(1) Integer timeoutSeconds, @Min(0) Integer retryCount,
                             @Min(0) Integer retryDelaySeconds, Boolean enabled) {
    }

    private final JobRepository jobRepository;
    private final ApplicationRepository applicationRepository;

    public JobController(JobRepository jobRepository, ApplicationRepository applicationRepository) {
        this.jobRepository = jobRepository;
        this.applicationRepository = applicationRepository;
    }

    @GetMapping
    public List<Job> list(@RequestParam(required = false) Long applicationId) {
        if (applicationId != null) {
            return jobRepository.findByApplicationIdOrderByName(applicationId);
        }
        return jobRepository.findAll();
    }

    @GetMapping("/{id}")
    public Job get(@PathVariable Long id) {
        return find(id);
    }

    @PostMapping
    public Job create(@Valid @RequestBody JobRequest req) {
        Job job = new Job();
        job.setApplication(lookupApplication(req.applicationId()));
        apply(job, req);
        return jobRepository.save(job);
    }

    @PutMapping("/{id}")
    public Job update(@PathVariable Long id, @Valid @RequestBody JobRequest req) {
        Job job = find(id);
        if (!job.getApplication().getId().equals(req.applicationId())) {
            job.setApplication(lookupApplication(req.applicationId()));
        }
        apply(job, req);
        return jobRepository.save(job);
    }

    @DeleteMapping("/{id}")
    public void delete(@PathVariable Long id) {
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
}
