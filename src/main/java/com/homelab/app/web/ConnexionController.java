package com.homelab.app.web;

import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ConnexionRepository;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.ConnexionService;
import com.homelab.app.scheduler.ConnexionTester;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Connexions JDBC / SSH / SMTP d'une application. Ne manipule que la RÉFÉRENCE du secret ({@code secretRef}),
 * jamais sa valeur ; l'audit ne contient ni la référence ni les options.
 */
@RestController
@RequestMapping({"/api/v1/connexions", "/api/connexions"})
public class ConnexionController {

    public record ConnexionRequest(@NotNull Long applicationId, @NotBlank String name, @NotNull ConnexionType type,
                                   String host, Integer port, String username, String secretRef, String options) {
    }

    public record ConnexionView(Long id, Long applicationId, String name, ConnexionType type, String host,
                                Integer port, String username, String secretRef, String options) {
        static ConnexionView of(Connexion c) {
            return new ConnexionView(c.getId(), c.getApplication().getId(), c.getName(), c.getType(), c.getHost(),
                    c.getPort(), c.getUsername(), c.getSecretRef(), c.getOptions());
        }
    }

    private final ConnexionRepository repository;
    private final ApplicationRepository applicationRepository;
    private final ConnexionService service;
    private final ConnexionTester connexionTester;
    private final AppAuth auth;
    private final AuditService audit;
    private final com.homelab.app.scheduler.EnvironnementAncien environnementAncien;

    public ConnexionController(ConnexionRepository repository, ApplicationRepository applicationRepository,
                               ConnexionService service, ConnexionTester connexionTester, AppAuth auth,
                               AuditService audit, com.homelab.app.scheduler.EnvironnementAncien environnementAncien) {
        this.environnementAncien = environnementAncien;
        this.repository = repository;
        this.applicationRepository = applicationRepository;
        this.service = service;
        this.connexionTester = connexionTester;
        this.auth = auth;
        this.audit = audit;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public List<ConnexionView> list(@RequestParam(required = false) Long applicationId,
                                    @RequestParam(required = false) Long environmentId) {
        if (applicationId == null && environmentId == null) {
            throw new IllegalArgumentException("applicationId ou environmentId est obligatoire");
        }
        AppAuth.Acces lisibles = auth.acces(TypeDroit.CONNEXION, ActionDroit.READ);
        if (applicationId == null) {
            // Par environnement : seules les connexions lisibles (par leur environnement ou leur application).
            return repository.findByEnvironment_IdOrderByName(environmentId).stream()
                    .filter(c -> lisibles.permet(c.getEnvironment(), c.getApplication()))
                    .map(ConnexionView::of).toList();
        }
        Application app = application(applicationId);
        List<Connexion> toutes = repository.findByApplicationIdOrderByName(applicationId);
        if (environmentId != null) {
            toutes = toutes.stream()
                    .filter(c -> c.getEnvironment() != null && environmentId.equals(c.getEnvironment().getId())).toList();
        }
        if (!lisibles.permetAncien(app.getCode())) {
            // pas de droit sur l'ancien regroupement : seules comptent les connexions lisibles par leur environnement
            toutes = toutes.stream().filter(c -> lisibles.permet(c.getEnvironment(), c.getApplication())).toList();
            if (toutes.isEmpty()) {
                auth.assertDroit(environnementAncien.get(), app, TypeDroit.CONNEXION, ActionDroit.READ);
            }
        }
        return toutes.stream().map(ConnexionView::of).toList();
    }

    @GetMapping("/{id}")
    @Transactional(readOnly = true)
    public ConnexionView get(@PathVariable Long id) {
        Connexion c = find(id);
        auth.assertDroit(c.getEnvironment(), c.getApplication(), TypeDroit.CONNEXION, ActionDroit.READ);
        return ConnexionView.of(c);
    }

    @PostMapping
    @Transactional
    public ConnexionView create(@Valid @RequestBody ConnexionRequest req,
                                @RequestHeader(value = "X-Operator", required = false) String who) {
        Application app = application(req.applicationId());
        auth.assertDroit(environnementAncien.get(), app, TypeDroit.CONNEXION, ActionDroit.WRITE);
        verifier(req, app);
        if (repository.existsByApplicationIdAndName(app.getId(), req.name())) {
            throw new ConflictException("Connexion déjà définie : " + req.name());
        }
        Connexion c = new Connexion();
        c.setApplication(app);
        c.setEnvironment(environnementAncien.get());
        appliquer(c, req);
        Connexion saved;
        try {
            saved = repository.saveAndFlush(c);
        } catch (DataIntegrityViolationException e) { // deux créations simultanées du même nom
            throw new ConflictException("Connexion déjà définie : " + req.name());
        }
        audit.record("CREATE_CONNEXION", cible(saved.getId()), OperatorIdentity.resolve(who),
                "connexion « " + saved.getName() + " » créée (" + saved.getType() + ", id " + saved.getId() + ")");
        return ConnexionView.of(saved);
    }

    @PutMapping("/{id}")
    @Transactional
    public ConnexionView update(@PathVariable Long id, @Valid @RequestBody ConnexionRequest req,
                                @RequestHeader(value = "X-Operator", required = false) String who) {
        Connexion c = find(id);
        auth.assertDroit(c.getEnvironment(), c.getApplication(), TypeDroit.CONNEXION, ActionDroit.WRITE);
        if (!c.getApplication().getId().equals(req.applicationId())) {
            throw new IllegalArgumentException("L'application d'une connexion ne peut pas être modifiée");
        }
        verifier(req, c.getApplication());
        if (!c.getName().equals(req.name())) {
            if (repository.existsByApplicationIdAndName(c.getApplication().getId(), req.name())) {
                throw new ConflictException("Connexion déjà définie : " + req.name());
            }
            refuserSiReferencee(c, "renommée");
        }
        List<String> champs = new ArrayList<>();
        marquer(champs, "name", c.getName(), req.name());
        marquer(champs, "type", c.getType(), req.type());
        marquer(champs, "host", c.getHost(), req.host());
        marquer(champs, "port", c.getPort(), req.port());
        marquer(champs, "username", c.getUsername(), req.username());
        marquer(champs, "secretRef", c.getSecretRef(), req.secretRef());
        marquer(champs, "options", c.getOptions(), req.options());
        appliquer(c, req);
        Connexion saved = repository.saveAndFlush(c);
        // uniquement les NOMS des champs modifiés : ni la référence du secret ni les options
        audit.record("UPDATE_CONNEXION", cible(id), OperatorIdentity.resolve(who),
                "connexion « " + saved.getName() + " » modifiée (champs : "
                        + (champs.isEmpty() ? "aucun" : String.join(", ", champs)) + ")");
        return ConnexionView.of(saved);
    }

    @DeleteMapping("/{id}")
    @Transactional
    public void delete(@PathVariable Long id, @RequestHeader(value = "X-Operator", required = false) String who) {
        Connexion c = find(id);
        auth.assertDroit(c.getEnvironment(), c.getApplication(), TypeDroit.CONNEXION, ActionDroit.WRITE);
        refuserSiReferencee(c, "supprimée");
        String nom = c.getName();
        String codeApplication = c.getApplication().getCode();
        repository.delete(c);
        audit.record("DELETE_CONNEXION", cible(id), OperatorIdentity.resolve(who),
                "connexion « " + nom + " » supprimée", codeApplication);
    }

    /** Diagnostic sans lancer de job : toujours 200, {@code ok=false} + message (sans secret) en cas d'échec. */
    @PostMapping("/{id}/test")
    public ConnexionTester.Resultat tester(@PathVariable Long id) {
        Connexion c = service.pourTest(id);
        if (c == null) {
            throw new ResourceNotFoundException("Connexion introuvable : " + id);
        }
        auth.assertDroit(c.getEnvironment(), c.getApplication(), TypeDroit.CONNEXION, ActionDroit.WRITE);
        return connexionTester.tester(c);
    }

    private void refuserSiReferencee(Connexion c, String action) {
        List<String> jobs = service.jobsReferencant(c);
        if (!jobs.isEmpty()) {
            throw new ConflictException("Connexion utilisée par le(s) job(s) : " + String.join(", ", jobs)
                    + " (elle ne peut pas être " + action + ")");
        }
    }

    private static void verifier(ConnexionRequest req, Application app) {
        String probleme = ConnexionService.probleme(req.name(), req.type(), req.options());
        if (probleme == null) {
            probleme = ConnexionService.problemeDeSmtp(req.type(), req.host(), req.port(), req.username(),
                    req.secretRef(), req.options());
        }
        if (probleme == null) {
            probleme = ConnexionService.problemeDeReference(app.getCode(), req.secretRef());
        }
        if (probleme == null) {
            probleme = ConnexionService.problemeDeChamps(req.type(), req.host(), req.port(), req.username(),
                    req.secretRef(), req.options());
        }
        if (probleme != null) {
            throw new IllegalArgumentException(probleme);
        }
    }

    private static void appliquer(Connexion c, ConnexionRequest req) {
        c.setName(req.name());
        c.setType(req.type());
        c.setHost(req.host());
        c.setPort(req.port());
        c.setUsername(req.username());
        c.setSecretRef(req.secretRef());
        c.setOptions(req.options());
    }

    private static void marquer(List<String> champs, String champ, Object avant, Object apres) {
        if (!Objects.equals(avant, apres)) {
            champs.add(champ);
        }
    }

    private static String cible(Long id) {
        return "connexion " + id;
    }

    private Connexion find(Long id) {
        return repository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Connexion introuvable : " + id));
    }

    private Application application(Long id) {
        return applicationRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Application introuvable : " + id));
    }
}
