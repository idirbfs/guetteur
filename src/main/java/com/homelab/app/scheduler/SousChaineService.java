package com.homelab.app.scheduler;

import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.web.AppAuth;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Règles des sous-chaînes partagées par la conception, les écrans hérités (jobs, étapes) et l'exécution :
 * résolution de la cible d'un job SUB_CHAIN, droits, graphe « chaîne -> chaînes cibles », détection de cycle et
 * profondeur maximale (spec {@code docs/superpowers/specs/2026-11-09-sous-chaine-design.md}).
 * <p>
 * Le graphe se construit depuis la base (étapes non retirées dont le job est SUB_CHAIN) ; l'appelant peut y
 * superposer l'état voulu d'une écriture en cours : {@code surcharges} (jobs modifiés, vus tels qu'ils seront)
 * et les cibles voulues d'une chaîne dont les arcs sont remplacés. Toute écriture du graphe commence par
 * {@link #verrouillerLeGraphe()} : le contrôle voit alors tout arc déjà validé par une écriture concurrente.
 */
@Service
public class SousChaineService {

    /** Préfixe de {@code run.output_ref} : lien d'une étape SUB_CHAIN vers sa production fille. */
    public static final String PREFIXE_REF = "subchain:";

    private final ChainRepository chainRepository;
    private final EnvironmentRepository environmentRepository;
    private final ChainStepRepository stepRepository;
    private final AppAuth auth;
    private final SchedulerProperties properties;
    private final JdbcTemplate jdbc;

    public SousChaineService(ChainRepository chainRepository, EnvironmentRepository environmentRepository,
                             ChainStepRepository stepRepository, AppAuth auth, SchedulerProperties properties,
                             JdbcTemplate jdbc) {
        this.chainRepository = chainRepository;
        this.environmentRepository = environmentRepository;
        this.stepRepository = stepRepository;
        this.auth = auth;
        this.properties = properties;
        this.jdbc = jdbc;
    }

    /** Un job tel qu'il sera après l'écriture en cours : type, payload et environnement de son application. */
    public record VueJob(JobType type, String payload, Environment environment) {
        public static VueJob de(Job job, Environment environment) {
            return new VueJob(job.getType(), job.getTaskPayload(), environment);
        }
    }

    /** Un problème du graphe : {@code cibleId} nul pour la profondeur (qui ne tient pas à un arc précis). */
    public record ProblemeGraphe(Long chaineId, Long cibleId, String message) {
    }

    // ---- Résolution de la cible ----

    /**
     * Cible d'un job SUB_CHAIN telle qu'une conception ou un écran la contrôle : payload valide, chaîne
     * existante, et droit d'opérer sur son application. Une cible inconnue ou interdite donne le même message
     * (pas de sondage de l'existence d'une chaîne d'une application non autorisée).
     *
     * @throws SousChaineInvalide si le payload, la cible ou les droits ne conviennent pas
     */
    public Chain controlerJob(Environment envDuJob, String payload) {
        return resoudre(SousChaineCible.analyser(payload), envDuJob, true);
    }

    /**
     * Comme {@link #controlerJob} sans contrôle de droit : la conception d'une chaîne contrôle les droits en amont
     * (403, seulement pour une étape nouvelle ou dont la cible change), une étape inchangée n'est pas revérifiée.
     */
    public Chain controlerJobSansDroit(Environment envDuJob, String payload) {
        return resoudre(SousChaineCible.analyser(payload), envDuJob, false);
    }

    /** Cible d'un job à l'exécution : le moteur agit en son nom propre, sans contrôle de droit. */
    public Chain resoudreALExecution(SousChaineCible cible, Environment envDuJob) {
        return resoudre(cible, envDuJob, false);
    }

    /**
     * Environnement visé par une cible désignée par nom : {@code environment} (code), sinon {@code application} lu comme un
     * code d'environnement (payloads antérieurs à la suppression de l'ancien regroupement ; V43 les réécrit en
     * {@code chainId}), sinon l'environnement de la chaîne parente. Nul si {@code environment} ou {@code application}
     * ne désigne aucun environnement (refus, même message que cible inconnue).
     */
    public Environment environnementDeCible(SousChaineCible cible, Environment parDefaut) {
        if (cible.environment() != null) {
            return environmentRepository.findByCode(cible.environment()).orElse(null);
        }
        if (cible.application() != null) {
            return environmentRepository.findByCode(cible.application()).orElse(null);
        }
        return parDefaut;
    }

    private Chain resoudre(SousChaineCible cible, Environment envDuJob, boolean avecDroits) {
        String designation = cible.chainId() != null ? "id " + cible.chainId() : "« " + cible.chain() + " »";
        String introuvable = avecDroits
                ? "Chaîne cible introuvable ou application non autorisée : " + designation
                : "Chaîne cible introuvable : " + designation;
        if (cible.chainId() != null) {
            Chain chain = chainRepository.findById(cible.chainId()).orElseThrow(() -> new SousChaineInvalide(introuvable));
            exigerDroit(chain, avecDroits, introuvable);
            return chain;
        }
        Environment environnement = environnementDeCible(cible, envDuJob);
        if (environnement == null) {
            throw new SousChaineInvalide(introuvable + " (environnement « " + (cible.environment() != null ? cible.environment() : cible.application()) + " »)");
        }
        List<Chain> trouvees = chainRepository.findByEnvironmentIdAndName(environnement.getId(), cible.chain());
        if (avecDroits) {
            // seules comptent les chaînes lisibles par environnement ou application ;
            // même message qu'une chaîne inconnue (aucun indice sur l'existence)
            trouvees = trouvees.stream().filter(c -> auth.possede(c, TypeDroit.CHAINE, ActionDroit.READ)).toList();
            if (trouvees.isEmpty()) {
                throw new SousChaineInvalide(introuvable);
            }
        }
        if (trouvees.isEmpty()) {
            throw new SousChaineInvalide(introuvable + " (environnement « " + environnement.getCode() + " »)");
        }
        if (trouvees.size() > 1) {
            throw new SousChaineInvalide("Le nom « " + cible.chain() + " » désigne " + trouvees.size()
                    + " applications de l'environnement « " + environnement.getCode() + " » : utiliser chainId");
        }
        return trouvees.get(0);
    }

    private void exigerDroit(Chain chain, boolean avecDroits, String message) {
        if (!avecDroits) {
            return;
        }
        try {
            auth.assertDroit(chain, TypeDroit.CHAINE, ActionDroit.READ);
        } catch (AccessDeniedException e) {
            throw new SousChaineInvalide(message);
        }
    }

    /** Identifiant de la cible, sans contrôle de droit ni d'existence pour {@code chainId} ; vide si irrésoluble. */
    private Long idDeLaCible(VueJob vue) {
        try {
            SousChaineCible cible = SousChaineCible.analyser(vue.payload());
            if (cible.chainId() != null) {
                return cible.chainId();
            }
            return resoudre(cible, vue.environment(), false).getId();
        } catch (SousChaineInvalide e) {
            return null; // cible illisible : pas un arc (l'étape échouera à l'exécution avec son message)
        }
    }

    // ---- Graphe ----

    /**
     * Verrou global des écritures du graphe (une ligne, FOR UPDATE, jusqu'à la fin de la transaction). À prendre
     * APRÈS le verrou de la chaîne publiée et AVANT le verrou des jobs (ordre : chaîne, graphe, jobs) ; tout
     * appelant est dans une transaction.
     */
    public void verrouillerLeGraphe() {
        jdbc.queryForObject("select id from subchain_lock where id = 1 for update", Integer.class);
    }

    /**
     * Arcs chaîne -> chaînes cibles des étapes non retirées. {@code surcharges} : jobs vus tels qu'ils seront
     * (jobs modifiés par l'écriture en cours, y compris ceux qui ne sont pas encore SUB_CHAIN) ; les chaînes
     * qui les utilisent en tiennent compte. {@code chaineRemplacee} : ses arcs sont remplacés par
     * {@code ciblesVoulues} (conception de cette chaîne) ; nul = aucun remplacement.
     */
    public Map<Long, Set<Long>> arcs(Map<Long, VueJob> surcharges, Long chaineRemplacee, Set<Long> ciblesVoulues) {
        Map<Long, Set<Long>> arcs = new HashMap<>();
        for (ChainStep s : stepRepository.findActiveByJobType(JobType.SUB_CHAIN)) {
            VueJob vue = surcharges.getOrDefault(s.getJob().getId(), VueJob.de(s.getJob(), s.getChain().getEnvironment()));
            ajouter(arcs, s.getChain().getId(), vue);
        }
        for (Map.Entry<Long, VueJob> surcharge : surcharges.entrySet()) {
            for (Long chaineId : stepRepository.findChainIdsUsingJob(surcharge.getKey())) {
                ajouter(arcs, chaineId, surcharge.getValue());
            }
        }
        if (chaineRemplacee != null) {
            arcs.put(chaineRemplacee, new HashSet<>(ciblesVoulues));
        }
        return arcs;
    }

    private void ajouter(Map<Long, Set<Long>> arcs, Long chaineId, VueJob vue) {
        if (vue.type() != JobType.SUB_CHAIN) {
            return;
        }
        Long cible = idDeLaCible(vue);
        if (cible != null) {
            arcs.computeIfAbsent(chaineId, k -> new HashSet<>()).add(cible);
        }
    }

    /** Chaînes qui utilisent (étapes non retirées) l'un des jobs surchargés : à contrôler avec la chaîne publiée. */
    public Set<Long> chainesUtilisant(Collection<Long> jobIds) {
        Set<Long> chaines = new HashSet<>();
        jobIds.forEach(id -> chaines.addAll(stepRepository.findChainIdsUsingJob(id)));
        return chaines;
    }

    /**
     * Problèmes du graphe pour les chaînes données : chaque arc dont la cible mène de nouveau à la chaîne
     * (cycle, avec son chemin en noms de chaînes) et une profondeur d'imbrication au-delà du maximum.
     */
    public List<ProblemeGraphe> problemes(Map<Long, Set<Long>> arcs, Collection<Long> chaines) {
        List<ProblemeGraphe> problemes = new ArrayList<>();
        int max = properties.getSubchain().getMaxDepth();
        for (Long chaine : chaines) {
            for (Long cible : arcs.getOrDefault(chaine, Set.of())) {
                SousChaineGraphe.chemin(arcs, cible, chaine).ifPresent(retour -> {
                    List<Long> boucle = new ArrayList<>();
                    boucle.add(chaine);
                    boucle.addAll(retour);
                    problemes.add(new ProblemeGraphe(chaine, cible,
                            "Cycle de sous-chaînes (une chaîne ne peut pas se relancer elle-même, même indirectement) : "
                                    + libelle(boucle)));
                });
            }
            int profondeur = SousChaineGraphe.profondeurTotale(arcs, chaine);
            if (profondeur > max) {
                problemes.add(new ProblemeGraphe(chaine, null, "Profondeur de sous-chaînes excessive : "
                        + profondeur + " niveaux imbriqués autour de la chaîne « " + nom(chaine)
                        + " » (maximum " + max + ", scheduler.subchain.max-depth)"));
            }
        }
        return problemes;
    }

    private String libelle(List<Long> chemin) {
        Map<Long, String> noms = chainRepository.findAllById(chemin).stream()
                .collect(Collectors.toMap(Chain::getId, Chain::getName));
        return chemin.stream().map(id -> "« " + noms.getOrDefault(id, "chaîne " + id) + " »")
                .collect(Collectors.joining(" -> "));
    }

    /** Nom d'une chaîne pour un message (« chaîne N » si elle n'existe plus). */
    public String nomDeChaine(Long chaineId) {
        return nom(chaineId);
    }

    private String nom(Long chaineId) {
        return chainRepository.findById(chaineId).map(Chain::getName).orElse("chaîne " + chaineId);
    }

    // ---- Écrans hérités ----

    /**
     * Ajout ou changement de job d'une étape via {@code ChainController} : la chaîne gagne un arc vers la cible
     * du job. Prend le verrou du graphe. Sans effet si le job n'est pas SUB_CHAIN.
     *
     * @throws SousChaineInvalide si le payload, la cible, les droits, un cycle ou la profondeur l'interdisent
     */
    public void verifierEtape(Chain chain, Job job) {
        if (job.getType() != JobType.SUB_CHAIN) {
            return;
        }
        verrouillerLeGraphe();
        Chain cible = controlerJob(chain.getEnvironment(), job.getTaskPayload());
        Map<Long, Set<Long>> arcs = arcs(Map.of(), null, null);
        arcs.computeIfAbsent(chain.getId(), k -> new HashSet<>()).add(cible.getId());
        refuser(problemes(arcs, List.of(chain.getId())));
    }

    /**
     * Création ou modification d'un job via {@code JobController} : {@code job} doit être le job tel qu'il
     * sera (payload et type voulus ; {@code jobId} nul pour une création). Contrôle la cible puis, pour un job
     * existant, le graphe des chaînes qui l'utilisent. Sans effet si le job voulu n'est pas SUB_CHAIN.
     */
    public void verifierJob(Long jobId, VueJob voulu) {
        if (voulu.type() != JobType.SUB_CHAIN) {
            return;
        }
        verrouillerLeGraphe();
        controlerJob(voulu.environment(), voulu.payload());
        if (jobId == null) {
            return; // nouveau job : aucune chaîne ne l'utilise encore
        }
        Set<Long> affectees = chainesUtilisant(List.of(jobId));
        refuser(problemes(arcs(Map.of(jobId, voulu), null, null), affectees));
    }

    private static void refuser(List<ProblemeGraphe> problemes) {
        if (!problemes.isEmpty()) {
            throw new SousChaineInvalide(problemes.get(0).message());
        }
    }

    // ---- Exécution ----

    /**
     * Dernier filet à l'exécution : le lancement de {@code cible} par une étape de {@code parent} est refusé si
     * l'état courant du graphe (avec cet arc, même si l'étape a été retirée depuis) contient un cycle ou dépasse
     * la profondeur maximale.
     *
     * @throws SousChaineInvalide dans ces deux cas
     */
    public void verifierALExecution(Chain parent, Chain cible) {
        Map<Long, Set<Long>> arcs = copie(arcsALExecution());
        arcs.computeIfAbsent(parent.getId(), k -> new HashSet<>()).add(cible.getId());
        refuser(problemes(arcs, List.of(parent.getId())));
    }

    /** Graphe lu, et instant de lecture (nanoTime), réutilisé par le dernier filet à l'exécution (#170). */
    private record GrapheMemorise(Map<Long, Set<Long>> arcs, long luLe) {
    }

    private volatile GrapheMemorise grapheALExecution;

    /**
     * Arcs pour le dernier filet à l'exécution : relus au plus toutes les {@code scheduler.subchain.graphe-cache-ms}. Sans
     * cache, chaque lancement de sous-chaîne chargeait toutes les étapes SUB_CHAIN de la base avec leur chaîne (parcours
     * complet de {@code chain_step}, ~180 000 lignes/s à 100 000 jobs). Sûr : toute écriture du graphe est contrôlée
     * exactement à la conception, sous {@code subchain_lock} ; le filet ne rattrape que l'imprévu.
     */
    private Map<Long, Set<Long>> arcsALExecution() {
        long ttlNs = java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(properties.getSubchain().getGrapheCacheMs());
        GrapheMemorise g = grapheALExecution;
        if (ttlNs > 0 && g != null && System.nanoTime() - g.luLe() < ttlNs) {
            return g.arcs();
        }
        Map<Long, Set<Long>> lus = arcs(Map.of(), null, null);
        if (ttlNs > 0) {
            grapheALExecution = new GrapheMemorise(lus, System.nanoTime());
        }
        return lus;
    }

    private static Map<Long, Set<Long>> copie(Map<Long, Set<Long>> arcs) {
        Map<Long, Set<Long>> c = new HashMap<>();
        arcs.forEach((k, v) -> c.put(k, new HashSet<>(v)));
        return c;
    }
}
