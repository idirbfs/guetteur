package com.homelab.app.securite;

import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.HashSet;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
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
    /** Cache d'une seule version de la sécurité : jamais d'entrée mélangée entre deux versions. */
    private record Instantane(long version, ConcurrentHashMap<String, Set<CodeDroit>> entrees) {
    }

    private final AtomicReference<Instantane> instantane = new AtomicReference<>(new Instantane(Long.MIN_VALUE, new ConcurrentHashMap<>()));
    private final TransactionTemplate transaction;

    public DroitsEffectifs(UtilisateurRepository utilisateurRepository, VersionSecuriteRepository versionRepository,
                           PlatformTransactionManager transactions) {
        this.utilisateurRepository = utilisateurRepository;
        this.versionRepository = versionRepository;
        this.transaction = new TransactionTemplate(transactions);
        this.transaction.setReadOnly(true);
    }

    public Set<CodeDroit> de(String sujet) {
        return de(sujet, versionRepository.lire());
    }

    /**
     * Droits à la version de sécurité {@code version} (lue avant le calcul). Une entrée n'est servie ou insérée que
     * dans l'instantané de cette même version ; un lecteur en retard (version plus ancienne que l'instantané) calcule
     * sans rien mettre en cache et sans faire reculer l'instantané.
     */
    Set<CodeDroit> de(String sujet, long version) {
        if (sujet == null) {
            return Set.of();
        }
        Instantane courant = instantane.get();
        while (version > courant.version()) {
            instantane.compareAndSet(courant, new Instantane(version, new ConcurrentHashMap<>()));
            courant = instantane.get();
        }
        if (version < courant.version()) {
            return transaction.execute(s -> calculer(sujet));
        }
        Set<CodeDroit> connus = courant.entrees().get(sujet);
        if (connus != null) {
            return connus;
        }
        Set<CodeDroit> calcules = transaction.execute(s -> calculer(sujet));
        courant.entrees().putIfAbsent(sujet, calcules); // l'instantané est celui de notre version : jamais périmé pour elle
        return calcules;
    }

    /** Pour les tests : le sujet est-il en cache dans l'instantané courant ? */
    boolean enCache(String sujet) {
        return instantane.get().entrees().containsKey(sujet);
    }

    long versionEnCache() {
        return instantane.get().version();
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
