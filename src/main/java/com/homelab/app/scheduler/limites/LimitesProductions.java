package com.homelab.app.scheduler.limites;

import com.homelab.app.domain.Chain;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;

/**
 * Plafonds de productions simultanées par application. Plafond = dérogation de l'application, sinon de son environnement,
 * sinon global ; limite effective = min(valeur choisie par l'application, plafond). Les lignes sont gardées en mémoire dans un
 * instantané immuable, relu après {@code scheduler.limites.cache-ms} et tout de suite après une écriture faite ici.
 */
@Service
public class LimitesProductions {

    private record Instantane(int global, Map<Long, Integer> environnements, Map<Long, Integer> applications, Instant charge) {
    }

    private final LimiteProductionsRepository repository;
    private final ClockService clock;
    private final SchedulerProperties properties;
    private volatile Instantane instantane;

    public LimitesProductions(LimiteProductionsRepository repository, ClockService clock, SchedulerProperties properties) {
        this.repository = repository;
        this.clock = clock;
        this.properties = properties;
    }

    /** Plafond applicable à l'application : sa dérogation, sinon celle de son environnement, sinon le plafond global. */
    public int plafond(Chain chaine) {
        Instantane i = courant();
        Integer app = chaine.getId() == null ? null : i.applications().get(chaine.getId());
        if (app != null) {
            return app;
        }
        Long env = chaine.getEnvironmentId();
        Integer e = env == null ? null : i.environnements().get(env);
        return e != null ? e : i.global();
    }

    /** Limite réellement appliquée : la valeur choisie par l'application, bornée par le plafond. */
    public int effective(Chain chaine) {
        Integer choisie = chaine.getMaxProductionsSimultanees();
        return Math.min(choisie == null ? 1 : choisie, plafond(chaine));
    }

    /** Force la relecture des lignes en base. */
    public void rafraichir() {
        Map<Long, Integer> envs = new HashMap<>();
        Map<Long, Integer> apps = new HashMap<>();
        int global = 1;
        for (LimiteProductions l : repository.findAll()) {
            switch (l.getPortee()) {
                case "GLOBAL" -> global = l.getPlafond();
                case "ENVIRONNEMENT" -> envs.put(l.getEnvironmentId(), l.getPlafond());
                case "APPLICATION" -> apps.put(l.getChainId(), l.getPlafond());
                default -> { }
            }
        }
        instantane = new Instantane(global, Map.copyOf(envs), Map.copyOf(apps), clock.now());
    }

    public void fixerGlobal(int plafond) { fixerGlobal(plafond, null); }

    public void fixerEnvironnement(long environmentId, int plafond) { fixerEnvironnement(environmentId, plafond, null); }

    public void fixerApplication(long chainId, int plafond) { fixerApplication(chainId, plafond, null); }

    @Transactional
    public void fixerGlobal(int plafond, String auteur) {
        LimiteProductions l = repository.findById(LimiteProductions.ID_GLOBAL).orElseGet(() -> {
            LimiteProductions n = new LimiteProductions();
            n.setId(LimiteProductions.ID_GLOBAL);
            n.setPortee("GLOBAL");
            return n;
        });
        ecrire(l, plafond, auteur);
    }

    @Transactional
    public void fixerEnvironnement(long environmentId, int plafond, String auteur) {
        LimiteProductions l = repository.findByEnvironmentId(environmentId).orElseGet(() -> {
            LimiteProductions n = new LimiteProductions();
            n.setPortee("ENVIRONNEMENT");
            n.setEnvironmentId(environmentId);
            return n;
        });
        ecrire(l, plafond, auteur);
    }

    @Transactional
    public void fixerApplication(long chainId, int plafond, String auteur) {
        LimiteProductions l = repository.findByChainId(chainId).orElseGet(() -> {
            LimiteProductions n = new LimiteProductions();
            n.setPortee("APPLICATION");
            n.setChainId(chainId);
            return n;
        });
        ecrire(l, plafond, auteur);
    }

    @Transactional
    public void retirerEnvironnement(long environmentId) {
        repository.supprimerParEnvironnement(environmentId);
        rafraichir();
    }

    @Transactional
    public void retirerApplication(long chainId) {
        repository.supprimerParApplication(chainId);
        rafraichir();
    }

    private void ecrire(LimiteProductions l, int plafond, String auteur) {
        if (plafond < 1 || plafond > 1000) {
            throw new IllegalArgumentException("Le plafond doit être compris entre 1 et 1000");
        }
        l.setPlafond(plafond);
        l.setModifiePar(auteur);
        l.setModifieLe(clock.now());
        repository.saveAndFlush(l);
        rafraichir();
    }

    private Instantane courant() {
        Instantane i = instantane;
        if (i == null || Duration.between(i.charge(), clock.now()).toMillis() >= properties.getLimites().getCacheMs()) {
            rafraichir();
            i = instantane;
        }
        return i;
    }
}
