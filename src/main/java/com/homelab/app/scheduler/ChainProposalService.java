package com.homelab.app.scheduler;

import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainProposal;
import com.homelab.app.domain.ChainProposal.Statut;
import com.homelab.app.repository.ChainProposalRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.web.AppAuth;
import com.homelab.app.web.ConflictException;
import com.homelab.app.web.DesignDto.DesignRequest;
import com.homelab.app.web.DesignDto.DesignResult;
import com.homelab.app.web.ResourceNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * Propositions de mise en production : un éditeur (CHAINE:WRITE) fige son brouillon et le propose ; un titulaire du droit
 * MEP sur l'application (ou un admin) le publie, ou le refuse avec un motif ; l'auteur peut le retirer. Voient une
 * proposition : les titulaires de MEP sur l'application et son auteur. Aucune écriture ici ne touche la ligne {@code chain}
 * (ni version, ni verrou) ; la publication passe par {@link ChainDesignService#publish}, qui exige MEP.
 */
@Service
public class ChainProposalService {

    static final int CONTENU_MAX = 2_000_000;

    /** Proposition vue de l'extérieur ; {@code state} n'est renseigné que pour la lecture d'une seule proposition. */
    public record Vue(long id, long chainId, String chainName, String applicationCode, String author, long baseVersion,
                      String comment, Statut status, Instant createdAt, String decidedBy, Instant decidedAt,
                      String decisionComment, Long publishedVersion, boolean stale, JsonNode state) {
    }

    private final ChainProposalRepository propositions;
    private final ChainRepository chains;
    private final ChainDesignService design;
    private final AppAuth auth;
    private final AuditService audit;
    private final com.fasterxml.jackson.databind.ObjectMapper json;

    public ChainProposalService(ChainProposalRepository propositions, ChainRepository chains, ChainDesignService design,
                                AppAuth auth, AuditService audit, com.fasterxml.jackson.databind.ObjectMapper json) {
        this.propositions = propositions;
        this.chains = chains;
        this.design = design;
        this.auth = auth;
        this.audit = audit;
        this.json = json;
    }

    private Chain chaine(Long id) {
        return chains.findById(id).orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + id));
    }

    private ChainProposal proposition(Long id) {
        return propositions.findById(id).orElseThrow(() -> new ResourceNotFoundException("Proposition introuvable : " + id));
    }

    private boolean titulaireMep(Chain c) {
        return auth.possede(c.getApplication(), TypeDroit.MEP, ActionDroit.EXECUTE);
    }

    /** Voir une proposition : titulaire de MEP sur l'application ou auteur (404 sinon : son existence n'est pas révélée). */
    private void verifierVisible(ChainProposal p, Chain c, String qui) {
        if (!titulaireMep(c) && !p.getAuthor().equals(qui)) {
            throw new ResourceNotFoundException("Proposition introuvable : " + p.getId());
        }
    }

    private Vue vue(ChainProposal p, Chain c, boolean avecContenu) {
        long courante = chains.currentVersion(c.getId());
        JsonNode state = null;
        if (avecContenu) {
            try {
                state = json.readTree(p.getContent());
            } catch (Exception e) {
                state = null;
            }
        }
        return new Vue(p.getId(), c.getId(), c.getName(), c.getApplication().getCode(), p.getAuthor(), p.getBaseVersion(),
                p.getComment(), p.getStatus(), p.getCreatedAt(), p.getDecidedBy(), p.getDecidedAt(), p.getDecisionComment(),
                p.getPublishedVersion(), p.getStatus() == Statut.PROPOSED && p.getBaseVersion() != courante, state);
    }

    @Transactional
    public Vue proposer(Long chainId, Long baseVersion, JsonNode state, String commentaire, String qui) {
        Chain c = chaine(chainId);
        auth.assertDroit(c.getApplication(), TypeDroit.CHAINE, ActionDroit.WRITE);
        if (baseVersion == null || baseVersion < 0) {
            throw new IllegalArgumentException("baseVersion obligatoire (entier positif ou nul)");
        }
        if (state == null || !state.isObject()) {
            throw new IllegalArgumentException("state obligatoire : l'instantané du brouillon (objet JSON)");
        }
        String contenu = state.toString();
        if (contenu.length() > CONTENU_MAX) {
            throw new IllegalArgumentException("Proposition trop volumineuse (maximum " + CONTENU_MAX + " caractères)");
        }
        String note = commentaire == null || commentaire.isBlank() ? null : commentaire.trim();
        if (note != null && note.length() > 500) {
            throw new IllegalArgumentException("Le commentaire dépasse 500 caractères");
        }
        Instant now = Instant.now();
        // une seule proposition active par auteur et par chaîne : la nouvelle remplace la précédente
        for (ChainProposal ancienne : propositions.findByChainIdAndAuthorAndStatus(chainId, qui, Statut.PROPOSED)) {
            ancienne.decider(Statut.WITHDRAWN, qui, now, "remplacée par une nouvelle proposition", null);
        }
        ChainProposal p = propositions.save(new ChainProposal(chainId, qui, baseVersion, contenu, note, now));
        audit.record("PROPOSE_CHAIN_DESIGN", "chain " + chainId, qui,
                "proposition " + p.getId() + " pour la mise en production (version de départ " + baseVersion + ")",
                c.getApplication().getCode());
        return vue(p, c, false);
    }

    @Transactional(readOnly = true)
    public List<Vue> deLaChaine(Long chainId, String qui) {
        Chain c = chaine(chainId);
        boolean mep = titulaireMep(c);
        if (!mep) {
            auth.assertDroit(c.getApplication(), TypeDroit.CHAINE, ActionDroit.WRITE);
        }
        List<Vue> out = new ArrayList<>();
        for (ChainProposal p : propositions.findByChainIdOrderByCreatedAtDescIdDesc(chainId)) {
            if (mep || p.getAuthor().equals(qui)) {
                out.add(vue(p, c, false));
            }
        }
        return out;
    }

    /** Propositions en attente des applications où la personne a le droit MEP (toutes pour un admin / sécurité coupée). */
    @Transactional(readOnly = true)
    public List<Vue> aPublier() {
        Set<String> codes = auth.applicationsAvec(TypeDroit.MEP, ActionDroit.EXECUTE);
        boolean toutes = codes.contains("*");
        List<Vue> out = new ArrayList<>();
        for (ChainProposal p : propositions.enAttente(Statut.PROPOSED, toutes, codes.isEmpty() ? List.of("") : codes)) {
            out.add(vue(p, chaine(p.getChainId()), false));
        }
        return out;
    }

    @Transactional(readOnly = true)
    public Vue lire(Long id, String qui) {
        ChainProposal p = proposition(id);
        Chain c = chaine(p.getChainId());
        verifierVisible(p, c, qui);
        return vue(p, c, true);
    }

    @Transactional
    public Vue retirer(Long id, String qui) {
        ChainProposal p = proposition(id);
        Chain c = chaine(p.getChainId());
        verifierVisible(p, c, qui);
        if (!p.getAuthor().equals(qui)) {
            throw new org.springframework.security.access.AccessDeniedException("Seul l'auteur peut retirer sa proposition");
        }
        enAttente(p);
        p.decider(Statut.WITHDRAWN, qui, Instant.now(), null, null);
        audit.record("WITHDRAW_CHAIN_PROPOSAL", "chain " + c.getId(), qui, "proposition " + id + " retirée", c.getApplication().getCode());
        return vue(p, c, false);
    }

    @Transactional
    public Vue refuser(Long id, String motif, String qui) {
        ChainProposal p = proposition(id);
        Chain c = chaine(p.getChainId());
        verifierVisible(p, c, qui);
        auth.assertDroit(c.getApplication(), TypeDroit.MEP, ActionDroit.EXECUTE);
        if (motif == null || motif.isBlank()) {
            throw new IllegalArgumentException("Le motif du refus est obligatoire");
        }
        if (motif.trim().length() > 500) {
            throw new IllegalArgumentException("Le motif dépasse 500 caractères");
        }
        enAttente(p);
        p.decider(Statut.REJECTED, qui, Instant.now(), motif.trim(), null);
        audit.record("REJECT_CHAIN_PROPOSAL", "chain " + c.getId(), qui,
                "proposition " + id + " de " + p.getAuthor() + " refusée : " + motif.trim(), c.getApplication().getCode());
        return vue(p, c, false);
    }

    /**
     * Publie une conception issue de la proposition {@code id} : contrôles et écriture de {@link ChainDesignService#publish}
     * (droit MEP, version attendue, validation) puis, dans la même transaction, proposition marquée publiée.
     */
    @Transactional
    public DesignResult publierDepuis(Long chainId, Long id, DesignRequest req, String qui) {
        ChainProposal p = proposition(id);
        if (!p.getChainId().equals(chainId)) {
            throw new IllegalArgumentException("La proposition " + id + " ne concerne pas cette chaîne");
        }
        enAttente(p);
        DesignResult r = design.publish(chainId, req, qui);
        Chain c = chaine(chainId);
        p.decider(Statut.PUBLISHED, qui, Instant.now(), null, r.version());
        audit.record("PUBLISH_CHAIN_PROPOSAL", "chain " + chainId, qui,
                "proposition " + id + " de " + p.getAuthor() + " publiée (version " + r.version() + ")", c.getApplication().getCode());
        return r;
    }

    private static void enAttente(ChainProposal p) {
        if (p.getStatus() != Statut.PROPOSED) {
            throw new ConflictException("La proposition " + p.getId() + " n'est plus en attente (" + p.getStatus() + ")");
        }
    }
}
