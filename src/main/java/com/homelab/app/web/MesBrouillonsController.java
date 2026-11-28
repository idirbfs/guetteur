package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDraft;
import com.homelab.app.repository.ChainDraftRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Brouillons de conception de la personne, toutes chaînes confondues (le nombre s'affiche à côté de « Conception »). Un
 * brouillon par chaîne et par auteur : il n'y a pas de limite au nombre de chaînes. Les chaînes dont la personne n'a plus le
 * droit d'écriture ne sont pas listées. Le contenu n'est pas renvoyé (c'est {@code GET /chains/{id}/draft}).
 */
@Tag(name = "Brouillons", description = "Brouillons de conception par utilisateur")
@RestController
@RequestMapping("/api/v1/drafts")
public class MesBrouillonsController {

    public record BrouillonResume(long chainId, String chainName, String environmentCode, long baseVersion, Instant savedAt,
                                  boolean stale) {
    }

    private final ChainDraftRepository drafts;
    private final ChainRepository chains;
    private final AppAuth auth;

    public MesBrouillonsController(ChainDraftRepository drafts, ChainRepository chains, AppAuth auth) {
        this.drafts = drafts;
        this.chains = chains;
        this.auth = auth;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public List<BrouillonResume> mesBrouillons(@RequestHeader(value = "X-Operator", required = false) String who) {
        String auteur = auth.isEnabled() ? auth.operatorName() : OperatorIdentity.resolve(who);
        AppAuth.Acces ecriture = auth.acces(TypeDroit.CHAINE, ActionDroit.WRITE);
        List<BrouillonResume> out = new ArrayList<>();
        for (ChainDraft d : drafts.deLAuteur(auteur)) {
            Chain c = chains.findById(d.getChainId()).orElse(null);
            if (c == null || !ecriture.permet(c)) {
                continue;
            }
            out.add(new BrouillonResume(c.getId(), c.getName(), c.getEnvironmentCode(), d.getBaseVersion(), d.getSavedAt(),
                    d.getBaseVersion() != chains.currentVersion(c.getId())));
        }
        return out;
    }
}
