package com.homelab.app.scheduler.run;

import com.homelab.app.web.RequeteInvalide;
import com.homelab.app.domain.Agent;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.AlertService;
import com.homelab.app.scheduler.SchedulerMetrics;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Transitions d'état d'un run et d'une production — toutes passent par compare-and-swap SQL
 * dans une transaction dédiée (REQUIRES_NEW) afin d'être immédiatement commitées avant
 * tout lancement de thread asynchrone d'exécuteur.
 */
@Service
public class RunStateService {

    private static final Logger log = LoggerFactory.getLogger(RunStateService.class);

    private final RunRepository runRepository;

    /** Journal d'exploitation (#266) ; absent des montages de test qui n'en ont pas besoin. */
    private com.homelab.app.scheduler.JournalSysteme journal;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setJournal(com.homelab.app.scheduler.JournalSysteme journal) {
        this.journal = journal;
    }
    private final ProductionRepository productionRepository;
    private final SchedulerMetrics metrics;
    private final AlertService alerts;
    private final ClockService clock;
    /** Publie {@link com.homelab.app.scheduler.AvancementDemande} (absent dans les tests qui construisent le service à la main). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.context.ApplicationEventPublisher evenements;
    /** Verrou de ligne de l'agent pour la remise (absent dans les tests qui construisent le service à la main). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AgentRepository agentRepository;

    /** Événements temps réel : le batch JDBC contourne l'aspect posé sur les CAS du dépôt, on publie ici (après commit). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.tempsreel.PublicateurTempsReel temps;

    private void annoncerRunning(Long runId) {
        if (temps != null) {
            temps.publier(com.homelab.app.tempsreel.EvenementTempsReel.run(runId, RunStatus.RUNNING.name()));
        }
    }

    /** UPDATE en batch JDBC des CAS par lot (absent dans les tests qui construisent le service à la main). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    /** Commit asynchrone local (#160) ; absent dans les tests qui construisent le service à la main = commit synchrone. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private CommitAsynchrone commitAsynchrone;

    private void commitAsynchroneSi(boolean sansEffetExterne) {
        if (sansEffetExterne && commitAsynchrone != null) {
            commitAsynchrone.appliquer();
        }
    }

    /** Métriques de SLA (absentes dans les tests qui construisent le service à la main). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.scheduler.MetriquesSla sla;

    /** Identité de l'instance qui lance (absente dans les tests qui construisent le service à la main). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.scheduler.LeaseService lease;

    /**
     * Garde du moteur Redis : présente seulement en mode redis, elle prend la garde de lancement, la remise sans lancement et les
     * fins des runs du magasin, avant tout accès au dépôt (aucune écriture dans postgres pour ces runs).
     */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.execution.moteur.GardeRedis gardeRedis;

    /** Runs AGENT du magasin (mode redis) : accusés, résultats et remise, sans accès à la table run. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.execution.moteur.GardeAgentsRedis gardeAgents;

    private String instance() {
        return lease != null ? lease.instanceId() : null;
    }

    /** Fencing : dans la transaction d'une écriture du moteur, refuse (LeasePerdu, donc annulation) si le lease a été repris. */
    private void verifierFencing() {
        if (lease != null) {
            lease.verifierFencing();
        }
    }

    /** Jetons de ressources, rendus à chaque sortie de RUNNING (absent dans les tests qui construisent le service à la main). */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private RessourceService ressourceService;

    /**
     * Rend les jetons du run. Ne lève jamais : en cas d'échec le balayage du tick (jetons dont le run n'est plus actif)
     * les libère. Appelé dans la transaction REQUIRES_NEW de la transition, donc commité avec elle.
     */
    private void libererJetons(Long runId) {
        libererJetons(runId, null);
    }

    /** Comme {@link #libererJetons(Long)} ; avec le job, sans requête s'il ne consomme aucune ressource (#147). */
    private void libererJetons(Long runId, Long jobId) {
        if (ressourceService == null) {
            return;
        }
        try {
            ressourceService.liberer(runId, jobId);
        } catch (RuntimeException e) {
            log.warn("Libération des jetons du run {} impossible (le balayage du tick prendra le relais)", runId, e);
        }
    }

    private void mesurerFin(Long runId, RunStatus statut) {
        if (sla == null) {
            return;
        }
        // après le commit et hors du fil appelant (#148) : la mesure lit le run et sa durée prévue (deux requêtes), qui
        // allongeaient la transaction d'un lot de fins et retardaient l'écriture des fins suivantes
        if (org.springframework.transaction.support.TransactionSynchronizationManager.isSynchronizationActive()) {
            org.springframework.transaction.support.TransactionSynchronizationManager.registerSynchronization(
                    new org.springframework.transaction.support.TransactionSynchronization() {
                        @Override
                        public void afterCommit() {
                            sla.terminePlusTard(runId, statut);
                        }
                    });
        } else {
            sla.terminePlusTard(runId, statut);
        }
    }

    public RunStateService(RunRepository runRepository, ProductionRepository productionRepository,
                           SchedulerMetrics metrics, AlertService alerts, ClockService clock) {
        this.runRepository = runRepository;
        this.productionRepository = productionRepository;
        this.metrics = metrics;
        this.alerts = alerts;
        this.clock = clock;
    }

    /**
     * PENDING -> RUNNING (CAS). Commité immédiatement avant le lancement du worker.
     * {@code startedAt} = début de la tentative en cours (remplacé à chaque tentative) : le seuil
     * d'orphelin, le dépassement de durée et la durée prévue portent sur la tentative, sans les
     * tentatives précédentes ni les délais de relance.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean markRunning(Run run) {
        verifierFencing();
        Instant now = clock.now();
        int rows = runRepository.cas(run.getId(), RunStatus.PENDING, RunStatus.RUNNING, now, null);
        if (rows == 1) {
            String instance = instance();
            if (instance != null) {
                runRepository.poserInstance(run.getId(), instance); // propriété : vidange et orphelins (V36)
            }
            runRepository.effacerMotifAttente(run.getId()); // parti : plus aucun motif d'attente (thread, ressource)
            Optional<Run> fresh = runRepository.findById(run.getId());
            fresh.ifPresent(r -> {
                r.setStartedAt(now);
                r.setAttempt((r.getAttempt() == null ? 0 : r.getAttempt()) + 1);
                r.setNextAttemptAt(null);
                runRepository.saveAndFlush(r);
            });
            metrics.runDispatched();
            if (sla != null) {
                sla.demarrage(run.getId());
            }
            return true;
        }
        return false;
    }

    /**
     * Runs dont le CAS PENDING -> RUNNING a déjà été commité par lot ({@link #markRunningLot}) sur CE thread : l'exécuteur
     * lancé juste après par le moteur ne refait pas le CAS ({@link ExecutorSupport#start}). Vide hors de ce chemin.
     */
    private static final ThreadLocal<java.util.Set<Long>> PRE_DEMARRES = ThreadLocal.withInitial(java.util.HashSet::new);

    /** Annonce que le run {@code runId} est déjà RUNNING (lot) : le prochain {@code start} de ce thread le consomme. */
    public static void annoncerPreDemarre(Long runId) {
        PRE_DEMARRES.get().add(runId);
    }

    /** Oublie l'annonce (le lancement a eu lieu, ou a échoué avant de consommer l'annonce). */
    public static void oublierPreDemarre(Long runId) {
        PRE_DEMARRES.get().remove(runId);
    }

    /** Vrai (une seule fois) si le run a été démarré par lot avant ce lancement. */
    static boolean consommerPreDemarre(Long runId) {
        return PRE_DEMARRES.get().remove(runId);
    }

    /**
     * PENDING -> RUNNING pour un lot de runs, en UNE transaction (un seul commit, donc un seul fsync, au lieu d'un par run).
     * Chaque run suit exactement {@link #markRunning} : CAS conditionné à PENDING (un run déjà pris est simplement absent du
     * résultat), {@code startedAt}, {@code attempt + 1}, métrique de dispatch et mesure de SLA. Commité avant tout
     * lancement d'exécuteur. Les mesures ne font jamais échouer le lot.
     *
     * @return identifiants des runs effectivement passés RUNNING par ce lot
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public java.util.Set<Long> markRunningLot(List<Run> runs) {
        verifierFencing();
        java.util.Set<Long> pris = new java.util.LinkedHashSet<>();
        if (runs.isEmpty()) {
            return pris;
        }
        Instant now = clock.now();
        List<Long> ids = runs.stream().map(Run::getId).distinct().toList();
        Map<Long, AvantDemarrage> avant = lireAvant(ids);
        // une requête pour le paquet, lue AVANT que les jetons puissent être rendus
        Map<Long, Instant> acquis = sla != null ? sla.acquisDesRuns(ids) : Map.of();
        List<Long> candidats = enOrdreDeVerrou(ids.stream().filter(avant::containsKey).toList());
        String instance = instance();
        int[] res = jdbc.batchUpdate(
                "update run set status = 'RUNNING', started_at = ?, attempt = coalesce(attempt, 0) + 1,"
                        + " next_attempt_at = null, motif_attente = null, instance_id = ? where id = ? and status = 'PENDING'",
                new org.springframework.jdbc.core.BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(java.sql.PreparedStatement ps, int i) throws java.sql.SQLException {
                        ps.setObject(1, java.time.OffsetDateTime.ofInstant(now, java.time.ZoneOffset.UTC));
                        ps.setString(2, instance);
                        ps.setLong(3, candidats.get(i));
                    }

                    @Override
                    public int getBatchSize() {
                        return candidats.size();
                    }
                });
        List<com.homelab.app.scheduler.MetriquesSla.Demarrage> mesures = new java.util.ArrayList<>();
        for (int i = 0; i < candidats.size(); i++) {
            Long id = candidats.get(i);
            if (res[i] == 0 || res[i] == java.sql.Statement.EXECUTE_FAILED) {
                continue;
            }
            pris.add(id);
            metrics.runDispatched();
            annoncerRunning(id);
            if (avant.get(id).premierEssai()) {
                mesures.add(new com.homelab.app.scheduler.MetriquesSla.Demarrage(id, now, acquis.get(id)));
            }
        }
        if (sla != null) {
            sla.mesurerApresCommit(mesures);
        }
        return pris;
    }

    private Map<Long, AvantDemarrage> lireAvant(List<Long> ids) {
        Map<Long, AvantDemarrage> avant = new java.util.HashMap<>();
        for (AvantDemarrage a : runRepository.avantDemarrage(ids)) {
            avant.put(a.runId(), a);
        }
        return avant;
    }

    /**
     * RUNNING -> PENDING d'un run démarré par lot mais jamais lancé (incident du moteur, pas du job) : annule la tentative
     * ({@code attempt - 1}, {@code startedAt} remis à null) pour que ses retries restent intacts ; repris au tick suivant.
     * CAS conditionné à RUNNING : un run terminé ou abandonné entre-temps n'est pas touché.
     *
     * @return vrai si le run a été remis PENDING
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean remettreEnAttenteSansLancement(Long runId) {
        if (gardeRedis != null) {
            return gardeRedis.remettreEnAttenteSansLancement(runId);
        }
        if (runRepository.cas(runId, RunStatus.RUNNING, RunStatus.PENDING, null, null) != 1) {
            return false;
        }
        runRepository.findById(runId).ifPresent(r -> {
            r.setStartedAt(null);
            r.setAttempt(Math.max(0, (r.getAttempt() == null ? 0 : r.getAttempt()) - 1));
            runRepository.saveAndFlush(r);
        });
        libererJetons(runId); // comme le retour PENDING des retries : jetons rendus, réacquis à la relance (PENDING est « actif »)
        return true;
    }

    /**
     * Transition CAS non terminale (ex. WAITING -> PENDING) pour un lot de runs en une transaction. Refuse les cibles
     * terminales (elles libèrent des jetons et réveillent le moteur : {@link #casRun}).
     *
     * @return identifiants des runs effectivement passés à {@code target}
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public java.util.Set<Long> casRunLot(List<Long> runIds, RunStatus expected, RunStatus target) {
        verifierFencing();
        if (target == RunStatus.SKIPPED || target == RunStatus.ABORTED || target == RunStatus.DONE_OK
                || target == RunStatus.DONE_KO) {
            throw new RequeteInvalide("cible terminale refusée pour un lot : " + target);
        }
        // WAITING -> PENDING : aucun lancement ne suit, une transition perdue est refaite par la passe suivante
        commitAsynchroneSi(expected == RunStatus.WAITING && target == RunStatus.PENDING);
        java.util.Set<Long> changes = new java.util.LinkedHashSet<>();
        for (Long id : enOrdreDeVerrou(runIds)) {
            if (runRepository.cas(id, expected, target, null, null) == 1) {
                changes.add(id);
            }
        }
        return changes;
    }

    /**
     * Identifiants triés : toute transaction qui modifie plusieurs lignes {@code run} ou {@code production} les verrouille dans
     * l'ordre croissant des identifiants. Sans cet ordre commun, le moteur (lots en parallèle) et la remise des agents prenaient
     * les mêmes lignes dans des ordres différents : deadlock, détecté par Postgres après {@code deadlock_timeout} (1 s), qui
     * retardait d'autant tout un créneau.
     */
    static List<Long> enOrdreDeVerrou(java.util.Collection<Long> ids) {
        return ids.stream().distinct().sorted().toList();
    }

    /** Fins triées par id de run croissant (même ordre de verrou que {@link #enOrdreDeVerrou}). */
    static List<FinDeRun> finsEnOrdreDeVerrou(List<FinDeRun> fins) {
        return fins.stream().sorted(java.util.Comparator.comparing(f -> f.run().getId(),
                java.util.Comparator.nullsLast(java.util.Comparator.naturalOrder()))).toList();
    }

    /** PENDING -> RUNNING pour un lot de productions en une transaction (CAS par production, sans effet de bord). */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int demarrerProductionsLot(List<Long> productionIds, Instant startedAt) {
        verifierFencing();
        commitAsynchroneSi(true); // production PENDING -> RUNNING : redémarrée par la passe suivante si perdue
        int n = 0;
        for (Long id : enOrdreDeVerrou(productionIds)) {
            n += productionRepository.cas(id, ProductionStatus.PENDING, ProductionStatus.RUNNING, startedAt, null);
        }
        return n;
    }

    /**
     * Remise par lot sur le magasin (mode redis) : la ligne de l'agent est verrouillée d'abord (ordre chaîne, agent, runs), suspension
     * et {@code runs_max} relus en base, puis le script du magasin pose les lancements et le lot est acquitté (WAIT) avant retour.
     * Commité (acquitté) avant tout envoi de {@code LANCER}.
     *
     * @return les runs effectivement remis ; vide si l'agent est absent ou suspendu, ou si le lot n'est pas acquitté
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public List<com.homelab.app.execution.RefRun> remettreAgentLotMagasin(
            Long agentId, List<com.homelab.app.execution.MagasinAgents.Remise> demandes) {
        Optional<Agent> verrou = agentRepository.lockById(agentId);
        if (gardeAgents == null || verrou.isEmpty() || verrou.get().isSuspendu() || demandes.isEmpty()) {
            return List.of();
        }
        return gardeAgents.remettreLot(agentId, verrou.get().getRunsMax(), demandes);
    }

    /**
     * Remise d'un run {@code AGENT} à son agent : CAS {@code PENDING -> RUNNING} qui pose aussi {@code lancement_id},
     * {@code agent_id} (agent figé sur le run), {@code remis_le}, {@code started_at}, {@code attempt + 1},
     * {@code next_attempt_at = NULL} et efface le {@code recu_le} d'une tentative précédente. Commité avant l'envoi du
     * {@code LANCER} : c'est le SEUL passage avant l'envoi (CAS perdu ⇒ rien n'est envoyé).
     *
     * <p>La ligne de l'agent est d'abord verrouillée ({@code SELECT … FOR UPDATE}) : les remises d'un même agent sont
     * sérialisées entre fils et entre répliques, et la suspension et la limite {@code runs_max} sont relues en base
     * sous ce verrou. Garantie : une remise n'aboutit jamais vers un agent suspendu (suspension commitée avant elle),
     * et le nombre de runs {@code RUNNING} figés sur l'agent ne dépasse jamais {@code runs_max} (sauf baisse de
     * {@code runs_max} par l'opérateur alors que des runs tournent : aucun n'est retiré, les remises attendent).
     *
     * @return vrai si ce run vient d'être remis sous ce {@code lancementId} ; faux si le run n'est plus {@code PENDING},
     *     si son retry n'est pas échu, si son job ne vise plus cet agent, ou si l'agent est absent, suspendu ou plein
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean remettreAgent(Long runId, Long agentId, String lancementId) {
        Optional<Agent> verrou = agentRepository.lockById(agentId);
        if (verrou.isEmpty()) {
            return false;
        }
        Agent agent = verrou.get();
        if (agent.isSuspendu() || runRepository.compterRunningDeLAgent(agentId) >= agent.getRunsMax()) {
            return false;
        }
        if (ressourceService != null) {
            Run candidat = runRepository.findById(runId).orElse(null);
            if (candidat != null && !ressourceService.pretPourRemise(candidat)) {
                return false; // jetons de ressources pas encore acquis par le moteur : jamais de remise sans eux
            }
        }
        if (runRepository.remettreAgent(runId, agent, lancementId, clock.now()) != 1) {
            return false;
        }
        metrics.runDispatched();
        if (sla != null) {
            sla.demarrage(runId);
        }
        return true;
    }

    /**
     * Remise par lot à un agent : comme {@link #remettreAgent} pour chaque run, mais en UNE transaction (un seul commit,
     * donc un seul fsync, au lieu d'un par run). L'agent est verrouillé une fois ; suspension et {@code runs_max} sont
     * relus sous ce verrou et les places se décomptent au fil du lot. Chaque CAS reste conditionnel à {@code PENDING} :
     * un run perdu (annulé, déjà pris, retry non échu, ressources non acquises, plus de place) est absent du résultat et
     * rien ne doit être envoyé pour lui. Mêmes effets que le chemin unitaire (lancement, agent figé, {@code startedAt},
     * {@code attempt}, métrique de dispatch, mesure de SLA). Commité avant tout envoi de {@code LANCER}.
     *
     * @param lancements {@code lancementId} neuf par identifiant de run, dans l'ordre de remise voulu
     * @return identifiants des runs effectivement remis par ce lot
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public java.util.Set<Long> remettreAgentLot(Long agentId, Map<Long, String> lancements) {
        return remettreAgentLot(agentId, lancements, java.util.Set.of());
    }

    /**
     * {@link #remettreAgentLot(Long, Map)} avec, pour les runs de {@code enAttente}, une seconde voie : un run {@code WAITING}
     * peut être remis directement ({@code WAITING -> RUNNING}) à l'instant de son créneau, sans attendre que le moteur le
     * passe {@code PENDING}. Cette voie n'est ouverte que si le CAS SQL vérifie, dans la même instruction, tout ce que le
     * moteur vérifierait avant de lancer l'étape : étape de tête (aucune dépendance), job AGENT de cet agent sans priorité
     * ni ressource (jetons), pas de retry en attente, production {@code PENDING} sans parent dont le créneau est échu et
     * dont la chaîne n'a aucun lien entrant (barrière entre applications). Un run {@code HELD} ou {@code SKIPPED} n'est pas
     * {@code WAITING} : il n'est jamais pris. Les autres runs gardent le chemin normal ({@code PENDING}).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public java.util.Set<Long> remettreAgentLot(Long agentId, Map<Long, String> lancements, java.util.Set<Long> enAttente) {
        java.util.Set<Long> pris = new java.util.LinkedHashSet<>();
        Optional<Agent> verrou = agentRepository.lockById(agentId);
        if (verrou.isEmpty() || lancements.isEmpty()) {
            return pris;
        }
        Agent agent = verrou.get();
        if (agent.isSuspendu()) {
            return pris;
        }
        long places = agent.getRunsMax() - runRepository.compterRunningDeLAgent(agentId);
        Instant now = clock.now();
        List<Long> ids = new java.util.ArrayList<>(lancements.keySet());
        Map<Long, AvantDemarrage> avant = lireAvant(ids);
        ids.removeIf(id -> !avant.containsKey(id));
        if (ressourceService != null) {
            Map<Long, Long> jobParRun = new java.util.LinkedHashMap<>();
            ids.forEach(id -> jobParRun.put(id, avant.get(id).jobId()));
            Set<Long> prets = ressourceService.pretsPourRemise(jobParRun);
            ids.removeIf(id -> !prets.contains(id)); // jetons pas encore acquis : jamais de remise sans eux
        }
        // une requête pour le paquet, lue AVANT que les jetons puissent être rendus (job court)
        Map<Long, Instant> acquis = sla != null ? sla.acquisDesRuns(ids) : Map.of();
        List<com.homelab.app.scheduler.MetriquesSla.Demarrage> mesures = new java.util.ArrayList<>();
        int debut = 0;
        // un lot JDBC au plus de {places} candidats ; un CAS perdu libère une place pour les candidats suivants
        while (places > 0 && debut < ids.size()) {
            List<Long> sous = enOrdreDeVerrou(ids.subList(debut, (int) Math.min(ids.size(), debut + places)));
            debut += sous.size();
            int[] res = remettreEnBatch(sous, agent, lancements, now, enAttente);
            for (int i = 0; i < sous.size(); i++) {
                Long id = sous.get(i);
                boolean ok = res[i] > 0 || (res[i] == java.sql.Statement.SUCCESS_NO_INFO
                        && runRepository.existsByIdAndLancementIdAndStatus(id, lancements.get(id), RunStatus.RUNNING));
                if (!ok) {
                    continue;
                }
                places--;
                metrics.runDispatched();
                annoncerRunning(id);
                if (avant.get(id).premierEssai()) {
                    mesures.add(new com.homelab.app.scheduler.MetriquesSla.Demarrage(id, now, acquis.get(id)));
                }
                pris.add(id);
            }
        }
        if (sla != null) {
            sla.mesurerApresCommit(mesures);
        }
        return pris;
    }

    /** Même CAS que {@code RunRepository#remettreAgent}, en batch JDBC (une valeur de {@code lancement_id} par run). */
    private int[] remettreEnBatch(List<Long> sous, Agent agent, Map<Long, String> lancements, Instant now,
                                  java.util.Set<Long> enAttente) {
        return jdbc.batchUpdate(
                "update run r set status = 'RUNNING', lancement_id = ?, agent_id = ?, remis_le = ?, recu_le = null,"
                        + " started_at = ?, attempt = coalesce(attempt, 0) + 1, next_attempt_at = null"
                        + " where r.id = ? and ("
                        + "(r.status = 'PENDING' and (r.next_attempt_at is null or r.next_attempt_at <= ?))"
                        // voie « à l'heure » : étape de tête WAITING d'une production échue (mêmes gardes que le moteur)
                        + " or (? = 1 and r.status = 'WAITING' and r.next_attempt_at is null"
                        + " and not exists (select 1 from chain_dependency d where d.chain_step_id = r.chain_step_id)"
                        + " and not exists (select 1 from job_ressource jr where jr.job_id = r.job_id)"
                        + " and r.production_id in (select p.id from production p where p.status = 'PENDING'"
                        + " and p.parent_run_id is null and p.scheduled_at is not null and p.scheduled_at <= ?"
                        + " and not exists (select 1 from chain_link l where l.to_chain_id = p.chain_id))))"
                        + " and r.job_id in (select id from job where type = 'AGENT' and agent_id = ?"
                        + " and (r.status = 'PENDING' or priorite = 0))",
                new org.springframework.jdbc.core.BatchPreparedStatementSetter() {
                    @Override
                    public void setValues(java.sql.PreparedStatement ps, int i) throws java.sql.SQLException {
                        Object t = java.time.OffsetDateTime.ofInstant(now, java.time.ZoneOffset.UTC);
                        ps.setString(1, lancements.get(sous.get(i)));
                        ps.setLong(2, agent.getId());
                        ps.setObject(3, t);
                        ps.setObject(4, t);
                        ps.setLong(5, sous.get(i));
                        ps.setObject(6, t);
                        ps.setInt(7, enAttente.contains(sous.get(i)) ? 1 : 0);
                        ps.setObject(8, t);
                        ps.setLong(9, agent.getId());
                    }

                    @Override
                    public int getBatchSize() {
                        return sous.size();
                    }
                });
    }

    /**
     * Échec d'un run {@code AGENT} avant toute remise (payload illisible) : CAS {@code PENDING -> DONE_KO} avec ce
     * détail. Conditionné à {@code PENDING} : un run remis entre-temps (autre fil, autre réplique) n'est jamais touché.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean echecAvantRemise(Long runId, String details) {
        if (runRepository.cas(runId, RunStatus.PENDING, RunStatus.DONE_KO, null, clock.now()) != 1) {
            return false;
        }
        Run saved = runRepository.findById(runId).orElseThrow();
        saved.setDetails(truncate(details, 32 * 1024));
        runRepository.saveAndFlush(saved);
        libererJetons(runId);
        log.info("Run {} (production {}) -> DONE_KO avant remise", runId, saved.getProduction().getId());
        demanderAvancement(runId);
        metrics.runTermine(saved.getJob().getType().name(), RunStatus.DONE_KO.name());
        mesurerFin(runId, RunStatus.DONE_KO);
        alerts.runFailed(saved);
        return true;
    }

    /**
     * Réserve le renvoi du {@code LANCER} d'un run resté sans {@code RECU} (même {@code lancementId}) : avance
     * {@code remis_le} si le run est encore {@code RUNNING} sous ce lancement, sans accusé, et remis avant
     * {@code avant}. Vrai pour un seul appelant par fenêtre de renvoi (fils et répliques confondus).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean marquerRenvoi(Long runId, String lancementId, Instant avant) {
        if (gardeAgents != null) {
            return gardeAgents.marquerRenvoi(lancementId, avant);
        }
        return runRepository.marquerRenvoi(runId, lancementId, avant, clock.now()) == 1;
    }

    /**
     * Accusé de réception d'un lancement par l'agent ({@code RECU}, ou lancement cité dans les {@code enCours} de son
     * {@code BONJOUR}) : {@code recu_le = maintenant} par un UPDATE ciblé sur le {@code lancementId}, seulement si le run
     * est figé sur cet agent et n'a pas encore d'accusé. Vrai si l'accusé a été posé.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean marquerRecu(Long agentId, String lancementId) {
        if (gardeAgents != null) {
            return gardeAgents.marquerRecu(agentId, lancementId);
        }
        return runRepository.marquerRecu(lancementId, agentRepository.getReferenceById(agentId), clock.now()) == 1;
    }

    /**
     * Référence de sortie d'un run encore RUNNING (ex. Job k8s créé), par un UPDATE ciblé conditionné au
     * statut : aucune autre colonne n'est touchée, et une transition survenue depuis le CAS PENDING ->
     * RUNNING (abort, autre instance) n'est pas écrasée. Renvoie faux si le run n'est plus RUNNING.
     * REQUIRES_NEW comme les autres écritures du moteur (appelable depuis un rappel afterCommit).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean referencerSiRunning(Long runId, String outputRef) {
        if (gardeRedis != null) {
            return gardeRedis.referencer(runId, outputRef);
        }
        return runRepository.updateOutputRefIfRunning(runId, truncate(outputRef, 32768)) == 1;
    }

    /** * -> DONE_OK / DONE_KO (CAS avec l'état lu avant l'appel). */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markTerminal(Run run, RunStatus finalStatus, Integer exitCode, String outputRef, String details) {
        if (gardeRedis != null) {
            gardeRedis.terminer(run == null ? null : run.getId(), null, finalStatus, exitCode, details);
            return;
        }
        Optional<Run> freshOpt = runRepository.findById(run.getId());
        if (freshOpt.isEmpty()) {
            return;
        }
        Run fresh = freshOpt.get();
        if (fresh.getStatus() == RunStatus.ABORTED) {
            log.info("Run {} déjà ABORTED par un opérateur, résultat exécuteur ignoré", run.getId());
            return;
        }
        Instant now = clock.now();
        RunStatus avant = fresh.getStatus();
        // lu avant le CAS, qui vide le contexte de persistance (clearAutomatically) : plus de relecture après (#147)
        Long jobId = fresh.getJob().getId();
        String type = fresh.getJob().getType().name();
        Long productionId = fresh.getProduction().getId();
        // une seule requête : transition + code de retour + sortie + détails (avant : CAS, relecture, sauvegarde complète)
        int rows = runRepository.cas(run.getId(), avant, finalStatus, fresh.getStartedAt(), now, exitCode,
                outputRef != null ? truncate(outputRef, 32768) : null, details != null ? truncate(details, 32 * 1024) : null);
        if (rows != 1) {
            log.warn("Run {} : transition {} -> {} perdue (état modifié entre-temps)", run.getId(), avant, finalStatus);
            return;
        }
        libererJetons(run.getId(), jobId);
        log.info("Run {} (production {}) -> {}", run.getId(), productionId, finalStatus);
        demanderAvancement(run.getId());
        metrics.runTermine(type, finalStatus.name());
        mesurerFin(run.getId(), finalStatus);
        if (finalStatus == RunStatus.DONE_KO) {
            // échec (rare) : relu pour l'alerte (chaîne, message), aiguillage et envoi après le commit ; ne lève jamais
            runRepository.findById(run.getId()).ifPresent(alerts::runFailed);
        }
    }

    /**
     * Succès d'un run à écrire dans un lot ({@link #terminerLot}) : résultat déjà masqué de ses secrets. {@code tentative}
     * non nulle : seule cette tentative est conclue (fin venue d'un fil d'exécution, #159) ; nulle : fin constatée par la
     * passe (poll), le run RUNNING est conclu.
     */
    public record FinDeRun(Run run, Integer exitCode, String outputRef, String details, Integer tentative) {
        public FinDeRun(Run run, Integer exitCode, String outputRef, String details) {
            this(run, exitCode, outputRef, details, null);
        }
    }

    private final java.util.concurrent.atomic.AtomicLong lotsDeFins = new java.util.concurrent.atomic.AtomicLong();

    /** Nombre de lots de fins écrits depuis le démarrage (diagnostic, tests). */
    public long lotsDeFins() {
        return lotsDeFins.get();
    }

    /**
     * Fins de runs par lot (#147) : passe en {@code DONE_OK} chaque run encore {@code RUNNING}, avec son résultat, en UNE
     * transaction (un seul commit, une seule attente du journal) au lieu d'une par run. Un run qui n'est plus RUNNING
     * (arrêt opérateur, réconciliation) est laissé tel quel. Puis, pour chaque run conclu, comme {@link #markTerminal} :
     * jetons rendus, avancement demandé, métriques. Fencing vérifié dans la transaction (écriture par lot du moteur).
     *
     * @return identifiants des runs effectivement conclus
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public java.util.Set<Long> terminerLot(List<FinDeRun> fins) {
        if (gardeRedis != null) {
            return gardeRedis.terminerLot(fins);
        }
        verifierFencing();
        // ordre de verrou commun (ids croissants) : deux lots de fins concurrents (fil fins-par-lot et passe) s'interbloquaient (#165)
        fins = finsEnOrdreDeVerrou(fins);
        // fins SIMULE seulement : rien d'externe, l'échéance est reconstatée si la fin est perdue
        commitAsynchroneSi(!fins.isEmpty() && fins.stream()
                .allMatch(f -> f.run().getJob() != null && f.run().getJob().getType() == com.homelab.app.domain.JobType.SIMULE));
        Instant now = clock.now();
        java.util.Set<Long> conclus = new java.util.LinkedHashSet<>();
        List<FinDeRun> faites = new java.util.ArrayList<>(fins.size());
        for (FinDeRun f : fins) {
            Run r = f.run();
            String sortie = f.outputRef() != null ? truncate(f.outputRef(), 32768) : null;
            String details = f.details() != null ? truncate(f.details(), 32 * 1024) : null;
            int rows = f.tentative() == null
                    ? runRepository.cas(r.getId(), RunStatus.RUNNING, RunStatus.DONE_OK, r.getStartedAt(), now, f.exitCode(),
                            sortie, details)
                    : runRepository.cas(r.getId(), RunStatus.RUNNING, RunStatus.DONE_OK, r.getStartedAt(), now, f.exitCode(),
                            sortie, details, f.tentative());
            if (rows == 1) {
                conclus.add(r.getId());
                faites.add(f);
            } else {
                log.info("Run {} n'est plus RUNNING : fin du lot ignorée", r.getId());
            }
        }
        for (FinDeRun f : faites) {
            Run r = f.run();
            libererJetons(r.getId(), r.getJob().getId());
            log.info("Run {} (production {}) -> DONE_OK (lot)", r.getId(), r.getProduction().getId());
            demanderAvancement(r.getId());
            metrics.runTermine(r.getJob().getType().name(), RunStatus.DONE_OK.name());
            mesurerFin(r.getId(), RunStatus.DONE_OK);
        }
        lotsDeFins.incrementAndGet();
        return conclus;
    }

    /**
     * Échec d'exécution (appelé depuis le thread de l'exécuteur).
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void handleFailure(Run run, Integer exitCode, String details) {
        if (gardeRedis != null) {
            gardeRedis.echouer(run == null ? null : run.getId(), null, exitCode, details);
            return;
        }
        echouer(run, exitCode, details, null);
    }

    /**
     * Comme {@link #handleFailure}, seulement si le run est encore RUNNING et lancé par {@code instanceId} : sert à la
     * vidange et à la réconciliation des runs d'une instance arrêtée, en concurrence possible avec la fin réelle de
     * l'exécution (une seule conclusion gagne : la suivante trouve un run qui n'est plus RUNNING). Faux si rien n'a été fait.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean echouerSiLanceePar(Long runId, String instanceId, Integer exitCode, String details) {
        Run run = runRepository.findById(runId).orElse(null);
        if (run == null || run.getStatus() != RunStatus.RUNNING || !instanceId.equals(run.getInstanceId())) {
            return false;
        }
        echouer(run, exitCode, details, RunStatus.RUNNING);
        return true;
    }

    /** Motif d'attente d'un run resté PENDING (UPDATE ciblé, seulement s'il est encore PENDING et si le motif change). */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void poserMotifAttente(Long runId, String motif) {
        runRepository.poserMotifAttente(runId, motif);
    }

    /**
     * Garde de lancement réel (#93), lue par le thread de l'exécuteur juste avant d'exécuter : la tentative en cours du
     * run s'il est toujours RUNNING et lancé par cette instance, sinon {@code null} (abort, réconciliation, vidange,
     * reprise par une autre instance pendant l'attente : RIEN ne doit être exécuté).
     */
    public Integer tentativeLancable(Long runId) {
        if (runId == null) {
            return null;
        }
        if (gardeRedis != null) {
            return gardeRedis.tentativeLancable(runId);
        }
        // lecture directe (pas d'entité en cache de session) : le statut vient d'être écrit par un autre thread. Trois colonnes
        // seulement (#147 : la relecture de l'entité chargeait run + étape + chaîne + environnement + job + production)
        List<Object[]> lignes = runRepository.gardeDeLancement(runId);
        if (lignes.isEmpty() || lignes.get(0)[0] != RunStatus.RUNNING) {
            return null;
        }
        String instanceDuRun = (String) lignes.get(0)[1];
        Integer tentative = (Integer) lignes.get(0)[2];
        String instance = instance();
        if (instance != null && instanceDuRun != null && !instance.equals(instanceDuRun)) {
            return null;
        }
        return tentative == null ? 0 : tentative;
    }

    /**
     * Fin d'une tentative précise (#93) : comme {@link #markTerminal}, seulement si le run est toujours RUNNING sur
     * cette tentative. Le résultat d'une tentative périmée (déclarée perdue puis relancée, ici ou ailleurs) est ignoré :
     * il ne doit jamais conclure la tentative suivante.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void markTerminalTentative(Run run, int tentative, RunStatus finalStatus, Integer exitCode, String outputRef,
                                      String details) {
        if (gardeRedis != null) {
            gardeRedis.terminer(run == null ? null : run.getId(), tentative, finalStatus, exitCode, details);
            return;
        }
        if (tentativePerimee(run.getId(), tentative)) {
            return;
        }
        markTerminal(run, finalStatus, exitCode, outputRef, details);
    }

    /** Échec d'une tentative précise (#93) : comme {@link #handleFailure}, ignoré si la tentative est périmée. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void handleFailureTentative(Run run, int tentative, Integer exitCode, String details) {
        if (gardeRedis != null) {
            gardeRedis.echouer(run == null ? null : run.getId(), tentative, exitCode, details);
            return;
        }
        if (tentativePerimee(run.getId(), tentative)) {
            return;
        }
        echouer(run, exitCode, details, RunStatus.RUNNING);
    }

    private boolean tentativePerimee(Long runId, int tentative) {
        Run fresh = runId == null ? null : runRepository.findById(runId).orElse(null);
        if (fresh == null || fresh.getStatus() != RunStatus.RUNNING
                || (fresh.getAttempt() == null ? 0 : fresh.getAttempt()) != tentative) {
            log.warn("Run {} : résultat de la tentative {} ignoré (run {} , tentative courante {})", runId, tentative,
                    fresh == null ? "absent" : fresh.getStatus(), fresh == null ? null : fresh.getAttempt());
            return true;
        }
        return false;
    }

    private void echouer(Run run, Integer exitCode, String details, RunStatus exige) {
        if (run == null || run.getId() == null) {
            return;
        }
        Optional<Run> freshOpt = runRepository.findById(run.getId());
        if (freshOpt.isEmpty()) {
            return;
        }
        Run fresh = freshOpt.get();
        if (exige != null && fresh.getStatus() != exige) {
            return;
        }
        if (fresh.getStatus() == RunStatus.ABORTED) {
            log.info("Run {} déjà ABORTED par un opérateur, retry annulé", run.getId());
            return;
        }
        Long delayMs = delaiDeRelanceMs(fresh);
        if (delayMs != null) {
            int rows = runRepository.cas(run.getId(), fresh.getStatus(), RunStatus.PENDING,
                    fresh.getStartedAt(), null);
            if (rows == 1) {
                Run saved = runRepository.findById(run.getId()).orElseThrow();
                saved.setNextAttemptAt(clock.now().plusMillis(delayMs));
                saved.setExitCode(exitCode);
                if (details != null) {
                    saved.setDetails(truncate(details, 32 * 1024));
                }
                runRepository.saveAndFlush(saved);
                libererJetons(run.getId()); // retour en PENDING (délai de relance) : les jetons sont rendus, réacquis à la relance
                log.warn("Run {} en échec, tentative suivante dans {} s ({})",
                        run.getId(), delayMs / 1000, tentatives(fresh));
                // réveil : l'avancement relit la production et programme la relance à l'échéance (#148) ; sans lui, la
                // relance attendait le filet (secondes à minutes sous charge)
                demanderAvancement(run.getId());
                return;
            }
        }
        markTerminal(fresh, RunStatus.DONE_KO, exitCode, fresh.getOutputRef(), details);
        Integer essais = fresh.getJob() == null ? null : fresh.getJob().getRetryCount();
        if (journal != null && essais != null && essais > 0 && runRepository.statutDe(run.getId()) == RunStatus.DONE_KO) {
            journal.abandon(fresh.getProduction().getChain().getId(), fresh.getProduction().getId(), run.getId(), essais + 1);
        }
    }

    /**
     * Délai avant la tentative suivante si le job en permet encore une ({@code retryCount}, {@code retryDelaySeconds},
     * 60 s par défaut), sinon {@code null}.
     */
    private static Long delaiDeRelanceMs(Run fresh) {
        Job job = fresh.getJob();
        int retries = job.getRetryCount() != null ? job.getRetryCount() : 0;
        int attempt = fresh.getAttempt() != null ? fresh.getAttempt() : 0;
        if (attempt >= 1 + retries) {
            return null;
        }
        return (job.getRetryDelaySeconds() != null ? job.getRetryDelaySeconds() : 60) * 1000L;
    }

    private static String tentatives(Run fresh) {
        Job job = fresh.getJob();
        return (fresh.getAttempt() != null ? fresh.getAttempt() : 0) + "/"
                + (1 + (job.getRetryCount() != null ? job.getRetryCount() : 0));
    }

    // ------------------------------------------------------------------ résultats d'un agent (spec §7, §7.3, §7.4)

    /**
     * Résultat d'un agent : CAS {@code RUNNING → statut} ({@code DONE_OK} ou {@code DONE_KO}) conditionné au statut ET
     * au {@code lancementId} (variante de {@link #markTerminal} avec l'heure de fin). Un {@code FINI} rejoué, celui
     * d'une tentative précédente, ou un run arrêté entre-temps ne changent rien. {@code ended_at = finCorrigee} (heure de
     * fin remontée par l'agent, ramenée à l'heure du serveur). Puis, comme {@link #markTerminal} : avancement après
     * commit, métrique, alerte d'échec.
     *
     * @return vrai si ce résultat a terminé le run
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean terminerAgent(Long runId, String lancementId, RunStatus statut, Integer code, String details,
                                 Instant finCorrigee) {
        if (statut != RunStatus.DONE_OK && statut != RunStatus.DONE_KO) {
            throw new RequeteInvalide("statut final attendu (DONE_OK ou DONE_KO) : " + statut);
        }
        if (gardeAgents != null) {
            return gardeAgents.terminerAgent(lancementId, statut, code, details, finCorrigee);
        }
        return terminerAgentIci(runId, lancementId, statut, code, details, finCorrigee);
    }

    /**
     * Échec remonté par un agent (code ≠ 0 ou délai du job dépassé) : variante de {@link #handleFailure} avec l'heure de
     * fin, conditionnée au {@code lancementId}. Tant que le job permet une relance ({@code retryCount}) : CAS
     * {@code RUNNING → PENDING} avec prochain essai différé (l'ancien {@code lancement_id} reste sur le run jusqu'à la
     * remise suivante, qui le remplace) ; sinon {@code RUNNING → DONE_KO}. Un seul CAS dans les deux cas : deux
     * applications concurrentes du même échec ne font jamais « relance puis échec ».
     *
     * @return vrai si ce résultat a changé le run
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean echecAgent(Long runId, String lancementId, Integer code, String details, Instant finCorrigee) {
        if (gardeAgents != null) {
            return gardeAgents.echecAgent(lancementId, code, details, finCorrigee);
        }
        Optional<Run> lu = runRepository.findById(runId);
        if (lu.isEmpty() || lu.get().getStatus() != RunStatus.RUNNING
                || !lancementId.equals(lu.get().getLancementId())) {
            return false;
        }
        Run fresh = lu.get();
        Long delayMs = delaiDeRelanceMs(fresh);
        if (delayMs == null) {
            return terminerAgentIci(runId, lancementId, RunStatus.DONE_KO, code, details, finCorrigee);
        }
        String tentatives = tentatives(fresh);
        if (runRepository.terminerAgent(runId, lancementId, RunStatus.PENDING, code, truncate(details, 32 * 1024),
                null, clock.now().plusMillis(delayMs)) != 1) {
            return false;
        }
        libererJetons(runId);
        log.warn("Run {} en échec sur l'agent, tentative suivante dans {} s ({})", runId, delayMs / 1000, tentatives);
        return true;
    }

    /** CAS terminal d'un résultat d'agent, dans la transaction de l'appelant. */
    private boolean terminerAgentIci(Long runId, String lancementId, RunStatus statut, Integer code, String details,
                                     Instant finCorrigee) {
        if (runRepository.terminerAgent(runId, lancementId, statut, code, truncate(details, 32 * 1024), finCorrigee,
                null) != 1) {
            return false;
        }
        Run saved = runRepository.findById(runId).orElseThrow();
        libererJetons(runId);
        log.info("Run {} (production {}) -> {} (résultat de l'agent)", runId, saved.getProduction().getId(), statut);
        demanderAvancement(runId);
        metrics.runTermine(saved.getJob().getType().name(), statut.name());
        mesurerFin(runId, statut);
        if (statut == RunStatus.DONE_KO) {
            alerts.runFailed(saved);
        }
        return true;
    }

    /**
     * {@code DEMARRE} d'un agent : {@code started_at = debutCorrige} et {@code output_ref = "pid:" + pid} (inchangée si
     * le PID est inconnu), par un UPDATE ciblé seulement si le run est {@code RUNNING} sous ce lancement. Aucun
     * changement de statut. Vrai si le run a été mis à jour.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean demarrageAgent(String lancementId, Instant debutCorrige, String pid) {
        if (gardeAgents != null) {
            return gardeAgents.demarrageAgent(lancementId, debutCorrige, pid);
        }
        return runRepository.demarrageAgent(lancementId, debutCorrige, pid == null ? null : "pid:" + pid) == 1;
    }

    /** Transition CAS générique sur un run (WAITING->PENDING, WAITING->SKIPPED, etc.). */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean casRun(Long runId, RunStatus expected, RunStatus target) {
        Instant endedAt = (target == RunStatus.SKIPPED || target == RunStatus.ABORTED) ? clock.now() : null;
        int rows = runRepository.cas(runId, expected, target, null, endedAt);
        if (rows == 1 && (target == RunStatus.SKIPPED || target == RunStatus.ABORTED || target == RunStatus.DONE_OK
                || target == RunStatus.DONE_KO)) {
            libererJetons(runId);
        }
        if (rows == 1 && (target == RunStatus.SKIPPED || target == RunStatus.ABORTED || target == RunStatus.DONE_OK
                || target == RunStatus.DONE_KO)) {
            demanderAvancement(runId);
        }
        return rows == 1;
    }

    /** Rend les jetons de ressources d'un run dont le statut a été modifié à la main (transaction propre, comme une sortie de RUNNING). */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public void libererJetonsDuRun(Long runId) {
        libererJetons(runId);
    }

    /** Annonce qu'un run a changé d'état ; livrée après le commit de cette transaction, ne lève jamais d'exception. */
    private void demanderAvancement(Long runId) {
        if (evenements != null) {
            try {
                evenements.publishEvent(new com.homelab.app.scheduler.AvancementDemande(runId));
            } catch (RuntimeException e) {
                log.warn("Publication de la demande d'avancement impossible (le tick prendra le relais)", e);
            }
        }
    }

    /** Statuts d'un run non terminé : leur présence interdit la fin de la production. */
    static final List<RunStatus> RUNS_ACTIFS =
            List.of(RunStatus.WAITING, RunStatus.PENDING, RunStatus.RUNNING, RunStatus.HELD);

    /**
     * Transition CAS sur une production (PENDING->RUNNING, RUNNING->DONE_OK/DONE_KO).
     * <p>
     * Vers un statut terminal, le CAS n'aboutit que si aucun run de la production n'est encore
     * WAITING / PENDING / RUNNING / HELD ({@link ProductionRepository#casTerminal}). La ligne de
     * production est d'abord verrouillée (FOR UPDATE, le même verrou que la reprise et le forçage) :
     * l'UPDATE conditionnel est ensuite une nouvelle instruction, dont l'instantané (READ COMMITTED)
     * voit les runs remis en WAITING par une action opérateur commitée pendant l'attente du verrou.
     */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public int casProduction(Long prodId, ProductionStatus expected, ProductionStatus target,
                             Instant startedAt, Instant endedAt) {
        if (target == ProductionStatus.DONE_OK || target == ProductionStatus.DONE_KO
                || target == ProductionStatus.ABORTED || target == ProductionStatus.SKIPPED) {
            if (productionRepository.findByIdForUpdate(prodId).isEmpty()) {
                return 0;
            }
            return productionRepository.casTerminal(prodId, expected, target, startedAt, endedAt, RUNS_ACTIFS);
        }
        return productionRepository.cas(prodId, expected, target, startedAt, endedAt);
    }

    /** Met la production en erreur (job ERREUR_APPLICATION), en transaction propre ; le premier message est conservé. */
    @Transactional(propagation = Propagation.REQUIRES_NEW)
    public boolean marquerProductionEnErreur(Long prodId, String message) {
        return productionRepository.marquerEnErreur(prodId, message) == 1;
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) {
            return s;
        }
        return s.substring(0, max) + "... [tronqué]";
    }
}
