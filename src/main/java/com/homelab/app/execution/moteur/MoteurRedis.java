package com.homelab.app.execution.moteur;

import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.Prise;
import com.homelab.app.execution.ResultatDemarrage;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.MetriquesSla;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.run.RunExecutor;
import com.homelab.app.scheduler.run.RunStateService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.Collection;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Moteur du mode redis : évalue les productions dues, met en file les runs prêts, prend ceux que les places permettent et
 * les démarre (acquittement WAIT) avant de les lancer. Tourne sur CHAQUE réplique, sans lease : la non double exécution
 * tient à la prise (retrait de la file dans un script) et au jeton de démarrage. Les fins et l'avancement des successeurs
 * sont le lot 5 ; une production n'est donc réévaluée que tant que des runs attendent des prérequis non terminés.
 */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class MoteurRedis {

    private static final Logger log = LoggerFactory.getLogger(MoteurRedis.class);

    /** Origine des scores de file (ms) : garde les scores exacts en double (< 2^53). */
    static final long ORIGINE_SCORE_MS = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli();
    static final int PRIORITE_BORNE = 1000;
    /** Productions évaluées au plus par cycle. */
    private static final int PRODUCTIONS_PAR_CYCLE = 500;

    private final MagasinExecutions magasin;
    private final SourceConfiguration source;
    private final Map<JobType, RunExecutor> executeurs = new EnumMap<>(JobType.class);
    private final GardeRedis garde;
    private final MetriquesSla sla;
    private final SchedulerMetrics metrics;
    private final SchedulerProperties proprietes;
    private final ClockService clock;
    private final String instance;

    @Autowired
    public MoteurRedis(MagasinExecutions magasin, SourceConfiguration source, Collection<RunExecutor> executeurs,
                       GardeRedis garde, MetriquesSla sla, SchedulerMetrics metrics, SchedulerProperties proprietes,
                       ClockService clock, LeaseService lease) {
        this(magasin, source, executeurs, garde, sla, metrics, proprietes, clock, lease.instanceId());
    }

    public MoteurRedis(MagasinExecutions magasin, SourceConfiguration source, Collection<RunExecutor> executeurs,
                       GardeRedis garde, MetriquesSla sla, SchedulerMetrics metrics, SchedulerProperties proprietes,
                       ClockService clock, String instance) {
        this.magasin = magasin;
        this.source = source;
        executeurs.forEach(e -> this.executeurs.put(e.type(), e));
        this.garde = garde;
        this.sla = sla;
        this.metrics = metrics;
        this.proprietes = proprietes;
        this.clock = clock;
        this.instance = instance;
    }

    /** Un cycle : évaluation des productions dues, puis, par type d'exécuteur, prise, démarrage et lancement. */
    public void cycle() {
        evaluer();
        int lot = proprietes.getMoteur().getPriseLot();
        for (Map.Entry<JobType, RunExecutor> e : executeurs.entrySet()) {
            JobType type = e.getKey();
            if (type == JobType.AGENT) {
                continue; // la remise aux agents est le lot 13
            }
            int places = e.getValue().placesLibres();
            if (places <= 0) {
                continue;
            }
            int limite = type == JobType.K8S_JOB ? proprietes.getK8s().getMaxConcurrent() : 0;
            List<Prise> prises = magasin.prendre(type, lot, places, limite, instance);
            if (prises.isEmpty()) {
                continue;
            }
            metrics.moteurPrises(type.name(), prises.size());
            for (Prise prise : prises) {
                try {
                    lancer(e.getValue(), prise);
                } catch (RuntimeException ex) {
                    log.error("Run {} : lancement en échec ({})", prise.runId(), ex.toString());
                }
            }
        }
    }

    /**
     * Évalue les productions dues : chaque run {@code WAITING} dont les prérequis sont terminés et satisfaits passe
     * {@code PENDING}. Une production reste à évaluer tant qu'un de ses runs attend un prérequis non terminé.
     *
     * @return nombre de runs passés PENDING
     */
    public int evaluer() {
        Instant maintenant = clock.now();
        int prepares = 0;
        for (long id : magasin.aEvaluer(maintenant, PRODUCTIONS_PAR_CYCLE)) {
            Optional<EtatProduction> production = magasin.production(id);
            if (production.isEmpty()) {
                magasin.evaluee(id);
                continue;
            }
            List<EtatRun> runs = magasin.runs(id);
            Map<Long, EtatRun> parEtape = new HashMap<>();
            runs.forEach(r -> parEtape.put(r.etapeId(), r));
            boolean attend = false;
            for (EtatRun run : runs) {
                if (run.statut() != RunStatus.WAITING) {
                    continue;
                }
                Etat etat = etat(production.get(), run, parEtape);
                if (etat == Etat.PRET) {
                    if (preparer(production.get(), run, maintenant)) {
                        prepares++;
                    } else if (magasin.run(id, run.id()).map(r -> r.statut() == RunStatus.WAITING).orElse(false)) {
                        attend = true; // non préparé (porte, pas d'exécuteur ici) : la production reste à évaluer
                    }
                } else if (etat == Etat.ATTEND) {
                    attend = true;
                }
            }
            if (!attend) {
                magasin.evaluee(id);
            }
        }
        return prepares;
    }

    private enum Etat { PRET, ATTEND, BLOQUE }

    /**
     * PRET : tous les prérequis sont terminés et leurs conditions satisfaites. ATTEND : un prérequis n'est pas terminé.
     * BLOQUE : prérequis terminés mais une condition non satisfaite (le SKIPPED de propagation est le lot 5).
     */
    private Etat etat(EtatProduction production, EtatRun run, Map<Long, EtatRun> parEtape) {
        boolean bloque = false;
        for (SourceConfiguration.Prerequis p : source.prerequis(production.chaineId(), production.versionChaine(), run.etapeId())) {
            EtatRun prerequis = parEtape.get(p.etapeId());
            if (prerequis == null) {
                return Etat.ATTEND;
            }
            RunStatus st = prerequis.statut();
            if (st == RunStatus.WAITING || st == RunStatus.PENDING || st == RunStatus.RUNNING || st == RunStatus.HELD) {
                return Etat.ATTEND;
            }
            // un saut décidé par l'opérateur compte comme terminé OK ; le SKIPPED de propagation reste un échec
            boolean sautOperateur = st == RunStatus.SKIPPED && prerequis.sauteParOperateur();
            boolean ok = st == RunStatus.DONE_OK || sautOperateur;
            boolean echec = st == RunStatus.DONE_KO || st == RunStatus.ABORTED || (st == RunStatus.SKIPPED && !sautOperateur);
            DependencyCondition condition = p.condition() != null ? p.condition() : DependencyCondition.ON_SUCCESS;
            boolean satisfaite = switch (condition) {
                case ON_SUCCESS -> ok;
                case ON_FAILURE -> echec;
                case ALWAYS -> true;
            };
            if (!satisfaite) {
                bloque = true;
            }
        }
        return bloque ? Etat.BLOQUE : Etat.PRET;
    }

    private boolean preparer(EtatProduction production, EtatRun run, Instant maintenant) {
        if (run.type() == JobType.GATE || run.type() == JobType.ERREUR_APPLICATION) {
            return false; // évalués par le moteur sans exécuteur : lot 9
        }
        if (run.type() == JobType.AGENT) {
            return pendingSansFile(production, run, "agent : lot 13");
        }
        if (source.aDesRessources(run.jobId())) {
            return pendingSansFile(production, run, "ressources : lot 8");
        }
        if (!executeurs.containsKey(run.type())) {
            return false; // aucun exécuteur sur cette instance : le run reste WAITING pour une réplique qui en a un
        }
        int priorite = Math.max(-PRIORITE_BORNE, Math.min(PRIORITE_BORNE, source.priorite(run.jobId())));
        long score = (PRIORITE_BORNE - priorite) * 1_000_000_000_000L + (maintenant.toEpochMilli() - ORIGINE_SCORE_MS);
        return magasin.preparer(production.id(), run.id(), score, maintenant);
    }

    /** PENDING avec un motif, sans entrer dans une file : jamais pris, ne bloque pas la tête de file. */
    private boolean pendingSansFile(EtatProduction production, EtatRun run, String motif) {
        return magasin.transition(production.id(), run.id(), RunStatus.WAITING, RunStatus.PENDING,
                Map.of("motif", motif)) == com.homelab.app.execution.ResultatTransition.FAITE;
    }

    /** Démarre le run pris puis le lance, seulement si le démarrage est acquitté. */
    private void lancer(RunExecutor executeur, Prise prise) {
        Optional<EtatProduction> production = magasin.production(prise.productionId());
        if (production.isEmpty() || magasin.run(prise.productionId(), prise.runId()).isEmpty()) {
            return;
        }
        ResultatDemarrage res = magasin.demarrer(prise.productionId(), prise.runId(), prise.jeton(), clock.now());
        if (res.issue() == ResultatDemarrage.Issue.NON_ACQUITTE) {
            metrics.moteurNonAcquitte();
            log.warn("Run {} : démarrage non acquitté (WAIT), remis en file, rien n'est lancé", prise.runId());
            return;
        }
        if (res.issue() != ResultatDemarrage.Issue.DEMARRE) {
            return; // jeton ou statut différent : un autre a la main
        }
        garde.memoriser(prise.runId(), prise.productionId());
        EtatRun etat;
        try {
            etat = magasin.run(prise.productionId(), prise.runId()).orElseThrow();
            Run run = source.construireRun(production.get(), etat);
            RunStateService.annoncerPreDemarre(prise.runId());
            executeur.dispatch(run);
        } catch (RuntimeException e) {
            log.error("Run {} : lancement impossible ({}), remis en file", prise.runId(), e.toString());
            magasin.remettreEnFile(prise.productionId(), prise.runId(), instance, clock.now());
            return;
        } finally {
            RunStateService.oublierPreDemarre(prise.runId());
        }
        // sans place l'exécuteur a remis le run en file (garde) : ni lancé ni compté
        Optional<EtatRun> apres = magasin.run(prise.productionId(), prise.runId());
        if (apres.isPresent() && apres.get().statut() == RunStatus.PENDING) {
            return;
        }
        metrics.runDispatched();
        if (sla != null && etat.tentative() == 1) {
            SourceConfiguration.Contexte contexte = source.contexte(production.get().chaineId());
            boolean tete = source.prerequis(production.get().chaineId(), production.get().versionChaine(), etat.etapeId()).isEmpty();
            sla.enregistrerDemarrage(contexte.environnement(), contexte.chaine(), etat.type().name(), "planifie",
                    tete ? "tete" : "aval", res.retardMs());
        }
    }
}
