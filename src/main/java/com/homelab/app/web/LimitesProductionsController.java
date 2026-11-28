package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Environment;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.limites.LimiteProductions;
import com.homelab.app.scheduler.limites.LimitesProductions;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import org.springframework.http.HttpStatus;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Plafonds de productions simultanées (global, par environnement, par application). Lecture = administration READ,
 * écriture = administration WRITE ; chaque écriture et son audit forment une seule transaction. Ne touche jamais à {@code chain.version} ni à une proposition.
 */
@Tag(name = "Administration", description = "Profils, droits, utilisateurs, rétention et limites de productions")
@RestController
@RequestMapping("/api/v1/admin/limites")
public class LimitesProductionsController {

    public record PlafondRequete(Integer plafond) {
    }

    public record PlafondEnvironnement(String code, int plafond) {
    }

    public record PlafondApplication(long id, String nom, int plafond) {
    }

    public record LimitesVue(int global, List<PlafondEnvironnement> environnements, List<PlafondApplication> applications) {
    }

    private final LimitesProductions limites;
    private final EnvironmentRepository environnements;
    private final ChainRepository chaines;
    private final AppAuth auth;
    private final AuditService audit;

    public LimitesProductionsController(LimitesProductions limites, EnvironmentRepository environnements,
                                        ChainRepository chaines, AppAuth auth, AuditService audit) {
        this.limites = limites;
        this.environnements = environnements;
        this.chaines = chaines;
        this.auth = auth;
        this.audit = audit;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public LimitesVue lire() {
        auth.assertDroitGlobal(TypeDroit.ADMINISTRATION, ActionDroit.READ);
        int global = 1;
        List<PlafondEnvironnement> envs = new ArrayList<>();
        List<PlafondApplication> apps = new ArrayList<>();
        for (LimiteProductions l : limites.lignes()) {
            switch (l.getPortee()) {
                case "GLOBAL" -> global = l.getPlafond();
                case "ENVIRONNEMENT" -> environnements.findById(l.getEnvironmentId())
                        .ifPresent(e -> envs.add(new PlafondEnvironnement(e.getCode(), l.getPlafond())));
                case "APPLICATION" -> chaines.findById(l.getChainId())
                        .ifPresent(c -> apps.add(new PlafondApplication(c.getId(), c.getName(), l.getPlafond())));
                default -> { }
            }
        }
        envs.sort(Comparator.comparing(PlafondEnvironnement::code));
        apps.sort(Comparator.comparing(PlafondApplication::nom).thenComparing(PlafondApplication::id));
        return new LimitesVue(global, envs, apps);
    }

    @PutMapping("/global")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void fixerGlobal(@RequestBody PlafondRequete req, @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.ADMINISTRATION, ActionDroit.WRITE);
        int valeur = valider(req);
        String auteur = OperatorIdentity.resolve(who);
        int ancien = limites.global();
        limites.fixerGlobal(valeur, auteur);
        audit.record("UPDATE_LIMITE_PRODUCTIONS", "global", auteur, "plafond global " + ancien + " → " + valeur);
    }

    @PutMapping("/environnements/{code}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void fixerEnvironnement(@PathVariable String code, @RequestBody PlafondRequete req,
                                   @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.ADMINISTRATION, ActionDroit.WRITE);
        int valeur = valider(req);
        Environment env = environnement(code);
        String auteur = OperatorIdentity.resolve(who);
        Integer ancien = limites.derogationEnvironnement(env.getId());
        limites.fixerEnvironnement(env.getId(), valeur, auteur);
        audit.record("UPDATE_LIMITE_PRODUCTIONS", "environment " + env.getId(), auteur,
                "plafond de l'environnement « " + env.getCode() + " » " + (ancien == null ? "aucun" : ancien) + " → " + valeur);
    }

    @DeleteMapping("/environnements/{code}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void retirerEnvironnement(@PathVariable String code, @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.ADMINISTRATION, ActionDroit.WRITE);
        Environment env = environnement(code);
        Integer ancien = limites.derogationEnvironnement(env.getId());
        if (ancien == null) {
            return;
        }
        limites.retirerEnvironnement(env.getId());
        audit.record("UPDATE_LIMITE_PRODUCTIONS", "environment " + env.getId(), OperatorIdentity.resolve(who),
                "plafond de l'environnement « " + env.getCode() + " » " + ancien + " → retiré");
    }

    @PutMapping("/applications/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void fixerApplication(@PathVariable Long id, @RequestBody PlafondRequete req,
                                 @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.ADMINISTRATION, ActionDroit.WRITE);
        int valeur = valider(req);
        Chain chaine = application(id);
        String auteur = OperatorIdentity.resolve(who);
        Integer ancien = limites.derogationApplication(id);
        limites.fixerApplication(id, valeur, auteur);
        audit.record("UPDATE_LIMITE_PRODUCTIONS", "chain " + id, auteur,
                "plafond de l'application « " + chaine.getName() + " » " + (ancien == null ? "aucun" : ancien) + " → " + valeur);
    }

    @DeleteMapping("/applications/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    @Transactional
    public void retirerApplication(@PathVariable Long id, @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.ADMINISTRATION, ActionDroit.WRITE);
        Chain chaine = application(id);
        Integer ancien = limites.derogationApplication(id);
        if (ancien == null) {
            return;
        }
        limites.retirerApplication(id);
        audit.record("UPDATE_LIMITE_PRODUCTIONS", "chain " + id, OperatorIdentity.resolve(who),
                "plafond de l'application « " + chaine.getName() + " » " + ancien + " → retiré");
    }

    /** Le plafond global ne se retire pas : il y a toujours un plafond. */
    @DeleteMapping("/global")
    public void refuserLeRetraitDuGlobal() {
        auth.assertDroitGlobal(TypeDroit.ADMINISTRATION, ActionDroit.WRITE);
        throw new RequeteInvalide("Le plafond global ne peut pas être retiré : modifiez sa valeur");
    }

    /** Entier de 1 à 1 000. */
    static int valider(PlafondRequete req) {
        if (req == null || req.plafond() == null || req.plafond() < 1 || req.plafond() > 1000) {
            throw new RequeteInvalide("Le plafond doit être un entier compris entre 1 et 1000");
        }
        return req.plafond();
    }

    private Environment environnement(String code) {
        return environnements.findByCode(code)
                .orElseThrow(() -> new ResourceNotFoundException("Environnement introuvable : " + code));
    }

    private Chain application(Long id) {
        return chaines.findById(id).orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + id));
    }
}
