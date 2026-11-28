package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.CatalogueDroits;
import com.homelab.app.securite.CodeDroit;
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

@Tag(name = "Environnements", description = "Environnements et graphe de leurs applications")
@RestController
@RequestMapping("/api/v1/environments")
public class EnvironmentController {

    /** Limite des positions (même plage que les étapes, V10). */
    static final double BORNE_POSITION = com.homelab.app.scheduler.ChainDesignService.POSITION_MAX;

    public record EnvironmentRequest(@NotBlank String code, String description) {
    }

    /** Environnement et nombre d'applications (chaînes) visibles par l'utilisateur. */
    public record EnvironmentView(Long id, String code, String description, long applicationCount) {
    }

    /** Application d'un environnement : {@code id} = identifiant de la chaîne ; {@code etat} = statut de sa dernière production (nul si aucune) ; {@code environmentCode} = portée {@code ENV:<code>} de ses droits. */
    public record ApplicationView(Long id, String name, ProductionStatus etat, Double x, Double y,
                                  String environmentCode) {
    }

    public record PositionRequest(@NotNull Long id, Double x, Double y) {
    }

    private final EnvironmentRepository repository;
    private final ChainRepository chainRepository;
    private final ProductionRepository productionRepository;
    private final AppAuth auth;
    private final AuditService audit;
    private final CatalogueDroits catalogueDroits;

    public EnvironmentController(EnvironmentRepository repository, ChainRepository chainRepository,
                                 ProductionRepository productionRepository, AppAuth auth, AuditService audit,
                                 CatalogueDroits catalogueDroits) {
        this.catalogueDroits = catalogueDroits;
        this.repository = repository;
        this.chainRepository = chainRepository;
        this.productionRepository = productionRepository;
        this.auth = auth;
        this.audit = audit;
    }

    /**
     * Environnements : tous avec {@code GLOBAL:ENVIRONNEMENT:READ} ; sinon ceux où la personne lit au moins une application
     * (droit d'environnement ou d'application). Les comptes ne comptent que les applications lisibles.
     */
    @GetMapping
    @Transactional(readOnly = true)
    public List<EnvironmentView> list() {
        boolean tous = auth.possedeGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.READ);
        AppAuth.Acces lisibles = auth.acces(TypeDroit.CHAINE, ActionDroit.READ);
        Map<Long, Long> comptes = new HashMap<>();
        for (Chain c : chainRepository.findAll()) {
            if (lisibles.permet(c)) {
                comptes.merge(c.getEnvironmentId(), 1L, Long::sum);
            }
        }
        return repository.findAll().stream()
                .filter(e -> tous || comptes.containsKey(e.getId()) || lisibles.permetEnvironnement(e.getCode()))
                .map(e -> new EnvironmentView(e.getId(), e.getCode(), e.getDescription(), comptes.getOrDefault(e.getId(), 0L)))
                .toList();
    }

    @GetMapping("/{id}")
    @Transactional(readOnly = true)
    public Environment get(@PathVariable Long id) {
        Environment env = find(id);
        if (!auth.possedeGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.READ)) {
            AppAuth.Acces lisibles = auth.acces(TypeDroit.CHAINE, ActionDroit.READ);
            boolean uneApplication = chainRepository.findByEnvironmentIdOrderByName(id).stream().anyMatch(lisibles::permet);
            if (!uneApplication && !lisibles.permetEnvironnement(env.getCode())) {
                auth.assertDroitGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.READ); // 403 nommant le droit global
            }
        }
        return env;
    }

    /**
     * Applications de l'environnement dont l'utilisateur peut lire la chaîne (CHAINE READ), triées par nom.
     * Pas de droit d'environnement exigé : un utilisateur qui n'a que des droits d'application voit les siennes.
     */
    @GetMapping("/{id}/applications")
    @Transactional(readOnly = true)
    public List<ApplicationView> applications(@PathVariable Long id) {
        String codeEnvironnement = find(id).getCode();
        AppAuth.Acces lisibles = auth.acces(TypeDroit.CHAINE, ActionDroit.READ);
        List<Chain> chaines = chainRepository.findByEnvironmentIdOrderByName(id).stream()
                .filter(lisibles::permet)
                .sorted(Comparator.comparing(Chain::getName, String.CASE_INSENSITIVE_ORDER))
                .toList();
        Map<Long, ProductionStatus> etats = new HashMap<>();
        if (!chaines.isEmpty()) {
            for (Object[] ligne : productionRepository.dernierStatutParChaine(chaines.stream().map(Chain::getId).toList())) {
                etats.put((Long) ligne[0], (ProductionStatus) ligne[1]);
            }
        }
        return chaines.stream()
                .map(c -> new ApplicationView(c.getId(), c.getName(), etats.get(c.getId()), c.getEnvX(), c.getEnvY(), codeEnvironnement))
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
                throw new RequeteInvalide("Application en double dans les positions : " + p.id());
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
                throw new RequeteInvalide("L'application " + p.id() + " n'appartient pas à l'environnement " + id);
            }
            if (!toutEcrire) {
                auth.assertDroit(chain, TypeDroit.CHAINE, ActionDroit.WRITE);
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
            throw new RequeteInvalide("Position de l'application " + p.id() + " : x et y vont ensemble");
        }
        if (p.x() != null && !(Math.abs(p.x()) <= BORNE_POSITION && Math.abs(p.y()) <= BORNE_POSITION)) {
            throw new RequeteInvalide("Position de l'application " + p.id() + " : x et y doivent être dans [-100000 ; 100000]");
        }
    }

    @PostMapping
    @Transactional
    public Environment create(@Valid @RequestBody EnvironmentRequest req) {
        auth.assertDroitGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.WRITE);
        verifierCode(req.code());
        Environment env = new Environment();
        env.setCode(req.code());
        env.setDescription(req.description());
        Environment saved = repository.save(env);
        catalogueDroits.environnementCree(saved); // droits ENV:<code>, donnés aux profils système
        return saved;
    }

    @PutMapping("/{id}")
    @Transactional
    public Environment update(@PathVariable Long id, @Valid @RequestBody EnvironmentRequest req) {
        auth.assertDroitGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.WRITE);
        Environment env = find(id);
        boolean renomme = !req.code().equals(env.getCode());
        if (renomme) {
            verifierCode(req.code());
        }
        env.setCode(req.code());
        env.setDescription(req.description());
        Environment saved = repository.save(env);
        if (renomme) {
            catalogueDroits.environnementRenomme(saved); // la portée ENV:<ancien> devient ENV:<nouveau>, profils inchangés
        }
        return saved;
    }

    @DeleteMapping("/{id}")
    @Transactional
    public void delete(@PathVariable Long id) {
        auth.assertDroitGlobal(TypeDroit.ENVIRONNEMENT, ActionDroit.WRITE);
        if (chainRepository.countByEnvironmentId(id) > 0) {
            throw new ConflictException("Environnement non vide : supprimez ou déplacez ses applications d'abord");
        }
        repository.deleteById(id);
        catalogueDroits.porteeSupprimee(); // les droits ENV:<code> partent par cascade ; invalide les caches
    }

    /** Le code sert de portée de droit ({@code ENV:<code>}) : lettres majuscules, chiffres, « _ » et « - », 32 au plus. */
    private static void verifierCode(String code) {
        if (!CodeDroit.codeEnvironnementValide(code)) {
            throw new RequeteInvalide(
                    "Code d'environnement invalide : majuscules, chiffres, « _ » et « - » seulement (32 caractères au plus)");
        }
    }

    private Environment find(Long id) {
        return repository.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Environnement introuvable : " + id));
    }
}
