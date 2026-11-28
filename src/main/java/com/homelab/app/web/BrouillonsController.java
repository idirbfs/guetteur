package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDraft;
import com.homelab.app.repository.ChainDraftRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Liste des brouillons de conception de l'auteur courant (rubrique « Brouillons » de l'espace de travail), avec un résumé
 * des changements. Même règle d'auteur et de droits que {@link MesBrouillonsController} (écriture sur la chaîne), qui
 * reste inchangé. Le contenu du brouillon, les {@code taskPayload} et les secrets ne sont jamais renvoyés : les étapes
 * modifiées ne sont pas calculées ici (comparaison profonde), l'écran « Comparer » les montre.
 */
@Tag(name = "Brouillons", description = "Brouillons de conception par utilisateur")
@RestController
@RequestMapping("/api/v1/brouillons")
public class BrouillonsController {

    public record Resume(int etapesAjoutees, int etapesSupprimees, int liens, int declencheurs) {
        static final Resume NUL = new Resume(0, 0, 0, 0);
    }

    public record BrouillonVue(long chainId, String chainName, String environmentCode, long baseVersion, long versionPubliee,
                               Instant savedAt, Resume resume) {
    }

    private static final Logger LOG = LoggerFactory.getLogger(BrouillonsController.class);

    private final ChainDraftRepository drafts;
    private final ChainRepository chains;
    private final ChainStepRepository steps;
    private final AppAuth auth;
    private final ObjectMapper json;

    public BrouillonsController(ChainDraftRepository drafts, ChainRepository chains, ChainStepRepository steps, AppAuth auth,
                                ObjectMapper json) {
        this.drafts = drafts;
        this.chains = chains;
        this.steps = steps;
        this.auth = auth;
        this.json = json;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public List<BrouillonVue> lister(@RequestHeader(value = "X-Operator", required = false) String who) {
        String auteur = auth.isEnabled() ? auth.operatorName() : OperatorIdentity.resolve(who);
        AppAuth.Acces ecriture = auth.acces(TypeDroit.CHAINE, ActionDroit.WRITE);
        List<BrouillonVue> out = new ArrayList<>();
        for (ChainDraft d : drafts.deLAuteur(auteur)) { // déjà trié par savedAt décroissant
            Chain c = chains.findById(d.getChainId()).orElse(null);
            if (c == null || !ecriture.permet(c)) {
                continue;
            }
            out.add(new BrouillonVue(c.getId(), c.getName(), c.getEnvironmentCode(), d.getBaseVersion(),
                    chains.currentVersion(c.getId()), d.getSavedAt(), resume(c.getId(), d.getContent())));
        }
        return out;
    }

    /** Résumé du contenu ; zéros si le contenu est illisible ou sans tableau {@code steps} (la ligne reste listée). */
    private Resume resume(long chainId, String contenu) {
        JsonNode racine;
        try {
            racine = json.readTree(contenu);
        } catch (JsonProcessingException e) {
            LOG.debug("Contenu de brouillon illisible (chaîne {})", chainId, e);
            return Resume.NUL;
        }
        JsonNode etapes = racine == null ? null : racine.path("steps");
        if (etapes == null || !etapes.isArray()) {
            return Resume.NUL;
        }
        Set<Long> idsBrouillon = new HashSet<>();
        int ajoutees = 0;
        for (JsonNode e : etapes) {
            JsonNode id = e.path("id");
            if (id.isIntegralNumber()) {
                idsBrouillon.add(id.asLong());
            } else {
                ajoutees++;
            }
        }
        int supprimees = 0;
        for (Long id : steps.idsActifs(chainId)) {
            if (!idsBrouillon.contains(id)) {
                supprimees++;
            }
        }
        return new Resume(ajoutees, supprimees, racine.path("edges").size(), racine.path("triggers").size());
    }
}
