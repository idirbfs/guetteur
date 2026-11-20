package com.homelab.app.scheduler.run.ssh;

import com.homelab.app.web.RequeteInvalide;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.scheduler.ConnexionService;
import com.homelab.app.scheduler.secrets.SecretProvider;
import org.apache.sshd.client.SshClient;
import org.apache.sshd.client.future.AuthFuture;
import org.apache.sshd.client.session.ClientSession;
import org.apache.sshd.common.NamedResource;
import org.apache.sshd.common.SshConstants;
import org.apache.sshd.common.SshException;
import org.apache.sshd.common.config.keys.KeyUtils;
import org.apache.sshd.common.util.security.SecurityUtils;
import org.springframework.stereotype.Component;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyPair;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Accès aux machines SSH, partagé par les exécuteurs SSH, SFTP et FILE_WATCH distant : résolution de la connexion
 * (dans l'application du job), contrôle d'usage, lecture du secret, puis ouverture d'une session dont la clé d'hôte
 * est vérifiée par empreinte (jamais d'acceptation aveugle).
 *
 * <p>Les erreurs qu'un nouvel essai ne corrigera pas (empreinte inattendue, authentification refusée) sont des
 * {@link RefusPermanent} ; les autres (réseau, délai) sont transitoires.
 */
@Component
public class AccesSsh {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** Ce qu'il faut pour ouvrir une session : connexion contrôlée, empreinte attendue, mode d'authentification, secret. */
    public record Cible(Connexion connexion, String empreinteAttendue, boolean parCle, String secret) {
    }

    /** Erreur qu'un nouvel essai ne corrigera pas : empreinte d'hôte inattendue ou authentification refusée. */
    public static final class RefusPermanent extends IllegalStateException {
        public RefusPermanent(String message) {
            super(message);
        }
    }

    /** Session ouverte et client qui la porte ; {@link #close()} ferme les deux, sans lever d'exception. */
    public static final class Ouverte implements AutoCloseable {
        private final SshClient client;
        private final ClientSession session;

        private Ouverte(SshClient client, ClientSession session) {
            this.client = client;
            this.session = session;
        }

        public ClientSession session() {
            return session;
        }

        @Override
        public void close() {
            try {
                session.close(true);
            } finally {
                client.stop();
            }
        }
    }

    private final ConnexionService connexions;
    private final SecretProvider secrets;

    public AccesSsh(ConnexionService connexions, SecretProvider secrets) {
        this.connexions = connexions;
        this.secrets = secrets;
    }

    /**
     * Connexion SSH nommée de l'environnement de la chaîne du run, contrôlée puis son secret lu. N'ouvre AUCUNE connexion : l'appelant doit
     * ajouter {@link Cible#secret()} aux secrets à masquer avant {@link #ouvrir}.
     *
     * @throws IllegalArgumentException connexion introuvable, d'un autre type ou non conforme
     * @throws com.homelab.app.scheduler.secrets.SecretIntrouvableException référence de secret sans valeur
     */
    public Cible preparer(com.homelab.app.domain.Run run, String nom) {
        Connexion connexion = connexions.resoudre(run, nom);
        if (connexion.getType() != ConnexionType.SSH) {
            throw new RequeteInvalide("La connexion « " + nom + " » n'est pas de type SSH");
        }
        return preparer(connexion);
    }

    /** Idem pour une connexion déjà chargée (test de connexion). */
    public Cible preparer(Connexion connexion) {
        connexions.verifierPourUsage(connexion); // options saines, secret propre à l'environnement, AVANT de le lire
        try {
            JsonNode options = MAPPER.readTree(connexion.getOptions());
            String attendue = options.path("hostKeySha256").asText("");
            boolean parCle = "KEY".equalsIgnoreCase(options.path("auth").asText("PASSWORD"));
            String secret = connexion.getSecretRef() == null || connexion.getSecretRef().isBlank()
                    ? null : secrets.resolve(connexion.getSecretRef());
            return new Cible(connexion, attendue, parCle, secret);
        } catch (IOException e) {
            throw new RequeteInvalide("Options de connexion illisibles");
        }
    }

    /**
     * Connecte (délai {@code delaiSecondes} pour l'ensemble connexion + authentification) et authentifie. L'appelant
     * ferme la session. {@code apresConnexion} reçoit la session dès qu'elle existe, AVANT l'authentification : un
     * abort peut ainsi la fermer pendant une authentification lente.
     *
     * @throws RefusPermanent empreinte d'hôte inattendue ou authentification refusée
     */
    public static Ouverte ouvrir(Cible cible, int delaiSecondes, Consumer<ClientSession> apresConnexion)
            throws Exception {
        Connexion connexion = cible.connexion();
        AtomicBoolean empreinteRefusee = new AtomicBoolean();
        java.util.concurrent.atomic.AtomicReference<String> empreinteRecue = new java.util.concurrent.atomic.AtomicReference<>();
        SshClient client = SshClient.setUpDefaultClient();
        client.setServerKeyVerifier((session, adresse, cleHote) -> {
            String recue = KeyUtils.getFingerPrint(cleHote);
            boolean ok = cible.empreinteAttendue().equals(recue);
            if (!ok) {
                empreinteRecue.set(recue);
                empreinteRefusee.set(true);
            }
            return ok;
        });
        client.start();
        ClientSession session = null;
        try {
            long echeance = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(1, delaiSecondes));
            int port = connexion.getPort() != null ? connexion.getPort() : 22;
            session = client.connect(connexion.getUsername(), connexion.getHost(), port)
                    .verify(restant(echeance), TimeUnit.MILLISECONDS).getSession();
            apresConnexion.accept(session);
            if (cible.parCle()) {
                for (KeyPair paire : SecurityUtils.loadKeyPairIdentities(session, NamedResource.ofName("cle"),
                        new ByteArrayInputStream((cible.secret() == null ? "" : cible.secret())
                                .getBytes(StandardCharsets.UTF_8)), null)) {
                    session.addPublicKeyIdentity(paire);
                }
            } else if (cible.secret() != null) {
                session.addPasswordIdentity(cible.secret());
            }
            authentifier(session, connexion, restant(echeance));
            return new Ouverte(client, session);
        } catch (Exception e) {
            if (session != null) {
                session.close(true);
            }
            client.stop();
            // la clé d'hôte est contrôlée pendant l'échange de clés : l'échec peut surgir à la connexion comme à
            // l'authentification ; dans tous les cas rien n'a été envoyé au serveur
            if (empreinteRefusee.get()) {
                // les empreintes sont publiques (jamais un secret) : les donner évite de deviner la valeur à configurer
                throw new RefusPermanent("Empreinte de clé d'hôte inattendue pour " + connexion.getHost() + " : reçue "
                        + empreinteRecue.get() + ", attendue " + cible.empreinteAttendue());
            }
            throw e;
        }
    }

    private static void authentifier(ClientSession session, Connexion connexion, long delaiMs) throws IOException {
        AuthFuture futur = session.auth();
        try {
            futur.verify(delaiMs, TimeUnit.MILLISECONDS);
        } catch (SshException e) {
            if (e.getDisconnectCode() == SshConstants.SSH2_DISCONNECT_NO_MORE_AUTH_METHODS_AVAILABLE) {
                // message sans le secret : celui de MINA reste générique, on ne le reprend pas
                throw new RefusPermanent("Authentification refusée pour " + connexion.getUsername() + "@"
                        + connexion.getHost());
            }
            throw e;
        }
    }

    private static long restant(long echeanceNanos) {
        long ms = TimeUnit.NANOSECONDS.toMillis(echeanceNanos - System.nanoTime());
        return Math.max(1, ms);
    }
}
