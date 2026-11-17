package com.homelab.app.agent;

import com.homelab.app.repository.AgentRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** Décision d'ouverture de session : conflit, agent inconnu, et nouvel essai si la session vivante vient de se fermer. */
@SpringBootTest
class OuvertureSessionTest {

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired AgentService service;
    @Autowired AgentRepository agents;
    @Autowired JdbcTemplate jdbc;

    /** Dépôt réel enveloppé : compte les ouvertures, note les textes passés, exécute un effet après la 1re ouverture. */
    private static final class Espion {
        final AtomicInteger ouvertures = new AtomicInteger();
        final List<String> textes = new ArrayList<>();
        Runnable apresPremiereOuverture = () -> { };

        AgentRepository envelopper(AgentRepository reel) {
            return (AgentRepository) Proxy.newProxyInstance(getClass().getClassLoader(),
                    new Class<?>[]{AgentRepository.class}, (p, m, args) -> {
                        if (args != null) {
                            for (Object a : args) {
                                if (a instanceof String t) {
                                    textes.add(t);
                                }
                            }
                        }
                        try {
                            Object r = m.invoke(reel, args);
                            if (m.getName().equals("ouvrirSession") && ouvertures.incrementAndGet() == 1) {
                                apresPremiereOuverture.run();
                            }
                            return r;
                        } catch (InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });
        }
    }

    private record Cree(Long id, String empreinte) {
    }

    private Cree creer() {
        AgentService.AgentCree c = service.creer("ouv-" + SEQ.incrementAndGet() + "-" + System.nanoTime(), null, null, "test");
        return new Cree(c.agent().getId(), c.agent().getJetonEmpreinte());
    }

    private static OuvertureSession.Demande demande(Cree a, String instance, String sessionId) {
        Instant maintenant = Instant.now();
        return new OuvertureSession.Demande(a.id(), a.empreinte(), "1.0", 1, "hote", "Linux", "21", "rep-1",
                sessionId, maintenant, null, instance, maintenant.minusSeconds(30));
    }

    private void ageSession(Cree a, long secondes) {
        jdbc.update("update agent set dernier_contact = ? where id = ?",
                Timestamp.from(Instant.now().minusSeconds(secondes)), a.id());
    }

    @Test
    void conflitSiLaSessionVivanteDUneAutreInstanceReste() {
        Cree a = creer();
        Espion e = new Espion();
        OuvertureSession o = new OuvertureSession(e.envelopper(agents));
        assertThat(o.ouvrir(demande(a, "A", "s1")).type()).isEqualTo(OuvertureSession.Type.OUVERTE);

        OuvertureSession.Issue issue = o.ouvrir(demande(a, "B", "s2"));
        assertThat(issue.type()).isEqualTo(OuvertureSession.Type.CONFLIT);
        assertThat(issue.relu().getSessionId()).isEqualTo("s1");
        assertThat(e.ouvertures.get()).as("1 + 1 essai, sans nouvel essai").isEqualTo(2);
    }

    @Test
    void nouvelEssaiSiLaSessionVivanteSeFermeEntreLUpdateEtLaRelecture() {
        Cree a = creer();
        Espion e = new Espion();
        OuvertureSession o = new OuvertureSession(e.envelopper(agents));
        assertThat(o.ouvrir(demande(a, "A", "s1")).type()).isEqualTo(OuvertureSession.Type.OUVERTE);
        e.ouvertures.set(0);
        // la session de A disparaît juste après le premier UPDATE (refusé), avant la relecture
        e.apresPremiereOuverture = () -> ageSession(a, 120);

        OuvertureSession.Issue issue = o.ouvrir(demande(a, "B", "s2"));
        assertThat(issue.type()).isEqualTo(OuvertureSession.Type.OUVERTE);
        assertThat(e.ouvertures.get()).isEqualTo(2);
        assertThat(jdbc.queryForObject("select session_instance from agent where id = ?", String.class, a.id()))
                .isEqualTo("B");
    }

    @Test
    void agentInconnuOuJetonRegenere() {
        Cree a = creer();
        OuvertureSession o = new OuvertureSession(agents);
        OuvertureSession.Demande d = new OuvertureSession.Demande(a.id(), "autre-empreinte", "1.0", 1, "h", "Linux",
                "21", "rep-1", "s1", Instant.now(), null, "A", Instant.now().minusSeconds(30));
        assertThat(o.ouvrir(d).type()).isEqualTo(OuvertureSession.Type.INCONNU);
    }

    @Test
    void aucunTexteAvecCaractereNulNEstPasseAuDepot() {
        Cree a = creer();
        Espion e = new Espion();
        OuvertureSession o = new OuvertureSession(e.envelopper(agents));
        o.ouvrir(demande(a, null, "s1"));
        o.ouvrir(demande(a, "A", "s2"));
        o.ouvrir(demande(a, "B", "s3"));
        assertThat(e.textes).isNotEmpty().noneMatch(t -> t.indexOf('\u0000') >= 0);
    }
}
