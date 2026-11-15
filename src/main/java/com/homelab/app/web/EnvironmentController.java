package com.homelab.app.web;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping({"/api/v1/environments", "/api/environments"})
public class EnvironmentController {

    /** Limite des positions (même plage que les étapes, V10). */
    static final double BORNE_POSITION = 100000;

    public record EnvironmentRequest(@NotBlank String code, String description) {
    }

    /** Environnement et nombre d'applications (chaînes) visibles par l'utilisateur. */
    public record EnvironmentView(Long id, String code, String description, long applicationCount) {
    }

    /** Application d'un environnement : {@code id} = identifiant de la chaîne ; {@code etat} = statut de sa dernière production (nul si aucune). */
    public record ApplicationView(Long id, String name, String groupe, ProductionStatus etat, Double x, Double y) {
    }

    public record PositionRequest(@NotNull Long id, Double x, Double y) {
    }

    private final EnvironmentRepository repository;
    private final ChainRepository chainRepository;
    private final ProductionRepository productionRepository;
    private final AppAuth auth;
    private final AuditService audit;

    public EnvironmentController(EnvironmentRepository repository, ChainRepository chainRepository,
                                 ProductionRepository productionRepository, AppAuth auth, AuditService audit) {
        this.repository = repository;
        this.chainRepository = chainRepository;
        this.productionRepository = productionRepository;
        this.auth = auth;
        this.audit = audit;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public List<EnvironmentView> list() {
        auth.assertDroitGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.READ);
        Set<String> lisibles = auth.applicationsLisibles(TypeDroit.CHAINE);
        Map<Long, Long> comptes = new HashMap<>();
        for (Chain c : chainRepository.findAll()) {
            if (AppAuth.dans(lisibles, c.getApplication().getCode())) {
                comptes.merge(c.getEnvironmentId(), 1L, Long::sum);
            }
        }
        return repository.findAll().stream()
                .map(e -> new EnvironmentView(e.getId(), e.getCode(), e.getDescription(), comptes.getOrDefault(e.getId(), 0L)))
                .toList();
    }

    @GetMapping("/{id}")
    public Environment get(@PathVariable Long id) {
        auth.assertDroitGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.READ);
        return find(id);
    }

    /**
     * Applications de l'environnement dont l'utilisateur peut lire la chaîne (CHAINE READ), triées par nom.
     * Pas de droit d'environnement exigé : un utilisateur qui n'a que des droits d'application voit les siennes.
     */
    @GetMapping("/{id}/applications")
    @Transactional(readOnly = true)
    public List<ApplicationView> applications(@PathVariable Long id) {
        find(id);
        Set<String> lisibles = auth.applicationsLisibles(TypeDroit.CHAINE);
        List<Chain> chaines = chainRepository.findByEnvironmentIdOrderByName(id).stream()
                .filter(c -> AppAuth.dans(lisibles, c.getApplication().getCode()))
                .sorted(Comparator.comparing(Chain::getName, String.CASE_INSENSITIVE_ORDER))
                .toList();
        Map<Long, ProductionStatus> etats = new HashMap<>();
        if (!chaines.isEmpty()) {
            for (Object[] ligne : productionRepository.dernierStatutParChaine(chaines.stream().map(Chain::getId).toList())) {
                etats.put((Long) ligne[0], (ProductionStatus) ligne[1]);
            }
        }
        return chaines.stream()
                .map(c -> new ApplicationView(c.getId(), c.getName(), c.getGroupe(), etats.get(c.getId()), c.getEnvX(), c.getEnvY()))
                .toList();
    }

    /**
     * Enregistre les positions des applications dans le graphe de l'environnement. Droit : ENVIRONNEMENT WRITE
     * global, ou à défaut CHAINE WRITE sur chaque chaîne concernée. Tout est validé avant la première écriture ;
     * x et y vont ensemble (les deux nuls effacent la position), bornés à ±100000.
     */
    @PutMapping("/{id}/positions")
    @Transactional
    public void positions(@PathVariable Long id, @RequestBody List<@Valid PositionRequest> positions,
                          @RequestHeader(value = "X-Operator", required = false) String who) {
        find(id);
        Set<Long> dejaVus = new HashSet<>();
        for (PositionRequest p : positions) {
            if (!dejaVus.add(p.id())) {
                throw new IllegalArgumentException("Application en double dans les positions : " + p.id());
            }
            valider(p);
        }
        boolean toutEcrire = auth.possedeGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.WRITE);
        // verrou de ligne chaîne dans l'ordre des identifiants (pas d'interblocage entre deux requêtes)
        List<PositionRequest> triees = new ArrayList<>(positions);
        triees.sort(Comparator.comparing(PositionRequest::id));
        for (PositionRequest p : triees) {
            Chain chain = chainRepository.lockById(p.id())
                    .orElseThrow(() -> new ResourceNotFoundException("Application introuvable : " + p.id()));
            if (!id.equals(chain.getEnvironmentId())) {
                throw new IllegalArgumentException("L'application " + p.id() + " n'appartient pas à l'environnement " + id);
            }
            if (!toutEcrire) {
                auth.assertDroit(chain.getApplication(), TypeDroit.CHAINE, ActionDroit.WRITE);
            }
        }
        for (PositionRequest p : triees) {
            chainRepository.positionner(p.id(), p.x(), p.y());
        }
        if (!triees.isEmpty()) {
            audit.record("UPDATE_ENVIRONMENT_POSITIONS", "environment " + id, OperatorIdentity.resolve(who),
                    "positions de " + triees.size() + " application(s) enregistrées");
        }
    }

    private static void valider(PositionRequest p) {
        if ((p.x() == null) != (p.y() == null)) {
            throw new IllegalArgumentException("Position de l'application " + p.id() + " : x et y vont ensemble");
        }
        if (p.x() != null && !(Math.abs(p.x()) <= BORNE_POSITION && Math.abs(p.y()) <= BORNE_POSITION)) {
            throw new IllegalArgumentException("Position de l'application " + p.id() + " : x et y doivent être dans [-100000 ; 100000]");
        }
    }

    @PostMapping
    public Environment create(@Valid @RequestBody EnvironmentRequest req) {
        auth.assertDroitGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.WRITE);
        Environment env = new Environment();
        env.setCode(req.code());
        env.setDescription(req.description());
        return repository.save(env);
    }

    @PutMapping("/{id}")
    public Environment update(@PathVariable Long id, @Valid @RequestBody EnvironmentRequest req) {
        auth.assertDroitGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.WRITE);
        Environment env = find(id);
        env.setCode(req.code());
        env.setDescription(req.description());
        return repository.save(env);
    }

    @DeleteMapping("/{id}")
    public void delete(@PathVariable Long id) {
        auth.assertDroitGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.WRITE);
        if (chainRepository.countByEnvironmentId(id) > 0) {
            throw new ConflictException("Environnement non vide : supprimez ou déplacez ses applications d'abord");
        }
        repository.deleteById(id);
    }

    private Environment find(Long id) {
        return repository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Environnement introuvable : " + id));
    }
}
