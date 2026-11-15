package com.homelab.app.securite;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * Droits effectifs d'un utilisateur : union des droits de ses profils, avec les implications
 * {@code WRITE => READ} (même type, même portée) et {@code PRODUCTION:EXECUTE => PRODUCTION:READ}.
 * Cache par sujet, vidé en entier dès que le compteur de version de la sécurité (relu à chaque appel) change.
 */
@Service
public class DroitsEffectifs {

    private final UtilisateurRepository utilisateurRepository;
    private final VersionSecuriteRepository versionRepository;
    private final ConcurrentHashMap<String, Set<CodeDroit>> cache = new ConcurrentHashMap<>();
    private final TransactionTemplate transaction;
    private volatile long versionCache = Long.MIN_VALUE;

    public DroitsEffectifs(UtilisateurRepository utilisateurRepository, VersionSecuriteRepository versionRepository,
                           PlatformTransactionManager transactions) {
        this.utilisateurRepository = utilisateurRepository;
        this.versionRepository = versionRepository;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setReadOnly(true);
    }

    public Set<CodeDroit> de(String sujet) {
        long version = versionRepository.lire();
        if (version != versionCache) {
            synchronized (this) {
                if (version != versionCache) {
                    cache.clear();
                    versionCache = version;
                }
            }
        }
        if (sujet == null) {
            return Set.of();
        }
        Set<CodeDroit> connus = cache.get(sujet);
        if (connus != null) {
            return connus;
        }
        Set<CodeDroit> calcules = transaction.execute(s -> calculer(sujet));
        if (version == versionCache) { // la sécurité n'a pas changé pendant le calcul : sinon on ne garde rien
            cache.put(sujet, calcules);
        }
        return calcules;
    }

    public boolean possede(String sujet, CodeDroit droit) {
        return de(sujet).contains(droit);
    }

    /** Codes des applications sur lesquelles l'utilisateur a ce droit (les droits globaux sont exclus). */
    public Set<String> applicationsAvec(String sujet, TypeDroit type, ActionDroit action) {
        return de(sujet).stream()
                .filter(c -> c.application() != null && c.type() == type && c.action() == action)
                .map(CodeDroit::application)
                .collect(Collectors.toSet());
    }

    private Set<CodeDroit> calculer(String sujet) {
        Optional<Utilisateur> utilisateur = utilisateurRepository.findBySujet(sujet);
        if (utilisateur.isEmpty()) {
            return Set.of();
        }
        Set<CodeDroit> directs = new HashSet<>();
        for (Profil profil : utilisateur.get().getProfils()) {
            for (Droit droit : profil.getDroits()) {
                directs.add(droit.codeDroit());
            }
        }
        Set<CodeDroit> effectifs = new HashSet<>(directs);
        for (CodeDroit c : directs) {
            if (c.action() == ActionDroit.WRITE || (c.type() == TypeDroit.PRODUCTION && c.action() == ActionDroit.EXECUTE)) {
                effectifs.add(new CodeDroit(c.application(), c.type(), ActionDroit.READ));
            }
        }
        return Set.copyOf(effectifs);
    }
}
