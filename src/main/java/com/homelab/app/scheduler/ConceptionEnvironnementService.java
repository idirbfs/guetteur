package com.homelab.app.scheduler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDraft;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.EnvironmentDraft;
import com.homelab.app.domain.EnvironmentProposal;
import com.homelab.app.repository.ChainDraftRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.EnvironmentDraftRepository;
import com.homelab.app.repository.EnvironmentProposalRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.web.AppAuth;
import com.homelab.app.web.ConflictException;
import com.homelab.app.web.RequeteInvalide;
import com.homelab.app.web.ResourceNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * Conception au niveau de l'environnement (#276, annexe du contrat jordo-ui) : brouillon par auteur (applications ajoutées ou
 * retirées, positions, liens entre applications, au format du front, jamais de secret : le front ne les écrit pas) et
 * proposition qui fige ce brouillon avec une proposition par application dont l'auteur a un brouillon
 * ({@link ChainProposalService#proposer}, une seule active par auteur et application). Écrire un brouillon ne touche à aucune
 * ligne {@code chain}. Droit : {@code CHAINE:WRITE} sur l'environnement (et sur chaque application proposée).
 *
 * <p>shortcut: la partie environnement d'une proposition (liens, ajouts et retraits d'applications) n'est pas publiée par le
 * back : le contrat ne décrit que le brouillon, la proposition et sa relecture ; à ajouter quand la publication sera décidée.
 */
@Service
public class ConceptionEnvironnementService {

    public record Brouillon(long baseVersion, Instant savedAt, JsonNode state) {
    }

    public record Proposition(long id, long environmentId, String environmentCode, String author, long baseVersion,
                              String comment, Instant createdAt, JsonNode state, List<ChainProposalService.Vue> applications) {
    }

    private final EnvironmentRepository environnements;
    private final EnvironmentDraftRepository brouillons;
    private final EnvironmentProposalRepository propositions;
    private final ChainDraftRepository brouillonsApplications;
    private final ChainRepository chaines;
    private final ChainProposalService propositionsApplications;
    private final AppAuth auth;
    private final AuditService audit;
    private final ObjectMapper json;

    public ConceptionEnvironnementService(EnvironmentRepository environnements, EnvironmentDraftRepository brouillons,
                                          EnvironmentProposalRepository propositions,
                                          ChainDraftRepository brouillonsApplications, ChainRepository chaines,
                                          ChainProposalService propositionsApplications, AppAuth auth, AuditService audit,
                                          ObjectMapper json) {
        this.environnements = environnements;
        this.brouillons = brouillons;
        this.propositions = propositions;
        this.brouillonsApplications = brouillonsApplications;
        this.chaines = chaines;
        this.propositionsApplications = propositionsApplications;
        this.auth = auth;
        this.audit = audit;
        this.json = json;
    }

    private Environment environnement(long id) {
        Environment e = environnements.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Environnement introuvable : " + id));
        auth.assertDroit(e, TypeDroit.CHAINE, ActionDroit.WRITE);
        return e;
    }

    private static String contenu(Long baseVersion, JsonNode state) {
        if (baseVersion == null || baseVersion < 0) {
            throw new RequeteInvalide("baseVersion obligatoire (entier positif ou nul)");
        }
        if (state == null || !state.isObject()) {
            throw new RequeteInvalide("state obligatoire : l'instantané du brouillon (objet JSON)");
        }
        String contenu = state.toString();
        if (contenu.length() > ChainProposalService.CONTENU_MAX) {
            throw new RequeteInvalide("Brouillon trop volumineux (maximum " + ChainProposalService.CONTENU_MAX + " caractères)");
        }
        return contenu;
    }

    private JsonNode lire(String contenu) {
        try {
            return json.readTree(contenu);
        } catch (Exception e) {
            return null;
        }
    }

    // ---- Brouillon ----

    /** Brouillon de l'auteur ; vide s'il n'y en a pas (ou s'il est illisible : l'éditeur repart de l'état publié). */
    @Transactional(readOnly = true)
    public Optional<Brouillon> brouillon(long environmentId, String auteur) {
        environnement(environmentId);
        return brouillons.findByEnvironmentIdAndOwner(environmentId, auteur)
                .map(d -> {
                    JsonNode state = lire(d.getContent());
                    return state == null ? null : new Brouillon(d.getBaseVersion(), d.getSavedAt(), state);
                });
    }

    @Transactional
    public Brouillon enregistrer(long environmentId, Long baseVersion, JsonNode state, String auteur) {
        environnement(environmentId);
        String contenu = contenu(baseVersion, state);
        EnvironmentDraft d = brouillons.findByEnvironmentIdAndOwner(environmentId, auteur)
                .orElseGet(() -> new EnvironmentDraft(environmentId, auteur));
        d.enregistrer(baseVersion, contenu, Instant.now());
        brouillons.save(d);
        return new Brouillon(d.getBaseVersion(), d.getSavedAt(), state);
    }

    @Transactional
    public void supprimer(long environmentId, String auteur) {
        environnement(environmentId);
        brouillons.findByEnvironmentIdAndOwner(environmentId, auteur).ifPresent(brouillons::delete);
    }

    // ---- Proposition ----

    /**
     * Fige le brouillon d'environnement de l'auteur (409 s'il n'en a pas) et propose chaque application de l'environnement dont il
     * a un brouillon, avec le même commentaire. Tout ou rien : une proposition d'application refusée annule l'ensemble.
     */
    @Transactional
    public Proposition proposer(long environmentId, Long baseVersion, String commentaire, String auteur) {
        Environment e = environnement(environmentId);
        EnvironmentDraft d = brouillons.findByEnvironmentIdAndOwner(environmentId, auteur)
                .orElseThrow(() -> new ConflictException("Aucun brouillon d'environnement à proposer"));
        long base = baseVersion != null ? baseVersion : d.getBaseVersion();
        String note = commentaire == null || commentaire.isBlank() ? null : commentaire.trim();
        if (note != null && note.length() > 500) {
            throw new RequeteInvalide("Le commentaire dépasse 500 caractères");
        }
        Map<Long, Chain> dansLEnvironnement = chaines.findAll().stream()
                .filter(c -> environmentId == (c.getEnvironmentId() == null ? -1 : c.getEnvironmentId()))
                .collect(Collectors.toMap(Chain::getId, c -> c));
        List<Long> ids = new ArrayList<>();
        for (ChainDraft bc : brouillonsApplications.deLAuteur(auteur)) {
            if (dansLEnvironnement.containsKey(bc.getChainId())) {
                JsonNode state = lire(bc.getContent());
                if (state != null) {
                    ids.add(propositionsApplications.proposer(bc.getChainId(), bc.getBaseVersion(), state, note, auteur).id());
                }
            }
        }
        EnvironmentProposal p = propositions.save(new EnvironmentProposal(environmentId, auteur, base, d.getContent(), note,
                Instant.now(), ids));
        audit.record("PROPOSE_ENVIRONMENT_DESIGN", "environment " + environmentId, auteur,
                "proposition d'environnement " + p.getId() + " avec " + ids.size() + " application(s)",
                new AuditService.Contexte(e.getCode(), null));
        return vue(p, e, auteur);
    }

    /** Relecture : visible de l'auteur et des titulaires de MEP sur l'environnement ; chaque application selon ses propres règles. */
    @Transactional(readOnly = true)
    public Proposition lire(long environmentId, long id, String qui) {
        Environment e = environnements.findById(environmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Environnement introuvable : " + environmentId));
        EnvironmentProposal p = propositions.findById(id).filter(x -> x.getEnvironmentId() == environmentId)
                .orElseThrow(() -> new ResourceNotFoundException("Proposition introuvable : " + id));
        if (!p.getAuthor().equals(qui) && !auth.possede(e, TypeDroit.MEP, ActionDroit.EXECUTE)) {
            throw new ResourceNotFoundException("Proposition introuvable : " + id); // comme une proposition d'application
        }
        return vue(p, e, qui);
    }

    private Proposition vue(EnvironmentProposal p, Environment e, String qui) {
        List<ChainProposalService.Vue> applications = new ArrayList<>();
        for (Long id : p.getChainProposalIds()) {
            try {
                applications.add(propositionsApplications.lire(id, qui));
            } catch (ResourceNotFoundException | org.springframework.security.access.AccessDeniedException ignoree) {
                // application que la personne ne voit pas : omise
            }
        }
        return new Proposition(p.getId(), e.getId(), e.getCode(), p.getAuthor(), p.getBaseVersion(), p.getComment(),
                p.getCreatedAt(), lire(p.getContent()), applications);
    }
}
