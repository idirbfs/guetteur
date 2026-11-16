package com.homelab.app;

import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.MajEtat;
import com.homelab.app.agent.SupervisionAgents;
import com.homelab.app.agent.SupervisionSuperviseur;
import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.domain.Agent;
import com.homelab.app.domain.AgentPaquet;
import com.homelab.app.repository.AgentPaquetRepository;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.AuditLogRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.web.ConflictException;
import com.homelab.app.web.ResourceNotFoundException;
import com.homelab.app.web.SupervisionAdminController;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.assertj.core.api.Assertions.fail;

/**
 * Demandes de l'administrateur pour la cible SUPERVISEUR et livraison de l'ordre {@code MAJ_SUPERVISEUR} (spec §10).
 * Outbox activée (relue toutes les 100 ms) ; relecture « filet » repoussée à une heure : un ordre reçu ne peut venir que
 * de la livraison par événement ou du renvoi à la reconnexion.
 */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {
        "scheduler.realtime.outbox-enabled=true", "scheduler.realtime.outbox-poll-ms=100",
        "scheduler.agents.relecture-ms=3600000"})
class AgentSuperviseurAdminTest {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final Duration DELAI = Duration.ofSeconds(10);
    private static final String CAPACITE = "MAJ_SUPERVISEUR";
    private static final String AUTRE_REPLIQUE = "autre-replique-test";

    @LocalServerPort int port;
    @Autowired SupervisionSuperviseur superviseur;
    @Autowired com.homelab.app.agent.LivraisonMajSuperviseur livraison;
    @Autowired SupervisionAgents agentCible;
    @Autowired SupervisionAdminController controleur;
    @Autowired AgentService agentService;
    @Autowired AgentRepository agents;
    @Autowired AgentPaquetRepository paquets;
    @Autowired ClockService horloge;
    @Autowired AuditLogRepository audit;
    @Autowired JdbcTemplate jdbc;

    private final List<FauxAgent> ouverts = new ArrayList<>();

    @AfterEach
    void nettoyer() {
        ouverts.forEach(FauxAgent::close);
    }

    // ------------------------------------------------------------------ outils

    /** Agent « en ligne » (réplique et contact récents) sans session ici : sa session est supposée sur une autre réplique. */
    private Long agentEnLigne(String capacites) {
        Agent a = agentService.creer("sv-" + SEQ.incrementAndGet() + "-" + System.nanoTime(), null, null, "test").agent();
        jdbc.update("update agent set replique_connectee = ?, dernier_contact = ?, capacites = ? where id = ?",
                AUTRE_REPLIQUE, Timestamp.from(horloge.now()), capacites, a.getId());
        return a.getId();
    }

    private String paquet() {
        String v = "8." + SEQ.incrementAndGet() + "." + (System.nanoTime() % 100000);
        AgentPaquet p = new AgentPaquet();
        p.setVersion(v);
        p.setSha256("b".repeat(64));
        p.setTaille(1234);
        p.setJavaMinimum(17);
        p.setCreePar("test");
        p.setCreeLe(horloge.now());
        paquets.saveAndFlush(p);
        return v;
    }

    private Agent relire(Long id) {
        return agents.findById(id).orElseThrow();
    }

    private void etat(Long id, String colonne, String valeur) {
        jdbc.update("update agent set " + colonne + " = ? where id = ?", valeur, id);
    }

    private long nbAudit(Long id) {
        return audit.findAll().stream().filter(a -> ("agent " + relire(id).getNom()).equals(a.getTarget())
                && "UPDATE_SUPERVISOR_VERSION".equals(a.getAction())).count();
    }

    private FauxAgent connecter(Long id, boolean avecCapacite) throws Exception {
        Agent a = relire(id);
        String jeton = jdbcJeton(a);
        FauxAgent fa = FauxAgent.connecter(port, jeton);
        ouverts.add(fa);
        fa.envoyer(new MessageAgent.Bonjour(a.getNom(), "1.0.0", 1, "21.0.5", "Linux", "hote", Instant.now(),
                List.of(), List.of(), avecCapacite ? List.of(CAPACITE) : List.of()));
        fa.attendre(MessageAgent.Bienvenue.class, DELAI);
        return fa;
    }

    /** Jeton en clair d'un agent créé par {@link #agentConnectable}. */
    private final java.util.Map<Long, String> jetons = new java.util.HashMap<>();

    private String jdbcJeton(Agent a) {
        return jetons.get(a.getId());
    }

    private Long agentConnectable() {
        AgentService.AgentCree c = agentService.creer("svc-" + SEQ.incrementAndGet() + "-" + System.nanoTime(), null, null, "test");
        jetons.put(c.agent().getId(), c.jeton());
        return c.agent().getId();
    }

    private static void sonder(String quoi, BooleanSupplier condition) throws InterruptedException {
        long fin = System.nanoTime() + DELAI.toNanos();
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() > fin) {
                fail("Délai dépassé : " + quoi);
            }
            TimeUnit.MILLISECONDS.sleep(10);
        }
    }

    // ------------------------------------------------------------------ règles

    @Test
    void demandePoseLaVersionEtEnvoieLOrdre() throws Exception {
        Long id = agentConnectable();
        FauxAgent fa = connecter(id, true);
        sonder("agent en ligne", () -> agentService.enLigne(relire(id)));
        String v = paquet();
        long avant = relire(id).getSuperviseurMajOrdreId();

        Agent a = superviseur.demanderMiseAJour(id, v, "alice");

        assertThat(a.getSuperviseurVersionCible()).isEqualTo(v);
        assertThat(a.getSuperviseurMajEtat()).isEqualTo(MajEtat.DEMANDEE);
        assertThat(a.getSuperviseurMajOrdreId()).isEqualTo(avant + 1);
        assertThat(a.getSuperviseurMajMessage()).isNull();
        MessageAgent.MajSuperviseur m = fa.attendre(MessageAgent.MajSuperviseur.class, DELAI);
        assertThat(m.ordreId()).isEqualTo(avant + 1);
        assertThat(m.version()).isEqualTo(v);
        assertThat(m.sha256()).isEqualTo("b".repeat(64));
        assertThat(m.taille()).isEqualTo(1234);
        assertThat(m.javaMinimum()).isEqualTo(17);
        // l'état de la cible AGENT n'est pas touché
        assertThat(a.getMajEtat()).isEqualTo(MajEtat.AUCUNE);
    }

    @Test
    void refuseUnAgentSansCapacite409() {
        Long id = agentEnLigne(null);
        String v = paquet();
        assertThatThrownBy(() -> superviseur.demanderMiseAJour(id, v, "alice"))
                .isInstanceOf(ConflictException.class).hasMessageContaining("mettre d'abord l'agent à jour");
        assertThat(relire(id).getSuperviseurMajEtat()).isEqualTo(MajEtat.AUCUNE);
    }

    @Test
    void refuseUnAgentHorsLigne409() {
        Long id = agentEnLigne(CAPACITE);
        jdbc.update("update agent set replique_connectee = null where id = ?", id);
        String v = paquet();
        assertThatThrownBy(() -> superviseur.demanderMiseAJour(id, v, "alice"))
                .isInstanceOf(ConflictException.class).hasMessageContaining("hors ligne");
    }

    @Test
    void versionInconnue404() {
        Long id = agentEnLigne(CAPACITE);
        assertThatThrownBy(() -> superviseur.demanderMiseAJour(id, "0.0.0-inconnue", "alice"))
                .isInstanceOf(ResourceNotFoundException.class);
    }

    @Test
    void deuxiemeDemandeEnCours409() {
        Long id = agentEnLigne(CAPACITE);
        String v = paquet();
        for (MajEtat commencee : List.of(MajEtat.TELECHARGEMENT, MajEtat.INSTALLATION, MajEtat.VERIFICATION)) {
            etat(id, "superviseur_maj_etat", commencee.name());
            long ordre = relire(id).getSuperviseurMajOrdreId();
            assertThatThrownBy(() -> superviseur.demanderMiseAJour(id, v, "alice"))
                    .isInstanceOf(ConflictException.class);
            assertThat(relire(id).getSuperviseurMajOrdreId()).isEqualTo(ordre);
        }
    }

    @Test
    void remplacementSeulementEnDemandee() {
        Long id = agentEnLigne(CAPACITE);
        String v1 = paquet();
        String v2 = paquet();
        superviseur.demanderMiseAJour(id, v1, "alice");
        long ordre = relire(id).getSuperviseurMajOrdreId();

        Agent a = superviseur.demanderMiseAJour(id, v2, "alice");

        assertThat(a.getSuperviseurVersionCible()).isEqualTo(v2);
        assertThat(a.getSuperviseurMajOrdreId()).isEqualTo(ordre + 1);
        // état terminal ou échec : une nouvelle demande est permise ; en cours : refusée (voir ci-dessus)
        etat(id, "superviseur_maj_etat", "ECHEC");
        assertThat(superviseur.demanderMiseAJour(id, v1, "alice").getSuperviseurMajEtat()).isEqualTo(MajEtat.DEMANDEE);
    }

    @Test
    void annulerSeulementEnDemandee() {
        Long id = agentEnLigne(CAPACITE);
        assertThatThrownBy(() -> superviseur.annuler(id, "alice")).isInstanceOf(ConflictException.class);
        superviseur.demanderMiseAJour(id, paquet(), "alice");
        long ordre = relire(id).getSuperviseurMajOrdreId();

        Agent a = superviseur.annuler(id, "alice");

        assertThat(a.getSuperviseurMajEtat()).isEqualTo(MajEtat.AUCUNE);
        assertThat(a.getSuperviseurVersionCible()).isNull();
        assertThat(a.getSuperviseurMajOrdreId()).isEqualTo(ordre + 1);
        etat(id, "superviseur_maj_etat", "INSTALLATION");
        assertThatThrownBy(() -> superviseur.annuler(id, "alice")).isInstanceOf(ConflictException.class);
    }

    @Test
    void abandonnerApresQuinzeMinutesOuHorsLigne() {
        Long id = agentEnLigne(CAPACITE);
        String v = paquet();
        // pas commencée : refus
        assertThatThrownBy(() -> superviseur.abandonner(id, "alice")).isInstanceOf(ConflictException.class);
        // commencée, agent en ligne, progrès récent : refus
        jdbc.update("update agent set superviseur_maj_etat = 'INSTALLATION', superviseur_version_cible = ?,"
                + " superviseur_maj_modifie_le = ? where id = ?", v, Timestamp.from(horloge.now().minusSeconds(60)), id);
        assertThatThrownBy(() -> superviseur.abandonner(id, "alice")).isInstanceOf(ConflictException.class);
        // plus de 15 minutes : permis
        jdbc.update("update agent set superviseur_maj_modifie_le = ? where id = ?",
                Timestamp.from(horloge.now().minus(Duration.ofMinutes(16))), id);
        long ordre = relire(id).getSuperviseurMajOrdreId();
        Agent a = superviseur.abandonner(id, "alice");
        assertThat(a.getSuperviseurMajEtat()).isEqualTo(MajEtat.ECHEC);
        assertThat(a.getSuperviseurMajMessage()).isEqualTo("abandonnée par alice");
        assertThat(a.getSuperviseurMajOrdreId()).isEqualTo(ordre + 1);
        // hors ligne, progrès récent : permis
        jdbc.update("update agent set superviseur_maj_etat = 'VERIFICATION', superviseur_maj_modifie_le = ?,"
                + " replique_connectee = null where id = ?", Timestamp.from(horloge.now()), id);
        assertThat(superviseur.abandonner(id, "alice").getSuperviseurMajEtat()).isEqualTo(MajEtat.ECHEC);
    }

    @Test
    void actionSansEffetNeChangeRien() {
        Long id = agentEnLigne(CAPACITE);
        String v = paquet();
        superviseur.demanderMiseAJour(id, v, "alice");
        long ordre = relire(id).getSuperviseurMajOrdreId();
        long audits = nbAudit(id);

        Agent a = superviseur.demanderMiseAJour(id, v, "alice");

        assertThat(a.getSuperviseurMajOrdreId()).isEqualTo(ordre);
        assertThat(nbAudit(id)).isEqualTo(audits);
    }

    /** Photo de ce qu'un refus ne doit pas toucher : ordres, audit de la cible, événements AGENT_UPDATED. */
    private record Photo(long ordreAgent, long ordreSuperviseur, long audits, long evenements) {
    }

    private Photo photo(Long id) {
        Agent a = relire(id);
        long audits = audit.findAll().stream().filter(x -> ("agent " + a.getNom()).equals(x.getTarget())).count();
        long evenements = jdbc.queryForObject(
                "select count(*) from realtime_event where type = 'AGENT_UPDATED' and agent_id = ?", Long.class, id);
        return new Photo(a.getMajOrdreId(), a.getSuperviseurMajOrdreId(), audits, evenements);
    }

    /** L'action est refusée en 409 et ne change ni ordre, ni audit, ni événement. */
    private void refuse(Long id, String message, org.assertj.core.api.ThrowableAssert.ThrowingCallable action)
            throws InterruptedException {
        Photo avant = photo(id);
        var verif = assertThatThrownBy(action).isInstanceOf(ConflictException.class);
        if (message != null) {
            verif.hasMessageContaining(message);
        }
        TimeUnit.MILLISECONDS.sleep(250); // laisse le temps à un événement émis par erreur d'atteindre l'outbox
        assertThat(photo(id)).isEqualTo(avant);
    }

    @Test
    void lesDeuxCiblesSontIndependantesEnDonneesMaisJamaisEnMemeTemps() throws Exception {
        // une demande en attente (DEMANDEE) d'une cible refuse déjà l'autre, dans les deux sens
        Long id = agentEnLigne(CAPACITE);
        presence(id);
        agentCible.demanderMiseAJour(id, paquet(), "alice");
        refuse(id, "l'autre service est en cours", () -> superviseur.demanderMiseAJour(id, paquet(), "alice"));
        assertThat(relire(id).getSuperviseurMajEtat()).isEqualTo(MajEtat.AUCUNE);
        agentCible.annulerMiseAJour(id, "alice");
        Agent a = superviseur.demanderMiseAJour(id, paquet(), "alice"); // après annuler : accepté
        assertThat(a.getSuperviseurMajEtat()).isEqualTo(MajEtat.DEMANDEE);
        assertThat(a.getMajEtat()).isEqualTo(MajEtat.AUCUNE); // données indépendantes
        refuse(id, "l'autre service est en cours", () -> agentCible.demanderMiseAJour(id, paquet(), "alice"));
        superviseur.annuler(id, "alice");
        assertThat(agentCible.demanderMiseAJour(id, paquet(), "alice").getMajEtat()).isEqualTo(MajEtat.DEMANDEE);

        // une mise à jour commencée d'une cible refuse l'autre (symétrique)
        Long x = agentEnLigne(CAPACITE);
        presence(x);
        etat(x, "maj_etat", "INSTALLATION");
        refuse(x, "l'autre service est en cours", () -> superviseur.demanderMiseAJour(x, paquet(), "alice"));
        assertThat(relire(x).getSuperviseurMajEtat()).isEqualTo(MajEtat.AUCUNE);

        Long y = agentEnLigne(CAPACITE);
        presence(y);
        etat(y, "superviseur_maj_etat", "VERIFICATION");
        refuse(y, "l'autre service est en cours", () -> agentCible.demanderMiseAJour(y, paquet(), "alice"));
        assertThat(relire(y).getMajEtat()).isEqualTo(MajEtat.AUCUNE);
    }

    private void presence(Long id) {
        jdbc.update("update agent set superviseur_dernier_contact = ?, superviseur_version = '1.0.0' where id = ?",
                Timestamp.from(horloge.now()), id);
    }

    @Test
    void actionsAdminRefuseesPendantUneMiseAJourDuSuperviseur() throws Exception {
        for (MajEtat etat : List.of(MajEtat.DEMANDEE, MajEtat.TELECHARGEMENT, MajEtat.INSTALLATION, MajEtat.VERIFICATION)) {
            Long id = agentEnLigne(CAPACITE);
            presence(id);
            etat(id, "superviseur_maj_etat", etat.name());
            refuse(id, null, () -> agentCible.desactiver(id, false, "alice"));
            refuse(id, null, () -> agentCible.desinstaller(id, false, false, "alice"));
            refuse(id, null, () -> agentCible.activer(id, "alice")); // même sur un agent déjà actif
            assertThat(relire(id).isActifSouhaite()).isTrue();
            assertThat(relire(id).isDesinstallationDemandee()).isFalse();
        }
    }

    @Test
    void demandeSuperviseurRefuseeApresDesinstallationOuSiDesactive() throws Exception {
        Long id = agentEnLigne(CAPACITE);
        presence(id);
        agentCible.desinstaller(id, false, false, "alice");
        refuse(id, "Désinstallation demandée", () -> superviseur.demanderMiseAJour(id, paquet(), "alice"));
        Long d = agentEnLigne(CAPACITE);
        presence(d);
        agentCible.desactiver(d, false, "alice");
        refuse(d, "désactivé", () -> superviseur.demanderMiseAJour(d, paquet(), "alice"));
    }

    @Test
    void livrerNEnvoieRienAUnAgentDesactiveOuADesinstaller() throws Exception {
        for (String colonne : List.of("actif_souhaite = false", "desinstallation_demandee = true")) {
            Long id = agentConnectable();
            FauxAgent fa = connecter(id, true);
            String v = paquet();
            jdbc.update("update agent set superviseur_maj_etat = 'DEMANDEE', superviseur_version_cible = ?,"
                    + " superviseur_maj_ordre_id = 4, " + colonne + " where id = ?", v, id);
            assertThat(livraison.livrer(id, false)).isFalse();
            assertThat(livraison.livrer(id, true)).isFalse();
            assertThat(fa.recus()).noneMatch(x -> x instanceof MessageAgent.MajSuperviseur);
        }
    }

    @Test
    void reinstallationReinitialiseLaCibleSuperviseur() throws Exception {
        Long id = agentConnectable();
        jdbc.update("update agent set desinstalle = true, actif_souhaite = false, superviseur_maj_etat = 'INSTALLATION',"
                + " superviseur_version_cible = ?, superviseur_maj_ordre_id = 9 where id = ?", paquet(), id);

        AgentService.AgentCree c = agentService.regenererJeton(id, "alice");
        Agent a = relire(id);
        assertThat(a.getSuperviseurMajEtat()).isEqualTo(MajEtat.AUCUNE);
        assertThat(a.getSuperviseurVersionCible()).isNull();
        assertThat(a.getSuperviseurMajMessage()).isNull();
        assertThat(a.getSuperviseurMajOrdreId()).isEqualTo(10);

        jetons.put(id, c.jeton());
        FauxAgent fa = connecter(id, true);
        // un BATTEMENT n'est traité qu'après l'accueil complet (renvoi de la reconnexion compris) : attente par condition
        java.time.Instant contact = relire(id).getDernierContact();
        sonder("accueil terminé", () -> {
            try {
                fa.battre(0);
                TimeUnit.MILLISECONDS.sleep(20);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
            return !java.util.Objects.equals(relire(id).getDernierContact(), contact);
        });
        assertThat(fa.recus()).noneMatch(x -> x instanceof MessageAgent.MajSuperviseur);
    }

    @Test
    void selectionMultipleDonneUnMotifParAgent() {
        Long bon = agentEnLigne(CAPACITE);
        Long sansCapacite = agentEnLigne(null);
        String v = paquet();

        List<SupervisionAdminController.ResultatMiseAJour> r = controleur.miseAJourSuperviseurMultiple(
                new SupervisionAdminController.MiseAJourMultipleRequest(List.of(bon, sansCapacite, 99_999_999L), v),
                "alice");

        assertThat(r).hasSize(3);
        assertThat(r.get(0).ok()).isTrue();
        assertThat(r.get(1).ok()).isFalse();
        assertThat(r.get(1).motif()).contains("mettre d'abord l'agent à jour");
        assertThat(r.get(2).ok()).isFalse();
        assertThat(r.get(2).motif()).isNotBlank();
        assertThat(relire(bon).getSuperviseurMajEtat()).isEqualTo(MajEtat.DEMANDEE);
    }

    @Test
    void auditSansJeton() {
        Long id = agentConnectable();
        jdbc.update("update agent set replique_connectee = ?, dernier_contact = ?, capacites = ? where id = ?",
                AUTRE_REPLIQUE, Timestamp.from(horloge.now()), CAPACITE, id);
        String jeton = jetons.get(id);
        assertThat(jeton).isNotBlank();
        String v = paquet();
        superviseur.demanderMiseAJour(id, v, "alice");
        superviseur.annuler(id, "alice");

        String nom = relire(id).getNom();
        var entrees = audit.findAll().stream()
                .filter(a -> ("agent " + nom).equals(a.getTarget()) && "UPDATE_SUPERVISOR_VERSION".equals(a.getAction()))
                .toList();
        assertThat(entrees).hasSize(2);
        assertThat(entrees.get(0).getDetails()).contains(v);
        assertThat(entrees).allSatisfy(e -> {
            assertThat(e.getWho()).isEqualTo("alice");
            assertThat(String.valueOf(e.getDetails())).doesNotContain(jeton);
            assertThat(String.valueOf(e.getTarget())).doesNotContain(jeton);
        });
    }

    // ------------------------------------------------------------------ livraison

    @Test
    void ordreRenvoyeUneSeuleFoisALaReconnexion() throws Exception {
        Long id = agentConnectable();
        String v = paquet();
        jdbc.update("update agent set superviseur_maj_etat = 'DEMANDEE', superviseur_version_cible = ?,"
                + " superviseur_maj_ordre_id = 7 where id = ?", v, id);

        FauxAgent fa = connecter(id, true);

        MessageAgent.MajSuperviseur m = fa.attendre(MessageAgent.MajSuperviseur.class, DELAI);
        assertThat(m.ordreId()).isEqualTo(7);
        assertThat(m.version()).isEqualTo(v);
        TimeUnit.MILLISECONDS.sleep(700); // l'événement AGENT_UPDATED de la connexion ne doit pas le renvoyer
        assertThat(fa.recus()).noneMatch(x -> x instanceof MessageAgent.MajSuperviseur);

        // état AUCUNE ou agent sans capacité : rien n'est renvoyé
        Long sans = agentConnectable();
        jdbc.update("update agent set superviseur_maj_etat = 'DEMANDEE', superviseur_version_cible = ?,"
                + " superviseur_maj_ordre_id = 3 where id = ?", v, sans);
        FauxAgent ancien = connecter(sans, false);
        TimeUnit.MILLISECONDS.sleep(500);
        assertThat(ancien.recus()).noneMatch(x -> x instanceof MessageAgent.MajSuperviseur);
        Long neuf = agentConnectable();
        FauxAgent aucune = connecter(neuf, true);
        TimeUnit.MILLISECONDS.sleep(500);
        assertThat(aucune.recus()).noneMatch(x -> x instanceof MessageAgent.MajSuperviseur);
    }

    /**
     * Deux répliques : l'agent est connecté ICI, la demande est faite sur l'autre (transaction commitée par l'autre,
     * puis ligne {@code AGENT_UPDATED} d'une autre origine dans l'outbox). La réplique qui tient la session envoie
     * l'ordre, une seule fois même si l'événement est vu deux fois.
     */
    @Test
    void ordreDemandeSurUneAutreReplicaEstEnvoyeParLaReplicaDeLaSession() throws Exception {
        Long id = agentConnectable();
        FauxAgent fa = connecter(id, true);
        String v = paquet();
        jdbc.update("update agent set superviseur_maj_etat = 'DEMANDEE', superviseur_version_cible = ?,"
                + " superviseur_maj_ordre_id = superviseur_maj_ordre_id + 1 where id = ?", v, id);
        long ordre = relire(id).getSuperviseurMajOrdreId();

        ecrireAgentUpdated(id);
        ecrireAgentUpdated(id);

        MessageAgent.MajSuperviseur m = fa.attendre(MessageAgent.MajSuperviseur.class, DELAI);
        assertThat(m.ordreId()).isEqualTo(ordre);
        assertThat(m.version()).isEqualTo(v);
        TimeUnit.MILLISECONDS.sleep(600);
        assertThat(fa.recus()).as("un seul envoi malgré deux événements").noneMatch(x -> x instanceof MessageAgent.MajSuperviseur);

        // une nouvelle demande (ordre suivant) est envoyée à son tour
        jdbc.update("update agent set superviseur_maj_ordre_id = superviseur_maj_ordre_id + 1 where id = ?", id);
        ecrireAgentUpdated(id);
        assertThat(fa.attendre(MessageAgent.MajSuperviseur.class, DELAI).ordreId()).isEqualTo(ordre + 1);
    }

    /** Agent connecté sur l'autre réplique : rien n'est envoyé ici, l'événement part dans l'outbox pour elle. */
    @Test
    void agentConnecteAilleursLaDemandePublieUnEvenementPourLAutreReplique() throws Exception {
        Long id = agentEnLigne(CAPACITE);
        long avant = jdbc.queryForObject("select count(*) from realtime_event where type = 'AGENT_UPDATED' and agent_id = ?",
                Long.class, id);

        superviseur.demanderMiseAJour(id, paquet(), "alice");

        sonder("événement AGENT_UPDATED dans l'outbox", () -> jdbc.queryForObject(
                "select count(*) from realtime_event where type = 'AGENT_UPDATED' and agent_id = ?", Long.class, id) > avant);
    }

    private void ecrireAgentUpdated(Long id) {
        jdbc.update("insert into realtime_event (origin, type, chain_id, agent_id, created_at)"
                + " values (?, 'AGENT_UPDATED', null, ?, ?)", AUTRE_REPLIQUE, id, Timestamp.from(Instant.now()));
    }
}
