package com.homelab.app.tempsreel;

import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Scénarios de l'outbox, joués sur H2 {@code MODE=PostgreSQL} et sur un vrai PostgreSQL : deux « répliques » (deux
 * relais d'instances différentes) partagent la table ; chacune a son concentrateur avec une session de capture.
 */
final class ScenariosOutbox {

    private static final AtomicLong CHAINES = new AtomicLong(5_000_000);

    private final JdbcTemplate jdbc;
    private final DataSource source;
    private final PlatformTransactionManager transactions;
    private final ClockService clock = new ClockService(Clock.systemUTC(), new SchedulerProperties());

    ScenariosOutbox(JdbcTemplate jdbc, DataSource source, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.source = source;
        this.transactions = transactions;
    }

    /** Une « réplique » : relais + concentrateur dont une session capture ce qui est poussé aux clients. */
    final class Replique {
        final String instance;
        final TempsReelProperties proprietes = new TempsReelProperties();
        final SimpleMeterRegistry registre = new SimpleMeterRegistry();
        final TempsReelMetrics metrics = new TempsReelMetrics(registre);
        final ConcentrateurSessions concentrateur = new ConcentrateurSessions(metrics);
        final CanalCapture client = new CanalCapture();
        final RelaisOutbox relais;

        Replique(String instance) {
            this.instance = instance;
            proprietes.setOutboxRetentionMs(60_000);
            relais = new RelaisOutbox(jdbc, transactions, proprietes, clock, concentrateur, metrics, instance);
        }

        /** Connecte un client à cette réplique (le premier fixe le filigrane de lecture). */
        void connecterUnClient() {
            relais.initialiser();
            concentrateur.enregistrer(new SessionTempsReel("client-" + instance, client, Set.of("*"), null, 100,
                    concentrateur.executeurEnvoi(), concentrateur::echecSession));
        }

        void arreter() {
            concentrateur.arreter();
        }
    }

    private EvenementTempsReel evenement(long chaine) {
        return EvenementTempsReel.chaine(chaine, "APP").avecTs(maintenant());
    }

    /** Instant d'émission des événements de test : à la milliseconde, comme le publicateur. */
    private Instant maintenant() {
        return clock.now().truncatedTo(java.time.temporal.ChronoUnit.MILLIS);
    }

    private long chaineNeuve() {
        return CHAINES.incrementAndGet();
    }

    private static long chaineDe(String trame) {
        return Long.parseLong(trame.replaceAll(".*\"chainId\":(\\d+).*", "$1"));
    }

    void uneRepliqueLitCeQueLAutreEcritEtJamaisSesPropresLignes() throws Exception {
        Replique a = new Replique("A-" + chaineNeuve());
        Replique b = new Replique("B-" + chaineNeuve());
        try {
            a.connecterUnClient();
            b.connecterUnClient();
            long chaine = chaineNeuve();
            EvenementTempsReel emis = EvenementTempsReel.run(chaine, 77L, 88L, "DONE_OK", "APP").avecTs(maintenant());

            a.relais.ecrire(java.util.List.of(emis));

            a.relais.lire();
            b.relais.lire();
            b.client.attendre(1);
            assertThat(b.client.trames).as("l'autre réplique pousse l'événement").hasSize(1);
            assertThat(b.client.trames.get(0)).isEqualTo(emis.versJson()); // mêmes champs, ts d'origine conservé
            assertThat(a.client.trames).as("une réplique ne relit jamais ses propres lignes").isEmpty();

            b.relais.lire();
            a.relais.lire();
            Thread.sleep(50);
            assertThat(b.client.trames).as("aucun doublon à la lecture suivante").hasSize(1);
        } finally {
            a.arreter();
            b.arreter();
        }
    }

    void lesLignesAnterieuresALaConnexionNeSontPasRejouees() throws Exception {
        Replique ecrivain = new Replique("E-" + chaineNeuve());
        Replique lecteur = new Replique("L-" + chaineNeuve());
        try {
            long ancienne = chaineNeuve();
            ecrivain.relais.ecrire(java.util.List.of(evenement(ancienne)));

            lecteur.connecterUnClient();
            lecteur.relais.lire();
            Thread.sleep(50);
            assertThat(lecteur.client.trames).as("l'historique n'est pas rejoué").isEmpty();

            long nouvelle = chaineNeuve();
            ecrivain.relais.ecrire(java.util.List.of(evenement(nouvelle)));
            lecteur.relais.lire();
            lecteur.client.attendre(1);
            assertThat(lecteur.client.trames).hasSize(1);
            assertThat(chaineDe(lecteur.client.trames.get(0))).isEqualTo(nouvelle);
        } finally {
            ecrivain.arreter();
            lecteur.arreter();
        }
    }

    /**
     * Vraie course : l'identifiant d'une ligne est attribué avant celui d'une ligne plus récente, mais commité
     * après. Le lecteur a déjà dépassé cet identifiant : le recouvrement la rattrape, une seule fois.
     */
    void uneLigneCommiteeEnRetardEstRattrapeeUneSeuleFois() throws Exception {
        Replique ecrivain = new Replique("W-" + chaineNeuve());
        Replique lecteur = new Replique("R-" + chaineNeuve());
        long tardive = chaineNeuve();
        long rapide = chaineNeuve();
        try {
            lecteur.connecterUnClient();
            try (Connection lente = source.getConnection(); Connection vive = source.getConnection()) {
                lente.setAutoCommit(false);
                vive.setAutoCommit(false);
                inserer(lente, ecrivain.instance, tardive); // identifiant plus petit, commit plus tard
                inserer(vive, ecrivain.instance, rapide);
                vive.commit();

                lecteur.relais.lire();
                lecteur.client.attendre(1);
                assertThat(lecteur.client.trames).hasSize(1);
                assertThat(chaineDe(lecteur.client.trames.get(0))).isEqualTo(rapide);

                lente.commit();
                lecteur.relais.lire();
                lecteur.client.attendre(2);
                assertThat(lecteur.client.trames).as("la ligne tardive est rattrapée").hasSize(2);
                assertThat(chaineDe(lecteur.client.trames.get(1))).isEqualTo(tardive);

                lecteur.relais.lire();
                lecteur.relais.lire();
                Thread.sleep(50);
                assertThat(lecteur.client.trames).as("sans doublon").hasSize(2);
            }
        } finally {
            ecrivain.arreter();
            lecteur.arreter();
        }
    }

    private void inserer(Connection connexion, String origine, long chaine) throws Exception {
        try (PreparedStatement ps = connexion.prepareStatement(
                "INSERT INTO realtime_event (origin, type, chain_id, environment_code, created_at)"
                        + " VALUES (?, 'CHAIN_UPDATED', ?, 'APP', ?)")) {
            ps.setString(1, origine);
            ps.setLong(2, chaine);
            ps.setObject(3, java.time.OffsetDateTime.now(java.time.ZoneOffset.UTC));
            ps.executeUpdate();
        }
    }

    void laPurgeSupprimeLesVieillesLignesEtGardeLesRecentes() {
        Replique replique = new Replique("P-" + chaineNeuve());
        try {
            long vieille = chaineNeuve();
            long recente = chaineNeuve();
            replique.relais.ecrire(java.util.List.of(
                    EvenementTempsReel.chaine(vieille, "APP").avecTs(clock.now().minus(Duration.ofHours(2))),
                    evenement(recente)));

            int supprimees = replique.relais.purger();

            assertThat(supprimees).isGreaterThanOrEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM realtime_event WHERE chain_id = ?", Long.class, vieille))
                    .isZero();
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM realtime_event WHERE chain_id = ?", Long.class, recente))
                    .isEqualTo(1);
        } finally {
            replique.arreter();
        }
    }

    void sansClientLocalRienNEstLuEtLaConnexionSuivanteRepartDuPlusRecent() throws Exception {
        Replique ecrivain = new Replique("E-" + chaineNeuve());
        Replique lecteur = new Replique("L-" + chaineNeuve());
        try {
            ecrivain.relais.ecrire(java.util.List.of(evenement(chaineNeuve())));
            lecteur.relais.lire(); // aucun client : aucune lecture, aucune erreur
            assertThat(lecteur.client.trames).isEmpty();
            lecteur.connecterUnClient();
            lecteur.relais.lire();
            Thread.sleep(50);
            assertThat(lecteur.client.trames).isEmpty();
        } finally {
            ecrivain.arreter();
            lecteur.arreter();
        }
    }

    void uneOutboxDesactiveeNEcritRienEtNeLitRien() throws Exception {
        Replique ecrivain = new Replique("D-" + chaineNeuve());
        Replique lecteur = new Replique("Z-" + chaineNeuve());
        try {
            ecrivain.proprietes.setOutboxEnabled(false);
            lecteur.connecterUnClient();
            long chaine = chaineNeuve();
            ecrivain.relais.ecrire(java.util.List.of(evenement(chaine)));
            assertThat(jdbc.queryForObject("SELECT COUNT(*) FROM realtime_event WHERE chain_id = ?", Long.class, chaine))
                    .isZero();
            lecteur.proprietes.setOutboxEnabled(false);
            ecrivain.proprietes.setOutboxEnabled(true);
            ecrivain.relais.ecrire(java.util.List.of(evenement(chaineNeuve())));
            lecteur.relais.lire();
            Thread.sleep(50);
            assertThat(lecteur.client.trames).as("lecteur désactivé").isEmpty();
        } finally {
            ecrivain.arreter();
            lecteur.arreter();
        }
    }

    void uneBaseIndisponibleEstCompteeSansJamaisLever() {
        DriverManagerDataSource cassee = new DriverManagerDataSource("jdbc:h2:mem:base_inexistante_rt;IFEXISTS=TRUE",
                "sa", "");
        TempsReelProperties proprietes = new TempsReelProperties();
        SimpleMeterRegistry registre = new SimpleMeterRegistry();
        TempsReelMetrics metrics = new TempsReelMetrics(registre);
        ConcentrateurSessions concentrateur = new ConcentrateurSessions(metrics);
        RelaisOutbox relais = new RelaisOutbox(new JdbcTemplate(cassee),
                new org.springframework.jdbc.support.JdbcTransactionManager(cassee), proprietes, clock, concentrateur,
                metrics, "casse");
        try {
            concentrateur.enregistrer(new SessionTempsReel("c", new CanalCapture(), Set.of("*"), null, 10,
                    concentrateur.executeurEnvoi(), concentrateur::echecSession));
            relais.ecrire(java.util.List.of(evenement(1L), evenement(2L)));
            relais.initialiser();
            relais.lire();
            assertThat(registre.get("scheduler_realtime_events_lost_total").tag("raison", "outbox").counter().count())
                    .as("2 événements non écrits + 1 lecture en échec").isGreaterThanOrEqualTo(3);
        } finally {
            concentrateur.arreter();
        }
    }
}
