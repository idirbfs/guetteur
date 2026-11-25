package com.homelab.app.execution;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import org.mockito.Mockito;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class BlocsIdentifiantsTest {

    private static final long DEBUT = 1_000_000_000_000L;

    @Autowired
    JdbcTemplate jdbc;

    @Test
    void premierIdDansLaPlageDesBlocs() {
        BlocsIdentifiants blocs = new BlocsIdentifiants(jdbc);
        assertThat(blocs.prochainRun()).isGreaterThanOrEqualTo(DEBUT);
        assertThat(blocs.prochaineProduction()).isGreaterThanOrEqualTo(DEBUT);
    }

    @Test
    void idsConsecutifsDansUnBloc() {
        BlocsIdentifiants blocs = new BlocsIdentifiants(jdbc);
        long precedent = blocs.prochainRun();
        for (int i = 0; i < 99; i++) {
            long suivant = blocs.prochainRun();
            assertThat(suivant).isEqualTo(precedent + 1);
            precedent = suivant;
        }
    }

    @Test
    void nouveauBlocALaFrontiere() {
        BlocsIdentifiants blocs = new BlocsIdentifiants(jdbc);
        int taille = (int) BlocsIdentifiants.TAILLE_BLOC;
        List<Long> valeurs = new ArrayList<>();
        for (int i = 0; i <= taille; i++) {
            valeurs.add(blocs.prochainRun());
        }
        long premier = valeurs.get(0);
        assertThat(new HashSet<>(valeurs)).hasSize(taille + 1);
        // une instance neuve démarre au début de son bloc : la 10 000e valeur clôt le bloc, la suivante ouvre un autre bloc
        assertThat(valeurs.get(taille - 1)).isEqualTo(premier + taille - 1);
        assertThat(valeurs.get(taille)).isGreaterThanOrEqualTo(premier + taille);
    }

    @Test
    void tailleDeBlocEgaleALIncrementDesSequences() {
        for (String sequence : List.of("run_id_bloc", "production_id_bloc")) {
            Long increment = jdbc.queryForObject(
                    "select increment from information_schema.sequences where lower(sequence_name) = ?", Long.class, sequence);
            assertThat(increment).as(sequence).isEqualTo(BlocsIdentifiants.TAILLE_BLOC);
        }
    }

    @Test
    void deuxReplicasNeSeChevauchentJamais() throws Exception {
        BlocsIdentifiants a = new BlocsIdentifiants(jdbc);
        BlocsIdentifiants b = new BlocsIdentifiants(jdbc);
        int total = 50_000;
        int fils = 8;
        int parFil = total / fils;
        ExecutorService pool = Executors.newFixedThreadPool(fils);
        try {
            List<Future<List<Long>>> taches = new ArrayList<>();
            for (int f = 0; f < fils; f++) {
                BlocsIdentifiants cible = f < fils / 2 ? a : b;
                int n = f == fils - 1 ? total - parFil * (fils - 1) : parFil;
                Callable<List<Long>> tache = () -> {
                    List<Long> ids = new ArrayList<>();
                    for (int i = 0; i < n; i++) {
                        ids.add(cible.prochainRun());
                    }
                    return ids;
                };
                taches.add(pool.submit(tache));
            }
            Set<Long> distincts = new HashSet<>();
            int lus = 0;
            for (Future<List<Long>> t : taches) {
                List<Long> ids = t.get();
                lus += ids.size();
                distincts.addAll(ids);
            }
            assertThat(lus).isEqualTo(total);
            assertThat(distincts).hasSize(total);
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void runsEtProductionsIndependants() {
        BlocsIdentifiants blocs = new BlocsIdentifiants(jdbc);
        long run = blocs.prochainRun();
        long production = blocs.prochaineProduction();
        for (int i = 1; i <= 50; i++) {
            assertThat(blocs.prochainRun()).isEqualTo(run + i);
            assertThat(blocs.prochaineProduction()).isEqualTo(production + i);
        }
    }

    /** JdbcTemplate simulé : chaque nextval rend un début de bloc croissant (pas de TAILLE_BLOC). */
    private static JdbcTemplate sequenceSimulee(long depart) {
        JdbcTemplate faux = Mockito.mock(JdbcTemplate.class);
        AtomicLong courant = new AtomicLong(depart);
        Mockito.when(faux.queryForObject(Mockito.anyString(), Mockito.eq(Long.class)))
                .thenAnswer(i -> courant.getAndAdd(BlocsIdentifiants.TAILLE_BLOC));
        return faux;
    }

    @Test
    void chaqueIdentifiantAppartientAuShard() {
        BlocsIdentifiants blocs = new BlocsIdentifiants(sequenceSimulee(7));
        for (int i = 0; i < 25_000; i++) {
            assertThat(blocs.prochainRun(2, 3) % 3).isEqualTo(2);
            assertThat(blocs.prochaineProduction(2, 3) % 3).isEqualTo(2);
        }
    }

    @Test
    void aucunDoublonSurPlusieursBlocs() {
        BlocsIdentifiants blocs = new BlocsIdentifiants(sequenceSimulee(1));
        Set<Long> vus = new HashSet<>();
        for (int i = 0; i < 25_000; i++) {
            assertThat(vus.add(blocs.prochainRun(1, 4))).isTrue();
        }
    }

    @Test
    void deuxShardsNePartagentPasUnIdentifiant() {
        BlocsIdentifiants blocs = new BlocsIdentifiants(sequenceSimulee(0));
        Set<Long> vus = new HashSet<>();
        for (int i = 0; i < 15_000; i++) {
            for (int shard = 0; shard < 3; shard++) {
                assertThat(vus.add(blocs.prochainRun(shard, 3))).isTrue();
            }
        }
    }

    @Test
    void sansArgumentResteCompatible() {
        BlocsIdentifiants blocs = new BlocsIdentifiants(sequenceSimulee(5));
        long premier = blocs.prochainRun();
        assertThat(blocs.prochainRun()).isEqualTo(premier + 1);
        assertThat(blocs.prochainRun(0, 1)).isEqualTo(premier + 2);
    }

    @Test
    void argumentsInvalidesRefuses() {
        BlocsIdentifiants blocs = new BlocsIdentifiants(sequenceSimulee(0));
        assertThatThrownBy(() -> blocs.prochainRun(3, 3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> blocs.prochainRun(-1, 3)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> blocs.prochaineProduction(0, 0)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> blocs.prochainRun(0, (int) BlocsIdentifiants.TAILLE_BLOC + 1))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
