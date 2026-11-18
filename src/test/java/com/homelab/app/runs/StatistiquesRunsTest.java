package com.homelab.app.runs;

import com.homelab.app.domain.Agent;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.runs.StatistiquesVue.Point;
import com.homelab.app.scheduler.LeaseService;
import com.homelab.app.scheduler.run.RunStateService;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.web.AppAuth;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** Statistiques de la page Runs (spec §4.2) : choix de la table, séries, indicateurs, en cours, classements. */
@SpringBootTest
class StatistiquesRunsTest {

    @Autowired FixturesRuns fixtures;
    @Autowired CumulRuns cumul;
    @Autowired StatistiquesRuns statistiques;
    @Autowired ListeRuns liste;
    @Autowired RunStateService runState;
    @Autowired LeaseService lease;
    @Autowired JdbcTemplate jdbc;
    @Autowired AppAuth auth;
    @Autowired AgentRepository agents;

    private final Instant maintenant = Instant.now().truncatedTo(ChronoUnit.SECONDS);

    @BeforeEach
    void leader() {
        jdbc.update("delete from scheduler_lease");
        assertThat(lease.acquireEngineTick(60_000)).isTrue();
        // filigranes fixés dans le passé : les runs fabriqués sont toujours au-delà, quel que soit l'ordre des tests
        jdbc.update("delete from run_stat_filigrane");
        for (String m : new String[]{"fins", "demarres"}) {
            jdbc.update("insert into run_stat_filigrane (mesure, valeur, dernier_id) values (?, ?, 0)", m,
                    Timestamp.from(maintenant.minus(2, ChronoUnit.HOURS)));
        }
    }

    private AppAuth.Acces tout() {
        return auth.acces(TypeDroit.PRODUCTION, ActionDroit.READ);
    }

    /** Run terminé : démarré il y a 40 min, durée et retard donnés, fin enregistrée il y a 10 s. */
    private Run termine(FixturesRuns.Contexte c, RunStatus statut, long dureeMs, Long retardMs) {
        Run r = fixtures.run(c, RunStatus.RUNNING);
        assertThat(runState.casRun(r.getId(), RunStatus.RUNNING, statut)).isTrue();
        Instant debut = maintenant.minus(40, ChronoUnit.MINUTES);
        jdbc.update("update run set started_at = ?, ended_at = ?, fin_enregistree_le = ?, retard_ms = ? where id = ?",
                Timestamp.from(debut), Timestamp.from(debut.plusMillis(dureeMs)),
                Timestamp.from(maintenant.minusSeconds(10)), retardMs, r.getId());
        return r;
    }

    private FiltresRuns filtres(Duration periode, FixturesRuns.Contexte c, String... kv) {
        Map<String, String> p = new HashMap<>();
        p.put("du", maintenant.minus(periode).toString());
        p.put("au", maintenant.toString());
        if (c != null) {
            p.put("chaines", String.valueOf(c.chaine().getId()));
        }
        for (int i = 0; i < kv.length; i += 2) {
            p.put(kv[i], kv[i + 1]);
        }
        return FiltresRuns.depuis(p, maintenant);
    }

    private Agent agent(String prefixe) {
        Agent a = new Agent();
        a.setNom(prefixe + System.nanoTime());
        a.setJetonEmpreinte(UUID.randomUUID().toString().replace("-", "") + UUID.randomUUID().toString().replace("-", ""));
        return agents.save(a);
    }

    private void cumuler() {
        cumul.passer();
    }

    @Test
    void choisitLaTableSelonLAgeDeLaPeriodeAussi() {
        var c = fixtures.contexte("AGE", JobType.SHELL);
        for (var cas : List.of(Map.entry(Duration.ofDays(30), "JOUR"), Map.entry(Duration.ofDays(5), "HEURE"),
                Map.entry(Duration.ofHours(10), "MINUTE"))) {
            Instant du = maintenant.minus(cas.getKey());
            Instant tranche = du.atZone(java.time.ZoneId.of("Europe/Paris")).toLocalDate()
                    .atStartOfDay(java.time.ZoneId.of("Europe/Paris")).toInstant();
            jdbc.update("insert into run_stat_jour (tranche, chain_id, job_id, job_type, agent_id, instance_id, statut, nb)"
                    + " values (?, ?, ?, 'SHELL', 0, '', 'DONE_OK', 1)", Timestamp.from(tranche), c.chaine().getId(), c.job().getId());
            FiltresRuns f = FiltresRuns.depuis(Map.of("du", du.toString(), "au", du.plus(Duration.ofHours(1)).toString(),
                    "chaines", String.valueOf(c.chaine().getId())), maintenant);
            var vue = statistiques.calculer(f, tout());
            assertThat(vue.pas()).as(cas.getKey().toString()).isEqualTo(cas.getValue());
            if (cas.getValue().equals("JOUR")) {
                assertThat(vue.indicateurs().total()).isEqualTo(1);
            }
            jdbc.update("delete from run_stat_jour where chain_id = ?", c.chaine().getId());
        }
    }

    @Test
    void choisitLaTableSelonLaPeriode() {
        var c = fixtures.contexte("STA", JobType.SHELL);
        termine(c, RunStatus.DONE_OK, 500, 10L);
        cumuler();
        assertThat(statistiques.calculer(filtres(Duration.ofHours(6), c), tout()).pas()).isEqualTo("MINUTE");
        assertThat(statistiques.calculer(filtres(Duration.ofDays(3), c), tout()).pas()).isEqualTo("HEURE");
        assertThat(statistiques.calculer(filtres(Duration.ofDays(30), c), tout()).pas()).isEqualTo("JOUR");
        // le run est compté quelle que soit la table
        for (Duration d : List.of(Duration.ofHours(6), Duration.ofDays(3), Duration.ofDays(30))) {
            assertThat(statistiques.calculer(filtres(d, c), tout()).indicateurs().total()).as(d.toString()).isEqualTo(1);
        }
    }

    @Test
    void serieSansTrouTrieeEtCoherenteAvecLesIndicateurs() {
        var c = fixtures.contexte("STA", JobType.SHELL);
        termine(c, RunStatus.DONE_OK, 500, 10L);
        termine(c, RunStatus.DONE_KO, 500, 10L);
        cumuler();
        for (Duration d : List.of(Duration.ofHours(3), Duration.ofDays(3), Duration.ofDays(30))) {
            var vue = statistiques.calculer(filtres(d, c), tout());
            List<Point> serie = vue.series();
            Duration pas = switch (vue.pas()) {
                case "MINUTE" -> Duration.ofMinutes(1);
                case "HEURE" -> Duration.ofHours(1);
                default -> null;
            };
            assertThat(serie).isNotEmpty();
            for (int i = 1; i < serie.size(); i++) {
                assertThat(serie.get(i).t()).as(vue.pas()).isAfter(serie.get(i - 1).t());
                if (pas != null) {
                    assertThat(Duration.between(serie.get(i - 1).t(), serie.get(i).t())).isEqualTo(pas);
                }
            }
            assertThat(serie.get(0).t()).isBeforeOrEqualTo(maintenant.minus(d));
            assertThat(serie.stream().mapToLong(Point::ok).sum()).isEqualTo(1);
            assertThat(serie.stream().mapToLong(Point::ko).sum()).isEqualTo(1);
            assertThat(serie.stream().filter(p -> p.ok() == 0 && p.ko() == 0).findFirst().orElseThrow().dureeP50Ms()).isNull();
        }
    }

    @Test
    void periodeSansDonneeDonneDesIndicateursVides() {
        var c = fixtures.contexte("STA", JobType.SHELL);
        var vue = statistiques.calculer(filtres(Duration.ofHours(1), c), tout());
        assertThat(vue.indicateurs().total()).isZero();
        assertThat(vue.indicateurs().tauxSucces()).isNull();
        assertThat(vue.indicateurs().dureeP95Ms()).isNull();
        assertThat(vue.indicateurs().retardP50Ms()).isNull();
        assertThat(vue.series()).hasSize(61).allMatch(p -> p.ok() == 0);
        assertThat(vue.histogrammeDuree().nombres()).containsOnly(0L);
        assertThat(vue.repartitions().get("statut")).isEmpty();
    }

    @Test
    void indicateursEtHistogrammes() {
        var c = fixtures.contexte("STA", JobType.SHELL);
        termine(c, RunStatus.DONE_OK, 300, 40L);
        termine(c, RunStatus.DONE_OK, 4_000, 200L);
        termine(c, RunStatus.DONE_OK, 70_000, null);
        termine(c, RunStatus.DONE_KO, 1_000, 40L);
        termine(c, RunStatus.SKIPPED, 0, null);
        Run relance = termine(c, RunStatus.ABORTED, 2_000, null);
        jdbc.update("update run set attempt = 3 where id = ?", relance.getId());
        // le cumul lit attempt à l'écriture : on recumule depuis le filigrane reculé
        jdbc.update("update run_stat_filigrane set valeur = ?, dernier_id = 0 where mesure = 'fins'",
                Timestamp.from(maintenant.minus(2, ChronoUnit.HOURS)));
        jdbc.update("delete from run_stat_heure where chain_id = ?", c.chaine().getId());
        cumuler();

        var i = statistiques.calculer(filtres(Duration.ofHours(1), c), tout()).indicateurs();
        assertThat(i.total()).isEqualTo(6);
        assertThat(i.ok()).isEqualTo(3);
        assertThat(i.ko()).isEqualTo(1);
        assertThat(i.sautes()).isEqualTo(1);
        assertThat(i.arretes()).isEqualTo(1);
        assertThat(i.tauxSucces()).isEqualTo(0.75);
        assertThat(i.relances()).isEqualTo(1);
        assertThat(i.dureeMaxMs()).isEqualTo(70_000);
        assertThat(i.dureeMoyMs()).isEqualTo((300 + 4_000 + 70_000 + 1_000 + 0 + 2_000) / 6);
        assertThat(i.dureeP50Ms()).isBetween(500L, 2_000L);
        assertThat(i.dureeP99Ms()).isBetween(60_000L, 300_000L);
        assertThat(i.retardMaxMs()).isEqualTo(200);
        assertThat(i.retardMoyMs()).isEqualTo((40 + 200 + 40) / 3);
        assertThat(i.retardP95Ms()).isBetween(100L, 250L);
        assertThat(i.debitParMinute()).isEqualTo(6 / 60.0);

        var h = statistiques.calculer(filtres(Duration.ofHours(1), c), tout()).histogrammeDuree();
        assertThat(h.bornesMs()).hasSize(12);
        assertThat(h.bornesMs().get(0)).isEqualTo(100L);
        assertThat(h.bornesMs().get(11)).isNull();
        assertThat(h.nombres().stream().mapToLong(Long::longValue).sum()).isEqualTo(6);
        assertThat(h.nombres().get(1)).isEqualTo(1); // 300 ms
    }

    @Test
    void totalIdentiqueAuNombreDeLignesDeLaListe() {
        var c = fixtures.contexte("STA", JobType.SHELL);
        for (int k = 0; k < 4; k++) {
            termine(c, RunStatus.DONE_OK, 100, null);
        }
        termine(c, RunStatus.DONE_KO, 100, null);
        termine(c, RunStatus.SKIPPED, 0, null);
        cumuler();
        for (String[] kv : new String[][]{{}, {"types", "SHELL"}, {"statuts", "DONE_OK,DONE_KO"}, {"types", "HTTP"}}) {
            FiltresRuns f = filtres(Duration.ofHours(2), c, kv);
            long lignes = 0;
            String curseur = null;
            do {
                var page = liste.lire(f, ListeRuns.Tri.DEBUT, 3, curseur, tout());
                lignes += page.lignes().size();
                curseur = page.suivant();
            } while (curseur != null);
            assertThat(statistiques.calculer(f, tout()).indicateurs().total()).as(String.join(",", kv)).isEqualTo(lignes);
        }
    }

    @Test
    void filtreDeJobSurUneHeureEstServiParLaTableHeure() {
        var a = fixtures.contexte("STA", JobType.SHELL);
        termine(a, RunStatus.DONE_OK, 100, null);
        var autreJob = fixtures.run(a, RunStatus.RUNNING);
        // un second job dans la même chaîne
        com.homelab.app.domain.Job j2 = new com.homelab.app.domain.Job();
        j2.setApplication(a.application());
        j2.setName("job2-" + System.nanoTime());
        j2.setType(JobType.SHELL);
        j2.setTaskPayload("true");
        j2 = fixtures.jobs.save(j2);
        jdbc.update("update run set job_id = ?, status = 'DONE_KO', started_at = ?, ended_at = ?, fin_enregistree_le = ? where id = ?",
                j2.getId(), Timestamp.from(maintenant.minusSeconds(2000)), Timestamp.from(maintenant.minusSeconds(1990)),
                Timestamp.from(maintenant.minusSeconds(10)), autreJob.getId());
        cumuler();

        var vue = statistiques.calculer(filtres(Duration.ofHours(1), a, "jobs", String.valueOf(a.job().getId())), tout());
        assertThat(vue.pas()).isEqualTo("HEURE");
        assertThat(vue.indicateurs().total()).isEqualTo(1);
        assertThat(vue.indicateurs().ko()).isZero();
        var tous = statistiques.calculer(filtres(Duration.ofHours(1), a), tout());
        assertThat(tous.pas()).isEqualTo("MINUTE");
        assertThat(tous.indicateurs().total()).isEqualTo(2);
    }

    @Test
    void filtresDeListeSignalesEtIgnores() {
        var c = fixtures.contexte("STA", JobType.SHELL);
        termine(c, RunStatus.DONE_OK, 100, null);
        cumuler();
        var vue = statistiques.calculer(filtres(Duration.ofHours(1), c, "codeSortie", "3", "texte", "xyz"), tout());
        assertThat(vue.filtresIgnores()).containsExactly("codeSortie", "texte");
        assertThat(vue.indicateurs().total()).isEqualTo(1);
        assertThat(statistiques.calculer(filtres(Duration.ofHours(1), c), tout()).filtresIgnores()).isEmpty();
    }

    @Test
    void enCoursLuDirectementSansPeriode() {
        var c = fixtures.contexte("STA", JobType.SHELL);
        Agent ag = agent("agent-sta-");
        Run enCours = fixtures.run(c, RunStatus.RUNNING);
        Instant debut = maintenant.minus(10, ChronoUnit.DAYS);
        jdbc.update("update run set started_at = ?, instance_id = 'app-sta-1', agent_id = ? where id = ?",
                Timestamp.from(debut), ag.getId(), enCours.getId());
        fixtures.run(c, RunStatus.PENDING);
        fixtures.run(c, RunStatus.WAITING);
        // aucun cumul : la période n'intervient pas

        var e = statistiques.calculer(filtres(Duration.ofMinutes(15), c), tout()).enCours();
        assertThat(e.enAttente()).isEqualTo(1);
        assertThat(e.enCours()).isEqualTo(1);
        assertThat(e.parType()).containsEntry("SHELL", 1L);
        assertThat(e.parAgent()).singleElement().satisfies(a -> {
            assertThat(a.id()).isEqualTo(ag.getId());
            assertThat(a.nom()).isEqualTo(ag.getNom());
            assertThat(a.n()).isEqualTo(1);
        });
        assertThat(e.parInstance()).singleElement().satisfies(i -> {
            assertThat(i.id()).isEqualTo("app-sta-1");
            assertThat(i.n()).isEqualTo(1);
        });
        assertThat(e.plusAncienDebut()).isEqualTo(debut);
        // un filtre de dimension s'applique
        assertThat(statistiques.calculer(filtres(Duration.ofMinutes(15), c, "types", "HTTP"), tout()).enCours().enCours()).isZero();
    }

    @Test
    void repartitionsEtClassements() {
        var c = fixtures.contexte("STA", JobType.SHELL);
        Agent ag = agent("agent-rep-");
        for (int k = 0; k < 3; k++) {
            Run r = termine(c, RunStatus.DONE_KO, 8_000, 600L);
            jdbc.update("update run set agent_id = ?, instance_id = 'inst-rep' where id = ?", ag.getId(), r.getId());
        }
        termine(c, RunStatus.DONE_OK, 100, 10L);
        cumuler();

        var vue = statistiques.calculer(filtres(Duration.ofHours(1), c), tout());
        var rep = vue.repartitions();
        assertThat(rep.keySet()).containsExactly("statut", "type", "application", "environnement", "agent", "instance");
        assertThat(rep.get("statut")).extracting(StatistiquesVue.Part::cle, StatistiquesVue.Part::n)
                .containsExactly(org.assertj.core.groups.Tuple.tuple("DONE_KO", 3L), org.assertj.core.groups.Tuple.tuple("DONE_OK", 1L));
        assertThat(rep.get("type")).singleElement().satisfies(p -> {
            assertThat(p.cle()).isEqualTo("SHELL");
            assertThat(p.n()).isEqualTo(4);
        });
        assertThat(rep.get("application")).singleElement().satisfies(p -> assertThat(p.cle()).isEqualTo(c.application().getCode()));
        assertThat(rep.get("environnement")).hasSize(1);
        assertThat(rep.get("agent")).singleElement().satisfies(p -> {
            assertThat(p.cle()).isEqualTo(String.valueOf(ag.getId()));
            assertThat(p.libelle()).isEqualTo(ag.getNom());
            assertThat(p.n()).isEqualTo(3);
        });
        assertThat(rep.get("instance")).singleElement().satisfies(p -> {
            assertThat(p.cle()).isEqualTo("inst-rep");
            assertThat(p.n()).isEqualTo(3);
        });

        var cl = vue.classements();
        assertThat(cl.keySet()).containsExactly("jobsLongs", "jobsEchecs", "jobsRetards", "jobsFrequents", "chainesEchecs");
        assertThat(cl.get("jobsEchecs")).singleElement().satisfies(l -> {
            assertThat(l.id()).isEqualTo(c.job().getId());
            assertThat(l.libelle()).isEqualTo(c.job().getName());
            assertThat(l.chaine()).isEqualTo(c.chaine().getName());
            assertThat(l.valeur()).isEqualTo(3);
        });
        assertThat(cl.get("jobsFrequents").get(0).valeur()).isEqualTo(4);
        assertThat(cl.get("jobsLongs").get(0).valeur()).isBetween(5_000L, 10_000L);
        assertThat(cl.get("jobsRetards").get(0).valeur()).isBetween(500L, 1_000L);
        assertThat(cl.get("chainesEchecs")).singleElement().satisfies(l -> {
            assertThat(l.id()).isEqualTo(c.chaine().getId());
            assertThat(l.valeur()).isEqualTo(3);
        });
    }

    @Test
    void demarresDeLaSerieMinute() {
        var c = fixtures.contexte("STA", JobType.SHELL);
        termine(c, RunStatus.DONE_OK, 100, null);
        jdbc.update("update run_stat_filigrane set valeur = ?, dernier_id = 0 where mesure = 'demarres'",
                Timestamp.from(maintenant.minus(2, ChronoUnit.HOURS)));
        cumuler();
        var vue = statistiques.calculer(filtres(Duration.ofHours(2), c), tout());
        assertThat(vue.series().stream().mapToLong(Point::demarres).sum()).isEqualTo(1);
    }
}
