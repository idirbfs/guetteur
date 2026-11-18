package com.homelab.app.runs;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.runs.ListeRuns.PageRuns;
import com.homelab.app.runs.ListeRuns.Tri;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.web.AppAuth;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Liste des runs (page Runs, spec §4.2) : filtres, tris, pagination par curseur. */
@SpringBootTest
class ListeRunsTest {

    private static final Instant BASE = Instant.parse("2031-05-01T10:00:00Z");

    @Autowired FixturesRuns fixtures;
    @Autowired ListeRuns liste;
    @Autowired JdbcTemplate jdbc;
    @Autowired AppAuth auth;

    private AppAuth.Acces tout() {
        return auth.acces(TypeDroit.PRODUCTION, ActionDroit.READ);
    }

    private void maj(Run r, Instant debut, Instant fin) {
        jdbc.update("update run set started_at = ?, ended_at = ? where id = ?",
                debut == null ? null : Timestamp.from(debut), fin == null ? null : Timestamp.from(fin), r.getId());
    }

    private Run run(FixturesRuns.Contexte c, RunStatus statut, int minute) {
        Run r = fixtures.run(c, statut);
        maj(r, BASE.plusSeconds(60L * minute), BASE.plusSeconds(60L * minute + 5));
        return r;
    }

    /** Filtres bornés à la chaîne du contexte (isolement entre tests), plus les paramètres fournis. */
    private FiltresRuns filtres(FixturesRuns.Contexte c, String... kv) {
        Map<String, String> p = new HashMap<>();
        p.put("du", BASE.minusSeconds(3600).toString());
        p.put("au", BASE.plusSeconds(6 * 3600).toString());
        p.put("chaines", String.valueOf(c.chaine().getId()));
        for (int i = 0; i < kv.length; i += 2) {
            p.put(kv[i], kv[i + 1]);
        }
        return FiltresRuns.depuis(p, BASE);
    }

    private List<Long> ids(FixturesRuns.Contexte c, String... kv) {
        return liste.lire(filtres(c, kv), Tri.DEBUT, 200, null, tout()).lignes().stream().map(RunLigne::id).toList();
    }

    @Test
    void filtreParStatutsEtTypes() {
        var c = fixtures.contexte("LST", JobType.SHELL);
        Run ok = run(c, RunStatus.DONE_OK, 1);
        Run ko = run(c, RunStatus.DONE_KO, 2);
        assertThat(ids(c)).containsExactlyInAnyOrder(ok.getId(), ko.getId());
        assertThat(ids(c, "statuts", "DONE_KO")).containsExactly(ko.getId());
        assertThat(ids(c, "statuts", "DONE_OK,DONE_KO")).hasSize(2);
        assertThat(ids(c, "types", "HTTP")).isEmpty();
        assertThat(ids(c, "types", "SHELL")).hasSize(2);
    }

    @Test
    void filtreParApplicationEnvironnementChaineJob() {
        var c = fixtures.contexte("LST", JobType.SHELL);
        var autre = fixtures.contexte("LST", JobType.SHELL);
        Run r = run(c, RunStatus.DONE_OK, 1);
        run(autre, RunStatus.DONE_OK, 1);
        String env = jdbc.queryForObject("select e.code from chain ch join environment e on e.id = ch.environment_id where ch.id = ?",
                String.class, c.chaine().getId());
        assertThat(ids(c, "applications", c.application().getCode())).containsExactly(r.getId());
        assertThat(ids(c, "applications", "inconnue")).isEmpty();
        assertThat(ids(c, "environnements", env)).containsExactly(r.getId());
        assertThat(ids(c, "environnements", "NULLE_PART")).isEmpty();
        assertThat(ids(c, "jobs", String.valueOf(c.job().getId()))).containsExactly(r.getId());
        assertThat(ids(c, "jobs", String.valueOf(autre.job().getId()))).isEmpty();
        assertThat(ids(c, "chaines", c.chaine().getId() + "," + autre.chaine().getId())).hasSize(2);
        assertThat(ids(c, "chaines", String.valueOf(autre.chaine().getId()))).hasSize(1).doesNotContain(r.getId());
    }

    @Test
    void filtreParAgentEtInstance() {
        var c = fixtures.contexte("LST", JobType.SHELL);
        Run r = run(c, RunStatus.DONE_OK, 1);
        run(c, RunStatus.DONE_OK, 2);
        String nomAgent = "agent-lst-" + System.nanoTime();
        jdbc.update("insert into agent (nom, jeton_empreinte, cree_le) values (?, ?, ?)", nomAgent,
                "empreinte-" + nomAgent, Timestamp.from(Instant.now()));
        long agent = jdbc.queryForObject("select id from agent where nom = ?", Long.class, nomAgent);
        jdbc.update("update run set agent_id = ?, instance_id = ? where id = ?", agent, "inst-lst-1", r.getId());
        assertThat(ids(c, "agents", String.valueOf(agent))).containsExactly(r.getId());
        assertThat(ids(c, "instances", "inst-lst-1")).containsExactly(r.getId());
        assertThat(ids(c, "instances", "inst-autre")).isEmpty();
        assertThat(liste.lire(filtres(c), Tri.DEBUT, 10, null, tout()).lignes()).extracting(RunLigne::agent)
                .containsExactlyInAnyOrder(nomAgent, null);
    }

    @Test
    void filtresDeListeSeule() {
        var c = fixtures.contexte("LST", JobType.SHELL);
        Run a = run(c, RunStatus.DONE_OK, 1);
        Run b = run(c, RunStatus.DONE_KO, 2);
        jdbc.update("update run set exit_code = 0, attempt = 1, retard_ms = 100, details = 'tout va bien' where id = ?", a.getId());
        jdbc.update("update run set exit_code = 3, attempt = 4, retard_ms = 900, details = 'Réconcilié après crash (50%)', forced = true where id = ?", b.getId());
        maj(b, BASE.plusSeconds(120), BASE.plusSeconds(120 + 20)); // 20 s

        assertThat(ids(c, "codeSortie", "3")).containsExactly(b.getId());
        assertThat(ids(c, "tentativesMin", "2")).containsExactly(b.getId());
        assertThat(ids(c, "dureeMin", "10000")).containsExactly(b.getId());
        assertThat(ids(c, "dureeMax", "10000")).containsExactly(a.getId());
        assertThat(ids(c, "retardMin", "500")).containsExactly(b.getId());
        assertThat(ids(c, "texte", c.job().getName().toUpperCase())).hasSize(2);
        assertThat(ids(c, "texte", "inexistant")).isEmpty();
        assertThat(ids(c, "texte", c.chaine().getName().substring(3))).hasSize(2);
        assertThat(ids(c, "detailsTexte", "TOUT VA")).containsExactly(a.getId());
        assertThat(ids(c, "detailsTexte", "(50%)")).containsExactly(b.getId()); // % littéral, pas un joker
        assertThat(ids(c, "detailsTexte", "5_%")).isEmpty();                      // _ littéral
        assertThat(ids(c, "forces", "true")).containsExactly(b.getId());
        assertThat(ids(c, "orphelins", "true")).containsExactly(b.getId());
        assertThat(filtres(c, "codeSortie", "3", "forces", "true").filtresDeListeActifs()).containsExactly("codeSortie", "forces");
        assertThat(filtres(c, "statuts", "DONE_OK").filtresDeListeActifs()).isEmpty();
    }

    @Test
    void periodeSurStartedAtBorneBasseIncluseHauteExclue() {
        var c = fixtures.contexte("LST", JobType.SHELL);
        Run dedans = fixtures.run(c, RunStatus.DONE_OK);
        Run pile = fixtures.run(c, RunStatus.DONE_OK);
        Run apres = fixtures.run(c, RunStatus.DONE_OK);
        maj(dedans, BASE.plusSeconds(10), BASE.plusSeconds(11));
        maj(pile, BASE, BASE.plusSeconds(1));
        maj(apres, BASE.plusSeconds(60), BASE.plusSeconds(61));
        var f = FiltresRuns.depuis(Map.of("du", BASE.toString(), "au", BASE.plusSeconds(60).toString(),
                "chaines", String.valueOf(c.chaine().getId())), BASE);
        assertThat(liste.lire(f, Tri.DEBUT, 10, null, tout()).lignes()).extracting(RunLigne::id)
                .containsExactly(dedans.getId(), pile.getId());
    }

    @Test
    void unRunSauteSansDebutNEstListeQueParLeTriFin() {
        var c = fixtures.contexte("LST", JobType.SHELL);
        Run saute = fixtures.run(c, RunStatus.SKIPPED);
        maj(saute, null, BASE.plusSeconds(30));
        assertThat(liste.lire(filtres(c), Tri.DEBUT, 10, null, tout()).lignes()).isEmpty();
        PageRuns p = liste.lire(filtres(c), Tri.FIN, 10, null, tout());
        assertThat(p.lignes()).extracting(RunLigne::id).containsExactly(saute.getId());
        assertThat(p.lignes().get(0).debut()).isNull();
        assertThat(p.lignes().get(0).dureeMs()).isNull();
    }

    @Test
    void periodeDuTriFinPorteSurEndedAt() {
        var c = fixtures.contexte("LST", JobType.SHELL);
        Run r = fixtures.run(c, RunStatus.DONE_OK);
        maj(r, BASE.minusSeconds(7200), BASE.plusSeconds(10)); // commencé hors période, fini dedans
        assertThat(ids(c)).isEmpty();
        assertThat(liste.lire(filtres(c), Tri.FIN, 10, null, tout()).lignes()).extracting(RunLigne::id).containsExactly(r.getId());
    }

    @Test
    void triParDureeEtParRetardDecroissant() {
        var c = fixtures.contexte("LST", JobType.SHELL);
        Run court = fixtures.run(c, RunStatus.DONE_OK);
        Run long_ = fixtures.run(c, RunStatus.DONE_OK);
        Run moyen = fixtures.run(c, RunStatus.DONE_OK);
        Run inconnu = fixtures.run(c, RunStatus.DONE_OK);
        maj(court, BASE.plusSeconds(1), BASE.plusSeconds(2));
        maj(long_, BASE.plusSeconds(2), BASE.plusSeconds(102));
        maj(moyen, BASE.plusSeconds(3), BASE.plusSeconds(13));
        maj(inconnu, BASE.plusSeconds(4), null);
        jdbc.update("update run set retard_ms = 10 where id = ?", court.getId());
        jdbc.update("update run set retard_ms = 500 where id = ?", moyen.getId());
        jdbc.update("update run set retard_ms = 50 where id = ?", long_.getId());

        assertThat(liste.lire(filtres(c), Tri.DUREE, 10, null, tout()).lignes()).extracting(RunLigne::id)
                .containsExactly(long_.getId(), moyen.getId(), court.getId(), inconnu.getId());
        assertThat(liste.lire(filtres(c), Tri.RETARD, 10, null, tout()).lignes()).extracting(RunLigne::id)
                .containsExactly(moyen.getId(), long_.getId(), court.getId(), inconnu.getId());
        assertThat(liste.lire(filtres(c), Tri.DUREE, 10, null, tout()).lignes().get(0).dureeMs()).isEqualTo(100_000L);
    }

    @Test
    void paginationParCurseurSansDoublonNiTrouAvecDebutsEgaux() {
        for (Tri tri : Tri.values()) {
            var c = fixtures.contexte("LST", JobType.SHELL);
            List<Long> attendus = new ArrayList<>();
            for (int i = 0; i < 23; i++) {
                Run r = fixtures.run(c, RunStatus.DONE_OK);
                // 3 débuts distincts seulement : beaucoup d'égalités ; mêmes durées et retards par paquets
                maj(r, BASE.plusSeconds(i % 3), BASE.plusSeconds(i % 3 + 1 + i % 2));
                jdbc.update("update run set retard_ms = ? where id = ?", (long) (i % 4), r.getId());
                attendus.add(r.getId());
            }
            List<Long> vus = new ArrayList<>();
            String curseur = null;
            int pages = 0;
            do {
                PageRuns p = liste.lire(filtres(c), tri, 5, curseur, tout());
                p.lignes().forEach(l -> vus.add(l.id()));
                curseur = p.suivant();
                pages++;
            } while (curseur != null && pages < 20);
            assertThat(pages).as(tri.name()).isEqualTo(5);
            assertThat(vus).as(tri.name()).doesNotHaveDuplicates().containsExactlyInAnyOrderElementsOf(attendus);
        }
    }

    @Test
    void curseurIllisibleOuDUnAutreTriRefuse() {
        var c = fixtures.contexte("LST", JobType.SHELL);
        run(c, RunStatus.DONE_OK, 1);
        run(c, RunStatus.DONE_OK, 2);
        assertThatThrownBy(() -> liste.lire(filtres(c), Tri.DEBUT, 1, "n'importe quoi", tout()))
                .isInstanceOf(IllegalArgumentException.class);
        String curseurDebut = liste.lire(filtres(c), Tri.DEBUT, 1, null, tout()).suivant();
        assertThat(curseurDebut).isNotNull();
        assertThatThrownBy(() -> liste.lire(filtres(c), Tri.DUREE, 1, curseurDebut, tout()))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void validationDesParametres() {
        assertThatThrownBy(() -> FiltresRuns.depuis(Map.of("du", BASE.toString(), "au", BASE.toString()), BASE))
                .hasMessageContaining("du");
        assertThatThrownBy(() -> FiltresRuns.depuis(Map.of("du", "hier"), BASE)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> FiltresRuns.depuis(Map.of("statuts", "PAS_UN_STATUT"), BASE)).hasMessageContaining("statuts");
        assertThatThrownBy(() -> FiltresRuns.depuis(Map.of("chaines", "1,x"), BASE)).hasMessageContaining("chaines");
        assertThatThrownBy(() -> FiltresRuns.depuis(Map.of("codeSortie", "abc"), BASE)).hasMessageContaining("codeSortie");
        assertThatThrownBy(() -> ListeRuns.taille(0)).isInstanceOf(IllegalArgumentException.class);
        assertThat(ListeRuns.taille(null)).isEqualTo(50);
        // défaut : dernière heure
        FiltresRuns f = FiltresRuns.depuis(Map.of(), BASE);
        assertThat(f.au()).isEqualTo(BASE);
        assertThat(f.du()).isEqualTo(BASE.minusSeconds(3600));
    }

    @Test
    void detailsTexteLimiteASeptJours() {
        Map<String, String> p = Map.of("du", BASE.minusSeconds(8L * 86400).toString(), "au", BASE.toString(), "detailsTexte", "x");
        assertThatThrownBy(() -> FiltresRuns.depuis(p, BASE)).hasMessageContaining("7 jours");
        assertThat(FiltresRuns.depuis(Map.of("du", BASE.minusSeconds(7L * 86400).toString(), "au", BASE.toString(),
                "detailsTexte", "x"), BASE).detailsTexte()).isEqualTo("x");
    }

    @Test
    void extraitTronqueAuxDeuxCentsPremiersCaracteres() {
        var c = fixtures.contexte("LST", JobType.SHELL);
        Run r = run(c, RunStatus.DONE_KO, 1);
        jdbc.update("update run set details = ? where id = ?", "a".repeat(150) + "b".repeat(150), r.getId());
        RunLigne l = liste.lire(filtres(c), Tri.DEBUT, 10, null, tout()).lignes().get(0);
        assertThat(l.extrait()).hasSize(200).startsWith("aaa").endsWith("bbb");
    }
}
