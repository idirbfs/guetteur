package com.homelab.app.scheduler.run;

import com.homelab.app.domain.JobRessource;
import com.homelab.app.domain.Ressource;
import com.homelab.app.domain.RessourceJeton;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.JobRessourceRepository;
import com.homelab.app.repository.RessourceJetonRepository;
import com.homelab.app.repository.RessourceRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.MetriquesRessources;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Jetons des ressources (mutex / quotas) : acquisition atomique « tout ou rien » avant le lancement d'un run, libération
 * à sa fin et par balayage (voir {@code docs/superpowers/specs/2026-11-16-ressources-priorites-design.md}).
 *
 * <p>Atomicité : les lignes des ressources voulues sont verrouillées ({@code FOR UPDATE}) par id croissant, l'occupation
 * est relue sous ce verrou, puis tous les jetons sont insérés dans la même transaction. Deux fils ou deux répliques ne
 * peuvent donc jamais dépasser la capacité, et l'ordre global des verrous exclut l'interblocage.
 */
@Service
public class RessourceService {

    private static final Logger log = LoggerFactory.getLogger(RessourceService.class);

    /** Statuts d'un run qui peut légitimement détenir des jetons. */
    static final List<RunStatus> ACTIFS = List.of(RunStatus.PENDING, RunStatus.RUNNING);

    /** Issue d'une acquisition : {@code ok}, ou le motif d'attente (nom de la ressource qui manque). */
    public record Acquisition(boolean ok, String motif) {
        static final Acquisition OK = new Acquisition(true, null);
    }

    private final RessourceRepository ressources;
    private final JobRessourceRepository besoins;
    private final RessourceJetonRepository jetons;
    private final RunRepository runs;
    private final ClockService clock;
    private final MetriquesRessources metriques;

    public RessourceService(RessourceRepository ressources, JobRessourceRepository besoins, RessourceJetonRepository jetons,
                            RunRepository runs, ClockService clock, MetriquesRessources metriques) {
        this.ressources = ressources;
        this.besoins = besoins;
        this.jetons = jetons;
        this.runs = runs;
        this.clock = clock;
        this.metriques = metriques;
    }

    /**
     * Jobs qui consomment au moins une ressource (#147), d'après le dernier balayage et les acquisitions faites depuis
     * par cette instance ; nul tant qu'aucun balayage n'a eu lieu (tout est alors libéré comme avant). Sert à ne pas
     * faire un DELETE à chaque fin de run d'un job sans ressource. Un job lié depuis et dont les jetons auraient été pris
     * ailleurs voit ses jetons rendus par le balayage suivant (run inactif).
     */
    private volatile Set<Long> consommateurs;

    /** Vrai si le job consomme au moins une ressource (une requête indexée : chemin chaud du moteur). */
    public boolean consomme(Long jobId) {
        return besoins.existsByJobId(jobId);
    }

    /** Parmi ces jobs, ceux qui consomment au moins une ressource : une requête (découpée par 1 000 identifiants). */
    public java.util.Set<Long> consommateurs(java.util.Collection<Long> jobIds) {
        java.util.Set<Long> r = new java.util.HashSet<>();
        List<Long> ids = new java.util.ArrayList<>(jobIds);
        for (int i = 0; i < ids.size(); i += 1000) {
            for (JobRessource jr : besoins.findByJobIdInOrderByJobIdAscRessourceIdAsc(ids.subList(i, Math.min(ids.size(), i + 1000)))) {
                r.add(jr.getJobId());
            }
        }
        return r;
    }

    /**
     * Acquiert tous les jetons du job du run, ou aucun. Idempotent : un run qui détient déjà ses jetons (rejeu après un
     * crash, passe suivante d'un run réservé) réussit sans rien reprendre. Transaction propre (commit immédiat, comme
     * les transitions d'état). En cas d'attente, le motif « en attente de la ressource X » est posé sur le run.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public Acquisition acquerir(Run run) {
        List<JobRessource> voulus = besoins.findByJobIdOrderByRessourceId(run.getJob().getId());
        if (voulus.isEmpty()) {
            return Acquisition.OK;
        }
        noterConsommateur(run.getJob().getId());
        if (jetons.existsByRunId(run.getId())) {
            runs.effacerMotifAttente(run.getId());
            return Acquisition.OK;
        }
        List<Long> ids = voulus.stream().map(JobRessource::getRessourceId).toList();
        Map<Long, Ressource> verrouillees = ressources.verrouiller(ids).stream()
                .collect(Collectors.toMap(Ressource::getId, Function.identity()));
        // un seul manque suffit à tout refuser ; la première ressource manquante (ordre des ids) donne le motif
        for (JobRessource v : voulus) {
            Ressource r = verrouillees.get(v.getRessourceId());
            if (r == null) {
                continue; // supprimée entre-temps (FK : ne peut arriver qu'après la suppression du lien) : ignorée
            }
            long utilise = jetons.utilise(r.getId());
            if (utilise + v.getQuantite() > r.getCapacite()) {
                String motif = "en attente de la ressource " + r.getName() + " (" + utilise + "/" + r.getCapacite()
                        + " utilisés, " + v.getQuantite() + " demandé" + (v.getQuantite() > 1 ? "s" : "") + ")";
                runs.poserMotifAttente(run.getId(), motif);
                metriques.refus(r.getName());
                return new Acquisition(false, motif);
            }
        }
        Instant maintenant = clock.now();
        List<RessourceJeton> pris = new ArrayList<>();
        for (JobRessource v : voulus) {
            if (verrouillees.containsKey(v.getRessourceId())) {
                pris.add(new RessourceJeton(run.getId(), v.getRessourceId(), v.getQuantite(), maintenant));
            }
        }
        jetons.saveAllAndFlush(pris);
        runs.effacerMotifAttente(run.getId());
        metriques.acquisition();
        return Acquisition.OK;
    }

    private void noterConsommateur(Long jobId) {
        Set<Long> c = consommateurs;
        if (c != null && jobId != null) {
            c.add(jobId);
        }
    }

    /**
     * Comme {@link #liberer(Long)}, sans requête pour un job qui ne consomme aucune ressource d'après la liste du dernier
     * balayage (#147) : c'était un DELETE inutile à chaque fin de run.
     */
    @Transactional
    public int liberer(Long runId, Long jobId) {
        Set<Long> c = consommateurs;
        if (c != null && jobId != null && !c.contains(jobId)) {
            return 0;
        }
        return liberer(runId);
    }

    /** Rend les jetons d'un run (transaction de l'appelant : les transitions d'état sont déjà en REQUIRES_NEW). */
    @Transactional
    public int liberer(Long runId) {
        int n = jetons.libererDuRun(runId);
        if (n > 0) {
            log.debug("Run {} : {} jeton(s) libéré(s)", runId, n);
        }
        return n;
    }

    /**
     * Balayage du tick : libère les jetons des runs qui ne sont plus {@code PENDING} ni {@code RUNNING}, puis ceux d'un run
     * {@code PENDING} plus vieux que le TTL de leur ressource (réservation périmée). Un jeton de run {@code RUNNING} n'expire
     * jamais seul. Idempotent, sûr sur toute réplique.
     *
     * @return nombre de jetons libérés
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int balayer() {
        Set<Long> c = java.util.concurrent.ConcurrentHashMap.newKeySet();
        c.addAll(besoins.jobsConsommateurs());
        consommateurs = c;
        int liberes = jetons.libererDesRunsInactifs(ACTIFS);
        Instant maintenant = clock.now();
        // TTL minimal : 1 s ; les candidats sont ensuite filtrés avec le TTL de leur ressource
        List<RessourceJeton> candidats = jetons.plusAnciensQue(maintenant.minusSeconds(1));
        if (!candidats.isEmpty()) {
            Map<Long, Ressource> parId = ressources.findAllById(
                    candidats.stream().map(RessourceJeton::getRessourceId).collect(Collectors.toSet()))
                    .stream().collect(Collectors.toMap(Ressource::getId, Function.identity()));
            Set<Long> runsEnAttente = new java.util.HashSet<>();
            for (RessourceJeton j : candidats) {
                Ressource r = parId.get(j.getRessourceId());
                if (r == null || Duration.between(j.getAcquisLe(), maintenant).getSeconds() <= r.getTtlSecondes()) {
                    continue;
                }
                if (runs.statutDe(j.getRunId()) == RunStatus.PENDING) {
                    runsEnAttente.add(j.getRunId());
                }
            }
            for (Long runId : runsEnAttente) {
                // les jetons d'un même run partent ensemble (tout ou rien) : au moins un est périmé
                liberes += jetons.libererDuRun(runId);
                log.warn("Run {} : réservation de ressources périmée (TTL dépassé), jetons libérés", runId);
            }
        }
        if (liberes > 0) {
            log.info("Balayage des ressources : {} jeton(s) libéré(s)", liberes);
        }
        return liberes;
    }

    /** Vrai si le run peut être remis à un agent : pas de ressource consommée, ou jetons déjà acquis. */
    public boolean pretPourRemise(Run run) {
        return !besoins.existsByJobId(run.getJob().getId()) || jetons.existsByRunId(run.getId());
    }

    /**
     * {@link #pretPourRemise} pour tout un paquet en au plus deux requêtes (jobs ayant des besoins, runs ayant des
     * jetons) : la deuxième est omise si aucun job du paquet ne consomme de ressource.
     *
     * @param jobParRun job de chaque run du paquet
     * @return identifiants des runs qui peuvent être remis
     */
    public Set<Long> pretsPourRemise(Map<Long, Long> jobParRun) {
        Set<Long> prets = new java.util.LinkedHashSet<>(jobParRun.keySet());
        if (jobParRun.isEmpty()) {
            return prets;
        }
        Set<Long> avecBesoins = new java.util.HashSet<>(besoins.jobsAvecBesoins(new java.util.HashSet<>(jobParRun.values())));
        if (avecBesoins.isEmpty()) {
            return prets;
        }
        List<Long> aVerifier = jobParRun.entrySet().stream().filter(e -> avecBesoins.contains(e.getValue()))
                .map(Map.Entry::getKey).toList();
        Set<Long> detenteurs = new java.util.HashSet<>(jetons.runsAvecJetons(aVerifier));
        prets.removeIf(id -> avecBesoins.contains(jobParRun.get(id)) && !detenteurs.contains(id));
        return prets;
    }
}
