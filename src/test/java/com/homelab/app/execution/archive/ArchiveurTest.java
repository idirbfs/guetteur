package com.homelab.app.execution.archive;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.memoire.MagasinMemoire;
import com.homelab.app.runs.CumulRuns;
import com.homelab.app.scheduler.SchedulerProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Archiveur sur un magasin (mémoire ici, Redis réel dans la sous-classe) et une base H2 en mode postgres : l'archiveur et
 * l'écriture sont construits à la main, le contexte ne contient aucun bean du mode redis.
 */
@SpringBootTest
class ArchiveurTest {

    @Autowired FixturesArchive fixtures;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager tm;
    @Autowired CumulRuns cumul;
    @Autowired SchedulerProperties proprietes;
    @Autowired ApplicationContext contexte;

    protected MagasinExecutions magasin;
    private EcritureArchive ecriture;
    private SimpleMeterRegistry registre;
    private final Instant debut = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MINUTES);

    /** Magasin de l'essai : mémoire par défaut ; la sous-classe Redis le remplace. */
    protected MagasinExecutions nouveauMagasin() {
        return new MagasinMemoire();
    }

    /** Change le statut d'une production du magasin (reprise par un opérateur, que les lots 5 et 12 écriront). */
    protected void poserStatut(long productionId, ProductionStatus statut) {
        ((MagasinMemoire) magasin).changerStatutDeTest(productionId, statut);
    }

    @BeforeEach
    void init() {
        magasin = nouveauMagasin();
        ecriture = new EcritureArchive(jdbc, tm, cumul);
        registre = new SimpleMeterRegistry();
    }

    private Archiveur archiveur(String instance) {
        return new Archiveur(magasin, ecriture, proprietes, registre, instance);
    }

    private static final java.util.concurrent.atomic.AtomicInteger JOURS = new java.util.concurrent.atomic.AtomicInteger();
    private final Map<Long, LocalDate> dates = new java.util.concurrent.ConcurrentHashMap<>();

    /** Production terminée (DONE_OK, deux runs DONE_OK) posée dans le magasin et demandée à l'archivage. */
    private long terminee(FixturesArchive.Contexte c, ProductionStatus statut, long jobId) {
        long p = FixturesArchive.id();
        List<EtatRun> runs = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            runs.add(new EtatRun(FixturesArchive.id(), p, c.etape().getId(), jobId, JobType.SHELL, RunStatus.DONE_OK, 1,
                    debut, debut.plusSeconds(2 + i), "pod-a", 0, null, false, null));
        }
        LocalDate date = LocalDate.of(2043, 5, 1).plusDays(JOURS.incrementAndGet());
        dates.put(p, date);
        magasin.creerProduction(new EtatProduction(p, c.chaine().getId(), date, 0, statut, 1, null), runs);
        magasin.demanderArchivage(p);
        return p;
    }

    private long nb(String sql, Object... args) {
        Long n = jdbc.queryForObject(sql, Long.class, args);
        return n == null ? 0 : n;
    }

    @Test
    void productionTermineeArchiveeEtPurgee() {
        var c = fixtures.contexte("ARCH");
        long p = terminee(c, ProductionStatus.DONE_OK, c.job().getId());

        assertThat(archiveur("pod-a").cycle()).isEqualTo(1);

        assertThat(nb("select count(*) from production where id = ?", p)).isEqualTo(1);
        assertThat(nb("select count(*) from run where production_id = ?", p)).isEqualTo(2);
        assertThat(nb("select coalesce(sum(nb), 0) from run_stat_jour where chain_id = ? and statut = 'DONE_OK'",
                c.chaine().getId())).isEqualTo(2);
        assertThat(magasin.production(p)).isEmpty();
        assertThat(magasin.runs(p)).isEmpty();
        assertThat(magasin.nombreProductionsActives(c.chaine().getId())).isZero();
        assertThat(magasin.archivesEnAttente()).isZero();
        // l'unicité reste gardée pendant la fenêtre de garde : un rejeu de création ne recrée pas la production
        assertThat(magasin.idProduction(c.chaine().getId(), dates.get(p), 0)).hasValue(p);
    }

    @Test
    void rejeuApresCrashEntreCommitEtPurgeSansDoublon() {
        var c = fixtures.contexte("ARCH");
        long p = terminee(c, ProductionStatus.DONE_OK, c.job().getId());
        // première passe : commit fait, mais le processus meurt avant la purge et l'accusé
        ecriture.archiverUne(magasin.lireArchivable(p).orElseThrow());
        long avant = nb("select coalesce(sum(nb), 0) from run_stat_jour where chain_id = ?", c.chaine().getId());

        assertThat(archiveur("pod-b").cycle()).isZero(); // déjà archivée : ni écriture ni recomptage

        assertThat(nb("select count(*) from production where chain_id = ?", c.chaine().getId())).isEqualTo(1);
        assertThat(nb("select count(*) from run where production_id = ?", p)).isEqualTo(2);
        assertThat(nb("select coalesce(sum(nb), 0) from run_stat_jour where chain_id = ?", c.chaine().getId())).isEqualTo(avant);
        assertThat(magasin.production(p)).isEmpty(); // purgée par le rejeu
        assertThat(magasin.archivesEnAttente()).isZero();
    }

    @Test
    void productionReouverteAvantArchivageNEstNiArchiveeNiPurgee() {
        var c = fixtures.contexte("ARCH");
        long p = terminee(c, ProductionStatus.DONE_KO, c.job().getId());
        poserStatut(p, ProductionStatus.RUNNING); // reprise par un opérateur

        assertThat(archiveur("pod-a").cycle()).isZero();

        assertThat(nb("select count(*) from production where id = ?", p)).isZero();
        assertThat(magasin.production(p)).isPresent();
        assertThat(magasin.runs(p)).hasSize(2);
        assertThat(magasin.archivesEnAttente()).isZero();
    }

    @Test
    void demandeSansProductionEstAcquittee() {
        magasin.demanderArchivage(FixturesArchive.id());
        assertThat(archiveur("pod-a").cycle()).isZero();
        assertThat(magasin.archivesEnAttente()).isZero();
    }

    @Test
    void demandeEnDoubleEstEcriteUneSeuleFois() {
        var c = fixtures.contexte("ARCH");
        long p = terminee(c, ProductionStatus.DONE_OK, c.job().getId());
        magasin.demanderArchivage(p);
        assertThat(archiveur("pod-a").cycle()).isEqualTo(1);
        assertThat(nb("select count(*) from run where production_id = ?", p)).isEqualTo(2);
        assertThat(magasin.archivesEnAttente()).isZero();
    }

    @Test
    void echecDUneProductionNeBloquePasLesAutres() {
        var c = fixtures.contexte("ARCH");
        long mauvaise = terminee(c, ProductionStatus.DONE_OK, 987_654_321L); // job inconnu : clé étrangère non repliable
        long bonne = terminee(c, ProductionStatus.DONE_OK, c.job().getId());

        assertThat(archiveur("pod-a").cycle()).isEqualTo(1);

        assertThat(nb("select count(*) from production where id = ?", bonne)).isEqualTo(1);
        assertThat(nb("select count(*) from production where id = ?", mauvaise)).isZero();
        assertThat(magasin.production(bonne)).isEmpty();
        assertThat(magasin.production(mauvaise)).isPresent(); // reste lisible dans le magasin
        assertThat(magasin.archivesEnAttente()).isEqualTo(1); // sa demande sera reprise
        assertThat(registre.get("scheduler_archive_echecs_total").counter().count()).isEqualTo(1.0);
    }

    @Test
    void metriquesArchive() {
        var c = fixtures.contexte("ARCH");
        terminee(c, ProductionStatus.DONE_OK, c.job().getId());
        terminee(c, ProductionStatus.DONE_OK, c.job().getId());
        Archiveur a = archiveur("pod-a");
        assertThat(registre.get("scheduler_archive_en_attente").gauge().value()).isEqualTo(2.0);
        a.cycle();
        assertThat(registre.get("scheduler_archive_productions_total").counter().count()).isEqualTo(2.0);
        assertThat(registre.get("scheduler_archive_runs_total").counter().count()).isEqualTo(4.0);
        assertThat(registre.get("scheduler_archive_en_attente").gauge().value()).isZero();
    }

    @Test
    void deuxArchiveursNeDoublentRien() throws Exception {
        var c = fixtures.contexte("ARCH");
        List<Long> ids = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            ids.add(terminee(c, ProductionStatus.DONE_OK, c.job().getId()));
        }
        ExecutorService pool = Executors.newFixedThreadPool(2);
        CountDownLatch depart = new CountDownLatch(1);
        List<java.util.concurrent.Future<Integer>> fs = new ArrayList<>();
        for (String instance : new String[]{"pod-a", "pod-b"}) {
            Archiveur a = archiveur(instance);
            fs.add(pool.submit(() -> {
                depart.await();
                int n = 0;
                for (int tour = 0; tour < 30; tour++) {
                    n += a.cycle();
                }
                return n;
            }));
        }
        depart.countDown();
        int total = 0;
        for (var f : fs) {
            total += f.get(60, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertThat(total).isEqualTo(24);
        assertThat(nb("select count(*) from production where chain_id = ?", c.chaine().getId())).isEqualTo(24);
        assertThat(nb("select count(*) from run r join production p on p.id = r.production_id where p.chain_id = ?",
                c.chaine().getId())).isEqualTo(48);
        assertThat(nb("select coalesce(sum(nb), 0) from run_stat_jour where chain_id = ? and statut = 'DONE_OK'",
                c.chaine().getId())).isEqualTo(48);
        ids.forEach(p -> assertThat(magasin.production(p)).isEmpty());
        assertThat(magasin.archivesEnAttente()).isZero();
    }

    @Test
    void aucunBeanDuModeRedisEnModePostgres() {
        assertThat(contexte.getBeanNamesForType(Archiveur.class)).isEmpty();
        assertThat(contexte.getBeanNamesForType(EcritureArchive.class)).isEmpty();
        assertThat(contexte.getBeanNamesForType(BoucleArchive.class)).isEmpty();
    }
}
