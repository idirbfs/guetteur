package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.repository.EnvironmentRepository;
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
 * Connexions JDBC / SSH / SMTP / KAFKA d'un environnement (nom unique par environnement). Ne manipule que la RÉFÉRENCE du secret ({@code secretRef}),
 * jamais sa valeur ; l'audit ne contient ni la référence ni les options.
 */
@Tag(name = "Connexions", description = "Connexions JDBC, SSH, SMTP et Kafka d'environnement")
@RestController
@RequestMapping("/api/v1/connexions")
public class ConnexionController {

    public record ConnexionRequest(@NotNull Long environmentId, @NotBlank String name, @NotNull ConnexionType type,
                                   String host, Integer port, String username, String secretRef, String options) {
    }

    public record ConnexionView(Long id, Long environmentId, String environmentCode, String name, ConnexionType type, String host,
                                Integer port, String username, String secretRef, String options) {
        static ConnexionView of(Connexion c) {
            return new ConnexionView(c.getId(), c.getEnvironment().getId(), c.getEnvironment().getCode(), c.getName(), c.getType(), c.getHost(),
                    c.getPort(), c.getUsername(), c.getSecretRef(), c.getOptions());
        }
    }

    private final ConnexionRepository repository;
    private final EnvironmentRepository environmentRepository;
    private final ConnexionService service;
    private final ConnexionTester connexionTester;
    private final AppAuth auth;
    private final AuditService audit;

    public ConnexionController(ConnexionRepository repository, EnvironmentRepository environmentRepository,
                               ConnexionService service, ConnexionTester connexionTester, AppAuth auth,
                               AuditService audit) {
        this.repository = repository;
        this.environmentRepository = environmentRepository;
        this.service = service;
        this.connexionTester = connexionTester;
        this.auth = auth;
        this.audit = audit;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public List<ConnexionView> list(@RequestParam(required = false) Long environmentId) {
        if (environmentId == null) {
            throw new RequeteInvalide("environmentId est obligatoire");
        }
        // seules les connexions lisibles : un environnement sans droit de lecture donne une liste vide
        AppAuth.Acces lisibles = auth.acces(TypeDroit.CONNEXION, ActionDroit.READ);
        return repository.findByEnvironment_IdOrderByName(environmentId).stream()
                .filter(c -> lisibles.permet(c.getEnvironment()))
                .map(ConnexionView::of).toList();
    }

    @GetMapping("/{id}")
    @Transactional(readOnly = true)
    public ConnexionView get(@PathVariable Long id) {
        Connexion c = find(id);
        auth.assertDroit(c.getEnvironment(), TypeDroit.CONNEXION, ActionDroit.READ);
        return ConnexionView.of(c);
    }

    @PostMapping
    @Transactional
    public ConnexionView create(@Valid @RequestBody ConnexionRequest req,
                                @RequestHeader(value = "X-Operator", required = false) String who) {
        Environment environnement = environnement(req.environmentId());
        auth.assertDroit(environnement, TypeDroit.CONNEXION, ActionDroit.WRITE);
        verifier(req, environnement);
        if (repository.existsByEnvironment_IdAndName(environnement.getId(), req.name())) {
            throw new ConflictException("Connexion déjà définie : " + req.name());
        }
        Connexion c = new Connexion();
        c.setEnvironment(environnement);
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
        auth.assertDroit(c.getEnvironment(), TypeDroit.CONNEXION, ActionDroit.WRITE);
        if (!c.getEnvironment().getId().equals(req.environmentId())) {
            throw new RequeteInvalide("L'environnement d'une connexion ne peut pas être modifié");
        }
        verifier(req, c.getEnvironment(), c.getPrefixeSecretHerite());
        if (!c.getName().equals(req.name())) {
            if (repository.existsByEnvironment_IdAndName(c.getEnvironment().getId(), req.name())) {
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
        auth.assertDroit(c.getEnvironment(), TypeDroit.CONNEXION, ActionDroit.WRITE);
        refuserSiReferencee(c, "supprimée");
        String nom = c.getName();
        AuditService.Contexte contexte = audit.contexteDe(cible(id)); // avant la suppression
        repository.delete(c);
        audit.record("DELETE_CONNEXION", cible(id), OperatorIdentity.resolve(who),
                "connexion « " + nom + " » supprimée", contexte);
    }

    /** Diagnostic sans lancer de job : toujours 200, {@code ok=false} + message (sans secret) en cas d'échec. */
    @PostMapping("/{id}/test")
    public ConnexionTester.Resultat tester(@PathVariable Long id) {
        Connexion c = service.pourTest(id);
        if (c == null) {
            throw new ResourceNotFoundException("Connexion introuvable : " + id);
        }
        auth.assertDroit(c.getEnvironment(), TypeDroit.CONNEXION, ActionDroit.WRITE);
        return connexionTester.tester(c);
    }

    private void refuserSiReferencee(Connexion c, String action) {
        List<String> jobs = service.jobsReferencant(c);
        if (!jobs.isEmpty()) {
            throw new ConflictException("Connexion utilisée par le(s) job(s) : " + String.join(", ", jobs)
                    + " (elle ne peut pas être " + action + ")");
        }
    }

    private static void verifier(ConnexionRequest req, Environment environnement) {
        verifier(req, environnement, null);
    }

    private static void verifier(ConnexionRequest req, Environment environnement, String prefixeHerite) {
        String probleme = ConnexionService.probleme(req.name(), req.type(), req.options());
        if (probleme == null) {
            probleme = ConnexionService.problemeDeSmtp(req.type(), req.host(), req.port(), req.username(),
                    req.secretRef(), req.options());
        }
        if (probleme == null) {
            probleme = ConnexionService.problemeDeReference(environnement.getCode(), prefixeHerite, req.secretRef());
        }
        if (probleme == null) {
            probleme = ConnexionService.problemeDeChamps(req.type(), req.host(), req.port(), req.username(),
                    req.secretRef(), req.options());
        }
        if (probleme != null) {
            throw new RequeteInvalide(probleme);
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

    private Environment environnement(Long id) {
        return environmentRepository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Environnement introuvable : " + id));
    }
}
