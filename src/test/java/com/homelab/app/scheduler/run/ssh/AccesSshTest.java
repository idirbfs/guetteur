package com.homelab.app.scheduler.run.ssh;

import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.support.ServeurSftpDeTest;
import org.apache.sshd.client.session.ClientSession;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.net.ServerSocket;
import java.nio.file.Path;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Ouverture d'une session SSH vérifiée : empreinte obligatoire, authentification, erreurs permanentes ou transitoires. */
class AccesSshTest {

    private static final String MDP = "tr0p-secret";

    @TempDir Path temp;
    private ServeurSftpDeTest serveur;

    @BeforeEach
    void demarrer() throws Exception {
        serveur = new ServeurSftpDeTest(temp.resolve("srv"), MDP);
    }

    @AfterEach
    void arreter() throws Exception {
        serveur.close();
    }

    private Connexion connexion(int port) {
        Connexion c = new Connexion();
        c.setType(ConnexionType.SSH);
        c.setHost("127.0.0.1");
        c.setPort(port);
        c.setUsername(ServeurSftpDeTest.UTILISATEUR);
        return c;
    }

    @Test
    void ouvreUneSessionAuthentifieeEtLaFerme() throws Exception {
        AtomicReference<ClientSession> vue = new AtomicReference<>();
        AccesSsh.Cible cible = new AccesSsh.Cible(connexion(serveur.port()), serveur.empreinte(), false, MDP);
        try (AccesSsh.Ouverte ouverte = AccesSsh.ouvrir(cible, 10, vue::set)) {
            assertThat(ouverte.session().isAuthenticated()).isTrue();
            assertThat(vue.get()).isSameAs(ouverte.session()); // la session est annonçable avant l'authentification
        }
        assertThat(vue.get().isOpen()).isFalse();
    }

    @Test
    void mauvaiseEmpreinteEstUneErreurPermanente() {
        AccesSsh.Cible cible = new AccesSsh.Cible(connexion(serveur.port()),
                "SHA256:AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA", false, MDP);
        assertThatThrownBy(() -> AccesSsh.ouvrir(cible, 10, s -> { }))
                .isInstanceOf(AccesSsh.RefusPermanent.class)
                .hasMessageContaining("Empreinte de clé d'hôte inattendue")
                // l'empreinte publique présentée par le serveur est donnée : on voit tout de suite quelle valeur configurer
                .hasMessageContaining("reçue " + serveur.empreinte())
                .hasMessageContaining("attendue SHA256:AAAA");
    }

    @Test
    void motDePasseRefuseEstUneErreurPermanenteSansLeSecret() {
        AccesSsh.Cible cible = new AccesSsh.Cible(connexion(serveur.port()), serveur.empreinte(), false, "mauvais-mdp");
        assertThatThrownBy(() -> AccesSsh.ouvrir(cible, 10, s -> { }))
                .isInstanceOf(AccesSsh.RefusPermanent.class)
                .hasMessageContaining("Authentification refusée")
                .hasMessageNotContaining("mauvais-mdp");
    }

    @Test
    void serveurInjoignableEstUneErreurTransitoire() throws Exception {
        int portFerme;
        try (ServerSocket s = new ServerSocket(0)) {
            portFerme = s.getLocalPort();
        }
        AccesSsh.Cible cible = new AccesSsh.Cible(connexion(portFerme), serveur.empreinte(), false, MDP);
        assertThatThrownBy(() -> AccesSsh.ouvrir(cible, 5, s -> { }))
                .isNotInstanceOf(AccesSsh.RefusPermanent.class);
    }
}
