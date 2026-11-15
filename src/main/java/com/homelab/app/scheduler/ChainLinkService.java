package com.homelab.app.scheduler;

import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainLink;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.repository.ChainLinkRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.web.AppAuth;
import com.homelab.app.web.ResourceNotFoundException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.*;

/**
 * Liens exécutables entre applications (chaînes). Validations : pas d'auto-lien, pas de doublon, pas de cycle
 * (sur le graphe complet des liens), condition obligatoire. Droits : CHAINE WRITE sur les deux extrémités pour
 * écrire, CHAINE READ sur les deux pour lire. L'audit (cible {@code chain <arrivée>}) ne contient jamais de secret.
 */
@Service
public class ChainLinkService {

    private final ChainLinkRepository links;
    private final ChainRepository chains;
    private final AppAuth auth;
    private final AuditService audit;

    public ChainLinkService(ChainLinkRepository links, ChainRepository chains, AppAuth auth, AuditService audit) {
        this.links = links;
        this.chains = chains;
        this.auth = auth;
        this.audit = audit;
    }

    @Transactional(readOnly = true)
    public List<ChainLink> lister(Set<Long> chainIds) {
        List<ChainLink> tous = links.findAll();
        Map<Long, Chain> cache = new HashMap<>();
        List<ChainLink> res = new ArrayList<>();
        for (ChainLink l : tous) {
            if (chainIds != null && !(chainIds.contains(l.getFromChainId()) && chainIds.contains(l.getToChainId()))) {
                continue;
            }
            if (lisible(l.getFromChainId(), cache) && lisible(l.getToChainId(), cache)) {
                res.add(l);
            }
        }
        res.sort(Comparator.comparing(ChainLink::getId));
        return res;
    }

    private boolean lisible(Long chainId, Map<Long, Chain> cache) {
        Chain c = cache.computeIfAbsent(chainId, id -> chains.findById(id).orElse(null));
        return c != null && auth.possede(c.getApplication(), TypeDroit.CHAINE, ActionDroit.READ);
    }

    @Transactional
    public ChainLink creer(Long fromId, Long toId, DependencyCondition condition, String who) {
        if (fromId == null || toId == null) {
            throw new IllegalArgumentException("Les deux applications du lien sont obligatoires");
        }
        if (condition == null) {
            throw new IllegalArgumentException("La condition du lien est obligatoire (ON_SUCCESS, ON_FAILURE ou ALWAYS)");
        }
        if (fromId.equals(toId)) {
            throw new IllegalArgumentException("Une application ne peut pas dépendre d'elle-même");
        }
        Chain from = chain(fromId);
        Chain to = chain(toId);
        auth.assertDroit(from.getApplication(), TypeDroit.CHAINE, ActionDroit.WRITE);
        auth.assertDroit(to.getApplication(), TypeDroit.CHAINE, ActionDroit.WRITE);
        if (!Objects.equals(from.getEnvironmentId(), to.getEnvironmentId())) {
            throw new IllegalArgumentException("Un lien relie deux applications d'un même environnement : « " + from.getName()
                    + " » est dans « " + from.getEnvironment().getCode() + " » et « " + to.getName() + " » dans « "
                    + to.getEnvironment().getCode() + " »");
        }
        if (links.existsByFromChainIdAndToChainId(fromId, toId)) {
            throw new IllegalArgumentException("Ce lien existe déjà entre « " + from.getName() + " » et « " + to.getName() + " »");
        }
        if (atteint(toId, fromId)) {
            throw new IllegalArgumentException("Ce lien créerait un cycle : « " + from.getName()
                    + " » dépend déjà (directement ou non) de « " + to.getName() + " »");
        }
        ChainLink saved = links.save(new ChainLink(fromId, toId, condition));
        audit.record("CREATE_CHAIN_LINK", "chain " + toId, who,
                "lien « " + from.getName() + " » → « " + to.getName() + " » (" + condition + ")");
        return saved;
    }

    @Transactional
    public ChainLink modifier(Long id, DependencyCondition condition, String who) {
        if (condition == null) {
            throw new IllegalArgumentException("La condition du lien est obligatoire (ON_SUCCESS, ON_FAILURE ou ALWAYS)");
        }
        ChainLink l = lien(id);
        Chain from = chain(l.getFromChainId());
        Chain to = chain(l.getToChainId());
        auth.assertDroit(from.getApplication(), TypeDroit.CHAINE, ActionDroit.WRITE);
        auth.assertDroit(to.getApplication(), TypeDroit.CHAINE, ActionDroit.WRITE);
        DependencyCondition ancienne = l.getCondition();
        l.setCondition(condition);
        ChainLink saved = links.save(l);
        audit.record("UPDATE_CHAIN_LINK", "chain " + to.getId(), who,
                "lien « " + from.getName() + " » → « " + to.getName() + " » : " + ancienne + " → " + condition);
        return saved;
    }

    @Transactional
    public void supprimer(Long id, String who) {
        ChainLink l = lien(id);
        Chain from = chain(l.getFromChainId());
        Chain to = chain(l.getToChainId());
        auth.assertDroit(from.getApplication(), TypeDroit.CHAINE, ActionDroit.WRITE);
        auth.assertDroit(to.getApplication(), TypeDroit.CHAINE, ActionDroit.WRITE);
        links.delete(l);
        audit.record("DELETE_CHAIN_LINK", "chain " + to.getId(), who,
                "lien « " + from.getName() + " » → « " + to.getName() + " » supprimé");
    }

    /**
     * Liens d'une application vers/depuis des applications d'un AUTRE environnement que {@code environnementCible}
     * (utilisé avant de déplacer l'application : ces liens deviendraient inter-environnements).
     */
    @Transactional(readOnly = true)
    public List<String> liensQuiSeraientInterEnvironnements(Chain chain, Long environnementCible) {
        List<String> res = new ArrayList<>();
        for (ChainLink l : links.findByFromChainId(chain.getId())) {
            Chain autre = chain(l.getToChainId());
            if (!Objects.equals(autre.getEnvironmentId(), environnementCible)) {
                res.add("« " + chain.getName() + " » → « " + autre.getName() + " » (lien " + l.getId() + ")");
            }
        }
        for (ChainLink l : links.findByToChainIdIn(List.of(chain.getId()))) {
            Chain autre = chain(l.getFromChainId());
            if (!Objects.equals(autre.getEnvironmentId(), environnementCible)) {
                res.add("« " + autre.getName() + " » → « " + chain.getName() + " » (lien " + l.getId() + ")");
            }
        }
        return res;
    }

    private ChainLink lien(Long id) {
        return links.findById(id).orElseThrow(() -> new ResourceNotFoundException("Lien introuvable : " + id));
    }

    private Chain chain(Long id) {
        return chains.findById(id).orElseThrow(() -> new ResourceNotFoundException("Application introuvable : " + id));
    }

    /** Vrai si {@code cible} est atteignable depuis {@code depart} en suivant les liens existants (graphe complet). */
    private boolean atteint(Long depart, Long cible) {
        Map<Long, List<Long>> suivants = new HashMap<>();
        for (ChainLink l : links.findAll()) {
            suivants.computeIfAbsent(l.getFromChainId(), k -> new ArrayList<>()).add(l.getToChainId());
        }
        Deque<Long> pile = new ArrayDeque<>(List.of(depart));
        Set<Long> vus = new HashSet<>();
        while (!pile.isEmpty()) {
            Long n = pile.pop();
            if (n.equals(cible)) {
                return true;
            }
            if (vus.add(n)) {
                pile.addAll(suivants.getOrDefault(n, List.of()));
            }
        }
        return false;
    }
}
