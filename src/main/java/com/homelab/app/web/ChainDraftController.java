package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDraft;
import com.homelab.app.repository.ChainDraftRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;

/**
 * Brouillon de conception d'une chaîne, enregistré par utilisateur (un brouillon par chaîne et par auteur). Le contenu est
 * l'instantané de l'éditeur (jamais de secret ni d'URL de webhook : l'éditeur ne les écrit pas). Écrire ou supprimer un
 * brouillon ne touche pas à la chaîne : sa version ne change pas et aucun verrou de ligne {@code chain} n'est pris. Droit
 * d'écriture sur les chaînes de l'application exigé (c'est celui de la conception). Auteur : l'identité authentifiée ;
 * sécurité coupée : l'en-tête {@code X-Operator} (« console » par défaut), comme l'audit.
 */
@Tag(name = "Brouillons", description = "Brouillons de conception par utilisateur")
@RestController
@RequestMapping("/api/v1/chains")
public class ChainDraftController {

    /** Taille maximale du contenu (caractères JSON) : un brouillon d'éditeur reste très en deçà. */
    static final int CONTENU_MAX = com.homelab.app.scheduler.ChainProposalService.CONTENU_MAX;

    public record BrouillonRequete(Long baseVersion, JsonNode state) {
    }

    public record BrouillonVue(long baseVersion, Instant savedAt, JsonNode state) {
    }

    private final ChainRepository chains;
    private final ChainDraftRepository drafts;
    private final AppAuth auth;
    private final ObjectMapper json;

    public ChainDraftController(ChainRepository chains, ChainDraftRepository drafts, AppAuth auth, ObjectMapper json) {
        this.chains = chains;
        this.drafts = drafts;
        this.auth = auth;
        this.json = json;
    }

    private Chain chaine(Long id) {
        Chain c = chains.findById(id).orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + id));
        auth.assertDroit(c, TypeDroit.CHAINE, ActionDroit.WRITE);
        return c;
    }

    private String auteur(String header) {
        return auth.isEnabled() ? auth.operatorName() : OperatorIdentity.resolve(header);
    }

    @GetMapping("/{id}/draft")
    @Transactional(readOnly = true)
    public ResponseEntity<BrouillonVue> lire(@PathVariable Long id,
                                             @RequestHeader(value = "X-Operator", required = false) String who) {
        chaine(id);
        ChainDraft d = drafts.findByChainIdAndOwner(id, auteur(who)).orElse(null);
        if (d == null) {
            return ResponseEntity.noContent().build();
        }
        try {
            return ResponseEntity.ok(new BrouillonVue(d.getBaseVersion(), d.getSavedAt(), json.readTree(d.getContent())));
        } catch (Exception e) {
            // contenu illisible : comme s'il n'existait pas (l'éditeur repart de l'état publié)
            return ResponseEntity.noContent().build();
        }
    }

    @PutMapping("/{id}/draft")
    @Transactional
    public BrouillonVue enregistrer(@PathVariable Long id, @RequestBody BrouillonRequete req,
                                    @RequestHeader(value = "X-Operator", required = false) String who) {
        chaine(id);
        if (req == null || req.baseVersion() == null || req.baseVersion() < 0) {
            throw new RequeteInvalide("baseVersion obligatoire (entier positif ou nul)");
        }
        if (req.state() == null || !req.state().isObject()) {
            throw new RequeteInvalide("state obligatoire : l'instantané du brouillon (objet JSON)");
        }
        String contenu = req.state().toString();
        if (contenu.length() > CONTENU_MAX) {
            throw new RequeteInvalide("Brouillon trop volumineux (maximum " + CONTENU_MAX + " caractères)");
        }
        String auteur = auteur(who);
        ChainDraft d = drafts.findByChainIdAndOwner(id, auteur).orElseGet(() -> new ChainDraft(id, auteur));
        d.setBaseVersion(req.baseVersion());
        d.setContent(contenu);
        d.setSavedAt(Instant.now());
        drafts.save(d);
        return new BrouillonVue(d.getBaseVersion(), d.getSavedAt(), req.state());
    }

    @DeleteMapping("/{id}/draft")
    @Transactional
    public ResponseEntity<Void> supprimer(@PathVariable Long id,
                                          @RequestHeader(value = "X-Operator", required = false) String who) {
        chaine(id);
        drafts.supprimer(id, auteur(who));
        return ResponseEntity.noContent().build();
    }
}
