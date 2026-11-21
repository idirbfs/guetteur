package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobRessource;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Ressource;
import com.homelab.app.domain.RessourceType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.JobRessourceRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RessourceJetonRepository;
import com.homelab.app.repository.RessourceRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.run.RessourceService;
import com.homelab.app.scheduler.run.RunScheduler;
import com.homelab.app.scheduler.run.RunStateService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.time.Instant;
import java.time.LocalDate;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Ressources (mutex / quotas) et priorités dans le moteur : acquisition tout ou rien, motif d'attente, libération, TTL. */
@SpringBootTest
class RessourceMoteurTest {

    @Autowired RunScheduler runScheduler;
    @Autowired RessourceService ressourceService;
    @Autowired RunStateService runState;
    @Autowired RunRepository runRepository;
    @Autowired JobRepository jobRepository;
    @Autowired com.homelab.app.repository.EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RessourceRepository ressourceRepository;
    @Autowired JobRessourceRepository jobRessourceRepository;
    @Autowired RessourceJetonRepository jetonRepository;
    @Autowired JdbcTemplate jdbc;
    @Autowired org.springframework.transaction.support.TransactionTemplate tx;

    private static final AtomicInteger SEQ = new AtomicInteger();

    // ---- acquisition ----

    @Test
    void unMutexNEstPrisQueParUnRun() {
        Scene s = scene();
        Ressource m = ressource(s, RessourceType.MUTEX, 1);
        Run a = runPending(s, job(s, "a", "true", 0, lien(m, 1)));
        Run b = runPending(s, job(s, "b", "true", 0, lien(m, 1)));

        assertThat(ressourceService.acquerir(a).ok()).isTrue();
        RessourceService.Acquisition refus = ressourceService.acquerir(b);

        assertThat(refus.ok()).isFalse();
        assertThat(refus.motif()).startsWith("en attente de la ressource " + m.getName());
        assertThat(motif(b)).isEqualTo(refus.motif());
        assertThat(jetonRepository.utilise(m.getId())).isEqualTo(1);

        ressourceService.liberer(a.getId());
        assertThat(ressourceService.acquerir(b).ok()).isTrue();
        assertThat(motif(b)).as("le motif est effacé à l'acquisition").isNull();
    }

    @Test
    void uneAcquisitionRejoueeEstIdempotente() {
        Scene s = scene();
        Ressource q = ressource(s, RessourceType.QUOTA, 2);
        Run a = runPending(s, job(s, "a", "true", 0, lien(q, 2)));

        assertThat(ressourceService.acquerir(a).ok()).isTrue();
        assertThat(ressourceService.acquerir(a).ok()).as("rejeu après un crash : rien n'est repris").isTrue();
        assertThat(jetonRepository.utilise(q.getId())).isEqualTo(2);
    }

    @Test
    void unQuotaAdmetNRunsEtLeSuivantAttend() {
        Scene s = scene();
        Ressource q = ressource(s, RessourceType.QUOTA, 3);
        Run[] runs = new Run[4];
        for (int i = 0; i < 4; i++) {
            runs[i] = runPending(s, job(s, "j" + i, "true", 0, lien(q, 1)));
        }
        for (int i = 0; i < 3; i++) {
            assertThat(ressourceService.acquerir(runs[i]).ok()).isTrue();
        }
        assertThat(ressourceService.acquerir(runs[3]).ok()).isFalse();
        assertThat(jetonRepository.utilise(q.getId())).isEqualTo(3);
    }

    @Test
    void toutOuRienEtAucunJetonPrisSurUneRessourceLibre() {
        Scene s = scene();
        Ressource libre = ressource(s, RessourceType.MUTEX, 1);
        Ressource prise = ressource(s, RessourceType.MUTEX, 1);
        Run detenteur = runPending(s, job(s, "d", "true", 0, lien(prise, 1)));
        assertThat(ressourceService.acquerir(detenteur).ok()).isTrue();

        Run deux = runPending(s, job(s, "deux", "true", 0, lien(libre, 1), lien(prise, 1)));
        assertThat(ressourceService.acquerir(deux).ok()).isFalse();

        assertThat(jetonRepository.utilise(libre.getId())).as("rien n'est pris sur la ressource libre").isZero();
        assertThat(motif(deux)).contains(prise.getName());
    }

    // ---- libération ----

    @Test
    void lesJetonsSontRendusALaFinDuRunPeuImporteLeStatutFinal() {
        Scene s = scene();
        Ressource q = ressource(s, RessourceType.QUOTA, 10);
        for (RunStatus fin : new RunStatus[]{RunStatus.DONE_OK, RunStatus.DONE_KO, RunStatus.SKIPPED, RunStatus.ABORTED}) {
            Run r = runPending(s, job(s, "f" + fin, "true", 0, lien(q, 1)));
            assertThat(ressourceService.acquerir(r).ok()).isTrue();
            assertThat(jetonRepository.existsByRunId(r.getId())).isTrue();
            if (fin == RunStatus.DONE_OK || fin == RunStatus.DONE_KO) {
                casDirect(r.getId(), RunStatus.PENDING, RunStatus.RUNNING, Instant.now(), null);
                runState.markTerminal(r, fin, 0, null, "fin");
            } else {
                runState.casRun(r.getId(), RunStatus.PENDING, fin);
            }
            assertThat(jetonRepository.existsByRunId(r.getId())).as("jetons rendus pour " + fin).isFalse();
        }
    }

    @Test
    void unJobSansRessourceNeLibereRienEtLeBalayageRattrapeUnLienRecent() {
        // #147 : un job sans ressource ne fait plus de DELETE à chaque fin de run (liste des consommateurs mise à jour
        // à chaque balayage et à chaque acquisition). Un jeton qu'aurait un tel job est rendu par le balayage suivant.
        Scene s = scene();
        Ressource m = ressource(s, RessourceType.MUTEX, 1);
        Job sans = job(s, "sans", "true", 0);
        ressourceService.balayer(); // liste à jour : « sans » n'y est pas
        Run r = runPending(s, sans);
        jdbc.update("insert into ressource_jeton (run_id, ressource_id, quantite, acquis_le) values (?, ?, 1, ?)",
                r.getId(), m.getId(), java.sql.Timestamp.from(Instant.now()));
        casDirect(r.getId(), RunStatus.PENDING, RunStatus.RUNNING, Instant.now(), null);

        runState.markTerminal(r, RunStatus.DONE_OK, 0, null, "fin");
        assertThat(jetonRepository.existsByRunId(r.getId())).as("job non consommateur : pas de libération à la fin").isTrue();

        ressourceService.balayer();
        assertThat(jetonRepository.existsByRunId(r.getId())).as("rendu par le balayage (run terminé)").isFalse();
    }

    @Test
    void unJobLieApresLeBalayageRendSesJetonsDesSaFin() {
        Scene s = scene();
        ressourceService.balayer(); // liste figée avant la création du lien
        Ressource q = ressource(s, RessourceType.QUOTA, 2);
        Run r = runPending(s, job(s, "recent", "true", 0, lien(q, 1)));
        assertThat(ressourceService.acquerir(r).ok()).isTrue(); // l'acquisition ajoute le job à la liste
        casDirect(r.getId(), RunStatus.PENDING, RunStatus.RUNNING, Instant.now(), null);

        runState.markTerminal(r, RunStatus.DONE_OK, 0, null, "fin");

        assertThat(jetonRepository.existsByRunId(r.getId())).as("rendu à la fin, sans attendre le balayage").isFalse();
    }

    @Test
    void leBalayageLiberePourUnRunAbandonneParUnCheminSansHook() {
        Scene s = scene();
        Ressource m = ressource(s, RessourceType.MUTEX, 1);
        Run r = runPending(s, job(s, "a", "true", 0, lien(m, 1)));
        ressourceService.acquerir(r);
        // abandon par l'ancien chemin direct (action opérateur) : aucun appel à liberer
        casDirect(r.getId(), RunStatus.PENDING, RunStatus.ABORTED, null, Instant.now());
        assertThat(jetonRepository.existsByRunId(r.getId())).isTrue();

        assertThat(ressourceService.balayer()).isGreaterThanOrEqualTo(1);

        assertThat(jetonRepository.existsByRunId(r.getId())).isFalse();
    }

    @Test
    void leTtlLibereUneReservationPerimeeMaisJamaisUnRunEnCours() {
        Scene s = scene();
        Ressource m = ressource(s, RessourceType.MUTEX, 1);
        m.setTtlSecondes(5);
        ressourceRepository.save(m);
        Run reserve = runPending(s, job(s, "reserve", "true", 0, lien(m, 1)));
        ressourceService.acquerir(reserve);
        jdbc.update("update ressource_jeton set acquis_le = ? where run_id = ?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(60)), reserve.getId());

        ressourceService.balayer();
        assertThat(jetonRepository.existsByRunId(reserve.getId())).as("réservation PENDING périmée").isFalse();

        Run enCours = runPending(s, job(s, "encours", "true", 0, lien(m, 1)));
        ressourceService.acquerir(enCours);
        casDirect(enCours.getId(), RunStatus.PENDING, RunStatus.RUNNING, Instant.now(), null);
        jdbc.update("update ressource_jeton set acquis_le = ? where run_id = ?",
                java.sql.Timestamp.from(Instant.now().minusSeconds(3600)), enCours.getId());

        ressourceService.balayer();
        assertThat(jetonRepository.existsByRunId(enCours.getId())).as("un run RUNNING garde son jeton").isTrue();

        // le run orphelin termine (réconciliation) : le balayage suivant libère
        casDirect(enCours.getId(), RunStatus.RUNNING, RunStatus.DONE_KO, null, Instant.now());
        ressourceService.balayer();
        assertThat(jetonRepository.existsByRunId(enCours.getId())).isFalse();
    }

    @Test
    void apresUnRedemarrageLesJetonsEnBaseSontRepris() {
        Scene s = scene();
        Ressource m = ressource(s, RessourceType.MUTEX, 1);
        Run avant = runPending(s, job(s, "avant", "true", 0, lien(m, 1)));
        ressourceService.acquerir(avant);
        casDirect(avant.getId(), RunStatus.PENDING, RunStatus.RUNNING, Instant.now(), null);
        // « redémarrage » : tout l'état est en base ; un autre run reste bloqué tant que le jeton est détenu
        Run apres = runPending(s, job(s, "apres", "true", 0, lien(m, 1)));
        runScheduler.advance();
        assertThat(statut(apres)).isEqualTo(RunStatus.PENDING);
        assertThat(motif(apres)).contains(m.getName());
        assertThat(jetonRepository.existsByRunId(avant.getId())).isTrue();
    }

    // ---- moteur de bout en bout ----

    @Test
    void leMoteurLanceUnSeulRunParMutexPuisLeSuivantQuandIlEstLibre() throws Exception {
        Scene s = scene();
        Ressource m = ressource(s, RessourceType.MUTEX, 1);
        Run a = runPending(s, job(s, "a", "sleep 2", 0, lien(m, 1)));
        Run b = runPending(s, job(s, "b", "true", 0, lien(m, 1)));

        runScheduler.advance();

        assertThat(statut(a)).isEqualTo(RunStatus.RUNNING);
        assertThat(statut(b)).as("le second reste PENDING, avec son motif").isEqualTo(RunStatus.PENDING);
        assertThat(motif(b)).startsWith("en attente de la ressource " + m.getName());

        attendre(a, RunStatus.DONE_OK);
        runScheduler.advance();
        attendre(b, RunStatus.DONE_OK);
        assertThat(motif(b)).isNull();
        assertThat(jetonRepository.utilise(m.getId())).isZero();
    }

    @Test
    void sansRessourceLeMoteurNeChangePas() throws Exception {
        Scene s = scene();
        Run a = runPending(s, job(s, "a", "true", 0));
        runScheduler.advance();
        attendre(a, RunStatus.DONE_OK);
    }

    // ---- priorités ----

    @Test
    void laPrioriteDepartageLesRunsEnContentionAvantLAnciennete() throws Exception {
        Ressource m;
        Scene s1 = scene();
        m = ressource(s1, RessourceType.MUTEX, 1);
        Scene s2 = scene(); // production plus récente, job plus prioritaire
        Run ancien = runPending(s1, job(s1, "ancien", "sleep 1", 0, lien(m, 1)));
        Run prioritaire = runPending(s2, job(s2, "prio", "sleep 1", 10, lien(m, 1)));

        runScheduler.advance();

        assertThat(statut(prioritaire)).isEqualTo(RunStatus.RUNNING);
        assertThat(statut(ancien)).isEqualTo(RunStatus.PENDING);
        assertThat(motif(ancien)).contains(m.getName());
    }

    @Test
    void aPrioriteEgaleLAnciennetePrime() throws Exception {
        Scene s1 = scene();
        Ressource m = ressource(s1, RessourceType.MUTEX, 1);
        Scene s2 = scene();
        Run ancien = runPending(s1, job(s1, "ancien", "sleep 1", 5, lien(m, 1)));
        Run recent = runPending(s2, job(s2, "recent", "sleep 1", 5, lien(m, 1)));

        runScheduler.advance();

        assertThat(statut(ancien)).isEqualTo(RunStatus.RUNNING);
        assertThat(statut(recent)).isEqualTo(RunStatus.PENDING);
    }

    @Test
    void dansUneProductionLeRunLePlusPrioritairePrendLaRessource() {
        Scene s = scene();
        Ressource m = ressource(s, RessourceType.MUTEX, 1);
        Run petit = runPending(s, job(s, "petit", "sleep 1", 1, lien(m, 1)));
        Run grand = runPending(s, job(s, "grand", "sleep 1", 9, lien(m, 1)));

        runScheduler.advance();

        assertThat(statut(grand)).isEqualTo(RunStatus.RUNNING);
        assertThat(statut(petit)).isEqualTo(RunStatus.PENDING);
    }

    // ---- fabrique ----

    private record Scene(Environment app, Chain chain, Production prod) {
    }

    private Scene scene() {
        String code = "RES-" + SEQ.incrementAndGet() + "-" + System.nanoTime() % 100000;
        Environment app = new Environment();
        app.setCode(code);
        app = environmentRepository.save(app);
        Chain chain = new Chain();
        chain.setEnvironment(app);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        Production prod = new Production();
        prod.setChain(chain);
        prod.setDateProduction(LocalDate.now());
        prod.setStatus(ProductionStatus.RUNNING);
        prod.setStartedAt(Instant.now());
        prod = productionRepository.save(prod);
        return new Scene(app, chain, prod);
    }

    private Ressource ressource(Scene s, RessourceType type, int capacite) {
        Ressource r = new Ressource();
        r.setEnvironment(s.chain.getEnvironment());
        r.setName("res-" + SEQ.incrementAndGet() + "-" + System.nanoTime() % 100000);
        r.setType(type);
        r.setCapacite(capacite);
        return ressourceRepository.save(r);
    }

    private record Lien(Ressource ressource, int quantite) {
    }

    private static Lien lien(Ressource r, int quantite) {
        return new Lien(r, quantite);
    }

    private Job job(Scene s, String nom, String script, int priorite, Lien... liens) {
        Job j = new Job();
        j.setChainId(JobsDeTest.chaineDe(chainRepository, s.app));
        j.setName(nom + SEQ.incrementAndGet());
        j.setType(JobType.SHELL);
        j.setTaskPayload(script);
        j.setPriorite(priorite);
        j.setRetryCount(0);
        j = jobRepository.save(j);
        for (Lien l : liens) {
            jobRessourceRepository.save(new JobRessource(j.getId(), l.ressource.getId(), l.quantite));
        }
        return j;
    }

    private Run runPending(Scene s, Job job) {
        Run r = new Run();
        r.setProduction(s.prod);
        r.setJob(job);
        r.setStatus(RunStatus.PENDING);
        r.setAttempt(0);
        return runRepository.save(r);
    }

    /** CAS direct sur la table, SANS passer par RunStateService (donc sans libération des jetons) : chemins hérités, crash. */
    private void casDirect(Long id, RunStatus de, RunStatus vers, Instant debut, Instant fin) {
        tx.executeWithoutResult(t -> runRepository.cas(id, de, vers, debut, fin));
    }

    private RunStatus statut(Run r) {
        return runRepository.findById(r.getId()).orElseThrow().getStatus();
    }

    private String motif(Run r) {
        return runRepository.findById(r.getId()).orElseThrow().getMotifAttente();
    }

    private void attendre(Run r, RunStatus attendu) throws InterruptedException {
        for (int i = 0; i < 100 && statut(r) != attendu; i++) {
            Thread.sleep(100);
        }
        assertThat(statut(r)).isEqualTo(attendu);
    }
}
