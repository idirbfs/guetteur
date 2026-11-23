package com.homelab.app.execution.archive;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.ProductionArchivable;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.runs.CumulRuns;
import com.homelab.app.scheduler.LeaseService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;

import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Écriture de l'archive dans postgres (H2 ici, mode postgres : le composant est construit à la main). */
@SpringBootTest
class ArchiveEcritureTest {

    @Autowired FixturesArchive fixtures;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager tm;
    @Autowired CumulRuns cumul;
    @Autowired ProductionRepository productions;
    @Autowired RunRepository runs;
    @Autowired LeaseService lease;

    private EcritureArchive ecriture;
    private final Instant debut = Instant.now().minus(1, ChronoUnit.HOURS).truncatedTo(ChronoUnit.MINUTES);
    /** Fin d'un run sauté (jamais démarré) : fixée une fois, à la microseconde (précision de la base). */
    private final Instant finSaut = Instant.now().minusSeconds(30).truncatedTo(ChronoUnit.MICROS);

    @BeforeEach
    void init() {
        ecriture = new EcritureArchive(jdbc, tm, cumul);
        jdbc.update("delete from scheduler_lease");
        assertThat(lease.acquireEngineTick(60_000)).isTrue();
        // filigranes dans le passé : les runs fabriqués sont toujours au-delà, quel que soit l'ordre des tests
        jdbc.update("delete from run_stat_filigrane");
        for (String m : new String[]{"fins", "demarres"}) {
            jdbc.update("insert into run_stat_filigrane (mesure, valeur, dernier_id) values (?, ?, 0)", m,
                    Timestamp.from(Instant.now().minus(1, ChronoUnit.DAYS)));
        }
    }

    /** Spécification d'un run : statut, durée (ms), tentative, retard (ms ou null). */
    private record Spec(RunStatus statut, long dureeMs, int tentative, Long retardMs) {
    }

    private static final List<Spec> SPECS = List.of(
            new Spec(RunStatus.DONE_OK, 300, 1, 40L), new Spec(RunStatus.DONE_OK, 4_000, 2, 1_500L),
            new Spec(RunStatus.DONE_KO, 70_000, 3, null), new Spec(RunStatus.SKIPPED, 0, 0, null));

    private ProductionArchivable archivable(FixturesArchive.Contexte c, List<Spec> specs, int occurrence) {
        long p = FixturesArchive.id();
        List<ProductionArchivable.RunArchivable> liste = new ArrayList<>();
        for (Spec s : specs) {
            boolean demarre = s.statut() != RunStatus.SKIPPED;
            EtatRun r = new EtatRun(FixturesArchive.id(), p, c.etape().getId(), c.job().getId(), JobType.SHELL, s.statut(),
                    s.tentative(), demarre ? debut : null, demarre ? debut.plusMillis(s.dureeMs()) : finSaut,
                    demarre ? "pod-a" : null, demarre ? 0 : null, null, false, "détail");
            Map<String, String> champs = new java.util.HashMap<>();
            champs.put("sortie", "pod-x");
            if (s.retardMs() != null) {
                champs.put("retardMs", String.valueOf(s.retardMs()));
            }
            liste.add(new ProductionArchivable.RunArchivable(r, champs));
        }
        EtatProduction prod = new EtatProduction(p, c.chaine().getId(), LocalDate.of(2041, 3, 1), occurrence,
                ProductionStatus.DONE_KO, 1, null);
        return new ProductionArchivable(prod, Map.of("enErreur", "1", "messageErreur", "boum"), liste);
    }

    @Test
    void productionArchiveeLisibleDansPostgres() {
        var c = fixtures.contexte("ARC");
        ProductionArchivable a = archivable(c, SPECS, 0);
        assertThat(ecriture.archiverUne(a)).isEqualTo(EcritureArchive.Issue.ARCHIVEE);

        Production p = productions.findById(a.production().id()).orElseThrow();
        assertThat(p.getChain().getId()).isEqualTo(c.chaine().getId());
        assertThat(p.getDateProduction()).isEqualTo(LocalDate.of(2041, 3, 1));
        assertThat(p.getStatus()).isEqualTo(ProductionStatus.DONE_KO);
        assertThat(p.isEnErreur()).isTrue();
        assertThat(p.getMessageErreur()).isEqualTo("boum");
        assertThat(p.getStartedAt()).isEqualTo(debut);
        assertThat(p.getEndedAt()).isEqualTo(finSaut); // plus grande fin de run, le champ fin n'étant pas posé

        Run r = runs.findById(a.runs().get(1).run().id()).orElseThrow();
        assertThat(r.getStatus()).isEqualTo(RunStatus.DONE_OK);
        assertThat(r.getAttempt()).isEqualTo(2);
        assertThat(r.getStartedAt()).isEqualTo(debut);
        assertThat(r.getEndedAt()).isEqualTo(debut.plusMillis(4_000));
        assertThat(r.getExitCode()).isZero();
        assertThat(r.getOutputRef()).isEqualTo("pod-x");
        assertThat(r.getDetails()).isEqualTo("détail");
        assertThat(r.getInstanceId()).isEqualTo("pod-a");
        assertThat(r.getRetardMs()).isEqualTo(1_500L);
        assertThat(r.getFinEnregistreeLe()).isEqualTo(debut.plusMillis(4_000));
        assertThat(r.getChainStep().getId()).isEqualTo(c.etape().getId());
        assertThat(jdbc.queryForObject("select count(*) from run where production_id = ?", Integer.class,
                a.production().id())).isEqualTo(4);
    }

    private long nbStat(String table, long chaineId, String statut) {
        Long n = jdbc.queryForObject("select coalesce(sum(nb), 0) from " + table + " where chain_id = ? and statut = ?",
                Long.class, chaineId, statut);
        return n == null ? 0 : n;
    }

    @Test
    void archivageIdempotent() {
        var c = fixtures.contexte("ARC");
        ProductionArchivable a = archivable(c, SPECS, 0);
        assertThat(ecriture.archiverUne(a)).isEqualTo(EcritureArchive.Issue.ARCHIVEE);
        assertThat(ecriture.archiverUne(a)).isEqualTo(EcritureArchive.Issue.DEJA_ARCHIVEE);
        assertThat(ecriture.archiverLot(List.of(a)).get(a.production().id())).isEqualTo(EcritureArchive.Issue.DEJA_ARCHIVEE);

        assertThat(jdbc.queryForObject("select count(*) from production where chain_id = ?", Integer.class,
                c.chaine().getId())).isEqualTo(1);
        assertThat(jdbc.queryForObject("select count(*) from run where production_id = ?", Integer.class,
                a.production().id())).isEqualTo(4);
        for (String table : new String[]{"run_stat_minute", "run_stat_heure", "run_stat_jour"}) {
            assertThat(nbStat(table, c.chaine().getId(), "DONE_OK")).as(table).isEqualTo(2);
            assertThat(nbStat(table, c.chaine().getId(), "DONE_KO")).as(table).isEqualTo(1);
            assertThat(nbStat(table, c.chaine().getId(), "SKIPPED")).as(table).isEqualTo(1);
        }
        assertThat(nbStat("run_stat_minute", c.chaine().getId(), "DEMARRE")).isEqualTo(3);
    }

    @Test
    void lotDeProductionsEcritEnUneTransaction() {
        var c = fixtures.contexte("ARC");
        ProductionArchivable a = archivable(c, SPECS, 0);
        ProductionArchivable b = archivable(c, SPECS, 1);
        var issues = ecriture.archiverLot(List.of(a, b));
        assertThat(issues.values()).containsOnly(EcritureArchive.Issue.ARCHIVEE);
        assertThat(jdbc.queryForObject("select count(*) from run where production_id in (?, ?)", Integer.class,
                a.production().id(), b.production().id())).isEqualTo(8);
        assertThat(nbStat("run_stat_jour", c.chaine().getId(), "DONE_OK")).isEqualTo(4);
    }

    /** Les cumuls de l'archive sont ceux que le mode postgres produit pour les mêmes runs. */
    @Test
    void cumulsIdentiquesAuModePostgres() {
        var pg = fixtures.contexte("ARC");
        var arch = fixtures.contexte("ARC");
        // chemin postgres : runs écrits dans la table, cumulés par le parcours habituel
        long p = FixturesArchive.id();
        jdbc.update("insert into production (id, chain_id, date_production, occurrence, status) values (?, ?, ?, 0, 'DONE_KO')",
                p, pg.chaine().getId(), java.sql.Date.valueOf(LocalDate.of(2041, 3, 2)));
        Instant ilYA = finSaut;
        for (Spec s : SPECS) {
            boolean demarre = s.statut() != RunStatus.SKIPPED;
            Instant fin = demarre ? debut.plusMillis(s.dureeMs()) : ilYA;
            jdbc.update("insert into run (id, production_id, chain_step_id, job_id, status, attempt, started_at, ended_at,"
                            + " fin_enregistree_le, retard_ms, instance_id) values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)",
                    FixturesArchive.id(), p, pg.etape().getId(), pg.job().getId(), s.statut().name(), s.tentative(),
                    demarre ? Timestamp.from(debut) : null, Timestamp.from(fin), Timestamp.from(fin), s.retardMs(),
                    demarre ? "pod-a" : null);
        }
        cumul.passer();
        // chemin archive
        assertThat(ecriture.archiverUne(archivable(arch, SPECS, 0))).isEqualTo(EcritureArchive.Issue.ARCHIVEE);

        for (String table : new String[]{"run_stat_minute", "run_stat_heure", "run_stat_jour"}) {
            assertThat(lignes(table, arch.chaine().getId())).as(table).isNotEmpty()
                    .isEqualTo(lignes(table, pg.chaine().getId()));
        }
    }

    /** Lignes de cumul d'une chaîne, sans les identifiants de chaîne et de job (propres à chaque fixture). */
    private List<Map<String, Object>> lignes(String table, long chaineId) {
        List<Map<String, Object>> l = jdbc.queryForList("select * from " + table + " where chain_id = ? order by tranche, statut",
                chaineId);
        l.forEach(m -> {
            m.remove("CHAIN_ID");
            m.remove("JOB_ID");
        });
        return l;
    }

    @Test
    void chaineDisparueEstSignalee() {
        var c = fixtures.contexte("ARC");
        ProductionArchivable a = archivable(c, SPECS, 0);
        EtatProduction sansChaine = new EtatProduction(a.production().id(), 987_654_321L, a.production().date(), 0,
                ProductionStatus.DONE_OK, 1, null);
        assertThat(ecriture.archiverUne(new ProductionArchivable(sansChaine, Map.of(), a.runs())))
                .isEqualTo(EcritureArchive.Issue.CHAINE_DISPARUE);
        assertThat(jdbc.queryForObject("select count(*) from production where id = ?", Integer.class, a.production().id()))
                .isZero();
        assertThat(jdbc.queryForObject("select count(*) from run where production_id = ?", Integer.class,
                a.production().id())).isZero();
    }

    @Test
    void referencesAbsentesRepliEnNull() {
        var c = fixtures.contexte("ARC");
        ProductionArchivable a = archivable(c, List.of(SPECS.get(0)), 0);
        ProductionArchivable.RunArchivable r = a.runs().get(0);
        Map<String, String> champs = new java.util.HashMap<>(r.champs());
        champs.put("agent", "987654321"); // agent inconnu : clé étrangère violée
        ProductionArchivable avecAgent = new ProductionArchivable(a.production(), a.champs(),
                List.of(new ProductionArchivable.RunArchivable(r.run(), champs)));
        assertThat(ecriture.archiverUne(avecAgent)).isEqualTo(EcritureArchive.Issue.ARCHIVEE);
        assertThat(jdbc.queryForObject("select agent_id from run where id = ?", Long.class, r.run().id())).isNull();
        assertThat(jdbc.queryForObject("select count(*) from run where id = ?", Integer.class, r.run().id())).isEqualTo(1);
    }
}
