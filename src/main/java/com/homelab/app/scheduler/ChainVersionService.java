package com.homelab.app.scheduler;

import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainVersion;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainVersionRepository;
import com.homelab.app.web.AppAuth;
import com.homelab.app.web.PageResponse;
import com.homelab.app.web.ResourceNotFoundException;
import com.homelab.app.web.VersionDto.Comparaison;
import com.homelab.app.web.VersionDto.Detail;
import com.homelab.app.web.VersionDto.PageDeVersions;
import com.homelab.app.web.VersionDto.Resume;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.Pageable;
import org.springframework.data.domain.Sort;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static com.homelab.app.web.VersionDto.MASQUE;
import static com.homelab.app.web.VersionDto.PUBLICATION;
import static com.homelab.app.web.VersionDto.RETOUR_ARRIERE;

/**
 * Lecture des versions de conception d'une chaîne ({@code chain_version}) : liste, détail, comparaison.
 * Droits : {@code CHAINE:READ} sur l'application de la chaîne ({@link AppAuth#assertDroit}). Le {@code taskPayload}
 * des jobs (qui peut contenir des jetons) n'est rendu qu'à qui a {@code JOB:READ} sur l'application ({@link AppAuth#possede}) ;
 * sinon il est remplacé par {@code "***"}. L'instantané ne contient de toute façon ni valeur de secret ni URL de
 * webhook. Les libellés de changements viennent de l'audit ({@code PUBLISH_CHAIN_DESIGN},
 * {@code RESTORE_CHAIN_VERSION}, cible {@code chain <id>}, détail {@code versionApres}).
 */
@Service
public class ChainVersionService {

    /** Libellés de changements renvoyés dans une liste (le détail d'une version les donne tous). */
    static final int RESUME_MAX = 10;

    /** Actions d'audit qui créent une version. */
    static final String PUBLIER = "PUBLISH_CHAIN_DESIGN";
    static final String RESTAURER = "RESTORE_CHAIN_VERSION";

    private final ChainRepository chainRepository;
    private final ChainVersionRepository versionRepository;
    private final AuditLogRepository auditRepository;
    private final AppAuth auth;
    private final ObjectMapper json;

    public ChainVersionService(ChainRepository chainRepository, ChainVersionRepository versionRepository,
                               AuditLogRepository auditRepository, AppAuth auth, ObjectMapper json) {
        this.chainRepository = chainRepository;
        this.versionRepository = versionRepository;
        this.auditRepository = auditRepository;
        this.auth = auth;
        this.json = json;
    }

    /** Ce que l'audit dit d'une version : nature, version source d'un retour arrière, libellés des changements. */
    record EntreeAudit(String kind, Long restoredFrom, List<String> changes) {
    }

    @Transactional(readOnly = true)
    public PageDeVersions lister(Long chainId, Integer page, Integer size) {
        Chain chain = chaine(chainId);
        auth.assertDroit(chain.getApplication(), TypeDroit.CHAINE, ActionDroit.READ);
        Pageable pageable = PageResponse.pageable(page, size, Sort.by(Sort.Order.desc("numero")));
        Page<ChainVersionRepository.Resume> resultat = versionRepository.findResumesByChainId(chainId, pageable);
        Map<Long, EntreeAudit> audit = entreesDAudit(chainId);
        long courante = chainRepository.currentVersion(chainId);
        List<Resume> items = resultat.getContent().stream().map(v -> {
            EntreeAudit e = audit.getOrDefault(v.getNumero(), new EntreeAudit(PUBLICATION, null, List.of()));
            List<String> debut = e.changes().size() <= RESUME_MAX ? e.changes() : e.changes().subList(0, RESUME_MAX);
            return new Resume(v.getNumero(), v.getCreatedAt(), v.getWho(), v.getComment(), v.getStatus(), e.kind(),
                    e.restoredFrom(), v.getNumero() == courante, e.changes().size(), List.copyOf(debut));
        }).toList();
        return new PageDeVersions(items, resultat.getNumber(), resultat.getSize(), resultat.getTotalElements(),
                courante);
    }

    @Transactional(readOnly = true)
    public Detail lire(Long chainId, Long numero) {
        Chain chain = chaine(chainId);
        auth.assertDroit(chain.getApplication(), TypeDroit.CHAINE, ActionDroit.READ);
        ChainVersion v = version(chainId, numero);
        boolean masque = !peutVoirLesPayloads(chain.getApplication());
        EntreeAudit e = entreesDAudit(chainId).getOrDefault(v.getNumero(), new EntreeAudit(PUBLICATION, null, List.of()));
        JsonNode instantane = instantane(v);
        if (masque) {
            masquerLesPayloads(instantane);
        }
        return new Detail(v.getNumero(), v.getCreatedAt(), v.getWho(), v.getComment(), v.getStatus(), e.kind(),
                e.restoredFrom(), v.getNumero() == chainRepository.currentVersion(chainId), e.changes().size(),
                e.changes(), masque, instantane);
    }

    @Transactional(readOnly = true)
    public Comparaison comparer(Long chainId, Long from, Long to) {
        Chain chain = chaine(chainId);
        auth.assertDroit(chain.getApplication(), TypeDroit.CHAINE, ActionDroit.READ);
        ChainVersion a = version(chainId, from);
        ChainVersion b = version(chainId, to);
        return ComparateurDeVersions.comparer(from, to, instantane(a), instantane(b),
                !peutVoirLesPayloads(chain.getApplication()));
    }

    // ---- Outils (partagés avec la restauration et la comparaison) ----

    Chain chaine(Long chainId) {
        return chainRepository.findById(chainId)
                .orElseThrow(() -> new ResourceNotFoundException("Chaîne introuvable : " + chainId));
    }

    ChainVersion version(Long chainId, Long numero) {
        return versionRepository.findByChainIdAndNumero(chainId, numero)
                .orElseThrow(() -> new ResourceNotFoundException("Version " + numero
                        + " introuvable pour la chaîne " + chainId));
    }

    /** Droit de lire les jobs de l'application (mode sécurité désactivé : toujours vrai). */
    boolean peutVoirLesPayloads(Application application) {
        return auth.possede(application, TypeDroit.JOB, ActionDroit.READ);
    }

    JsonNode instantane(ChainVersion v) {
        try {
            return json.readTree(v.getSnapshot());
        } catch (Exception e) {
            throw new IllegalStateException("Instantané illisible : chaîne " + v.getChainId() + ", version "
                    + v.getNumero(), e);
        }
    }

    /** Remplace chaque {@code taskPayload} non vide de l'instantané par {@link com.homelab.app.web.VersionDto#MASQUE}. */
    static void masquerLesPayloads(JsonNode instantane) {
        for (JsonNode job : instantane.path("jobs")) {
            if (job instanceof ObjectNode o && o.hasNonNull("taskPayload") && !o.get("taskPayload").asText().isEmpty()) {
                o.put("taskPayload", MASQUE);
            }
        }
    }

    /** Entrées d'audit des versions de la chaîne, par numéro de version créée. */
    Map<Long, EntreeAudit> entreesDAudit(Long chainId) {
        Map<Long, EntreeAudit> parNumero = new HashMap<>();
        List<String> details = auditRepository.detailsParCibleEtActions("chain " + chainId,
                Set.of(PUBLIER, RESTAURER));
        for (String d : details) {
            if (d == null) {
                continue;
            }
            try {
                JsonNode n = json.readTree(d);
                if (!n.hasNonNull("versionApres")) {
                    continue;
                }
                boolean retour = n.hasNonNull("versionSource");
                List<String> changes = new java.util.ArrayList<>();
                n.path("changes").forEach(c -> changes.add(c.asText()));
                parNumero.put(n.get("versionApres").asLong(), new EntreeAudit(retour ? RETOUR_ARRIERE : PUBLICATION,
                        retour ? n.get("versionSource").asLong() : null, List.copyOf(changes)));
            } catch (Exception e) {
                // détail d'audit illisible : la version reste listée, sans libellés
            }
        }
        return parNumero;
    }
}
