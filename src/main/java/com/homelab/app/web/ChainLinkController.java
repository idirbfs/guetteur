package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.domain.ChainLink;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.scheduler.ChainLinkService;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotNull;
import org.springframework.web.bind.annotation.*;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Liens exécutables entre applications (chaînes) : contrat consommé par le graphe d'environnement. */
@Tag(name = "Liens entre applications", description = "Liens exécutables entre applications d'un environnement")
@RestController
@RequestMapping("/api/v1/links")
public class ChainLinkController {

    public record LinkRequest(@NotNull Long fromId, @NotNull Long toId, @NotNull DependencyCondition condition) {
    }

    public record LinkUpdate(@NotNull DependencyCondition condition) {
    }

    public record LinkView(Long id, Long fromId, Long toId, DependencyCondition condition) {
        static LinkView of(ChainLink l) {
            return new LinkView(l.getId(), l.getFromChainId(), l.getToChainId(), l.getCondition());
        }
    }

    private final ChainLinkService service;

    public ChainLinkController(ChainLinkService service) {
        this.service = service;
    }

    @GetMapping
    public List<LinkView> list(@RequestParam(required = false) String chainIds) {
        Set<Long> ids = null;
        if (chainIds != null) {
            ids = new HashSet<>();
            for (String s : chainIds.split(",")) {
                if (!s.isBlank()) {
                    try {
                        ids.add(Long.parseLong(s.trim()));
                    } catch (NumberFormatException e) {
                        throw new RequeteInvalide("Identifiant d'application invalide : " + s);
                    }
                }
            }
        }
        return service.lister(ids).stream().map(LinkView::of).toList();
    }

    @PostMapping
    public LinkView create(@Valid @RequestBody LinkRequest req, @RequestHeader(value = "X-Operator", required = false) String who) {
        return LinkView.of(service.creer(req.fromId(), req.toId(), req.condition(), OperatorIdentity.resolve(who)));
    }

    @PutMapping("/{id}")
    public LinkView update(@PathVariable Long id, @Valid @RequestBody LinkUpdate req,
                           @RequestHeader(value = "X-Operator", required = false) String who) {
        return LinkView.of(service.modifier(id, req.condition(), OperatorIdentity.resolve(who)));
    }

    @DeleteMapping("/{id}")
    public void delete(@PathVariable Long id, @RequestHeader(value = "X-Operator", required = false) String who) {
        service.supprimer(id, OperatorIdentity.resolve(who));
    }
}
