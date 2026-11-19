package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;

import java.util.Comparator;
import java.util.List;

/**
 * Un job appartient à une chaîne (V43) : les tests qui créent des jobs à la main les rattachent à la première chaîne de
 * l'application de test (créée au besoin), comme le ferait la création d'un job dans une application.
 */
final class JobsDeTest {

    private JobsDeTest() {
    }

    /** Identifiant de la plus ancienne chaîne de l'application ; une chaîne « defaut-<code> » est créée s'il n'y en a pas. */
    static Long chaineDe(ChainRepository chains, Application app) {
        return chains.findByApplicationIdOrderByName(app.getId()).stream()
                .map(Chain::getId).min(Long::compare)
                .orElseGet(() -> {
                    Chain c = new Chain();
                    c.setApplication(app);
                    c.setName("defaut-" + app.getCode());
                    return chains.save(c).getId();
                });
    }

    /** Jobs de toutes les chaînes d'une application de test, par nom (ancienne lecture « jobs de l'application »). */
    static List<Job> jobsDe(JobRepository jobs, ChainRepository chains, Long applicationId) {
        return chains.findByApplicationIdOrderByName(applicationId).stream()
                .flatMap(c -> jobs.findByChainIdOrderByName(c.getId()).stream())
                .sorted(Comparator.comparing(Job::getName)).toList();
    }

    /** Ancien regroupement de la chaîne propriétaire du job. */
    static Application applicationDe(ChainRepository chains, Job job) {
        return chains.findById(job.getChainId()).orElseThrow().getApplication();
    }

    /**
     * Chaîne « nom » de l'application. Si les jobs de l'application ont déjà été créés avant la chaîne (une chaîne
     * « defaut-… » a alors été créée pour eux), cette chaîne est reprise et renommée : les jobs et la chaîne forment
     * une seule application, comme après la création d'un job dans une application.
     */
    static Chain chaineNommee(ChainRepository chains, Application app, String nom) {
        for (Chain c : chains.findByApplicationIdOrderByName(app.getId())) {
            if (c.getName().startsWith("defaut-")) {
                c.setName(nom);
                return chains.save(c);
            }
        }
        Chain c = new Chain();
        c.setApplication(app);
        c.setName(nom);
        return chains.save(c);
    }
}
