package com.homelab.app.support;

import com.homelab.app.scheduler.run.executors.SshExecutor;
import org.apache.sshd.common.file.virtualfs.VirtualFileSystemFactory;
import org.apache.sshd.server.Environment;
import org.apache.sshd.server.ExitCallback;
import org.apache.sshd.server.SshServer;
import org.apache.sshd.server.channel.ChannelSession;
import org.apache.sshd.server.command.Command;
import org.apache.sshd.server.subsystem.SubsystemFactory;
import org.apache.sshd.server.keyprovider.SimpleGeneratorHostKeyProvider;
import org.apache.sshd.sftp.server.SftpSubsystemFactory;

import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.function.BiPredicate;

/**
 * Serveur SSH embarqué (Apache MINA SSHD) avec sous-système SFTP confiné à un répertoire temporaire : cible des tests
 * SFTP et FILE_WATCH distant. Authentification par mot de passe uniquement ; empreinte de la clé d'hôte exposée.
 */
public final class ServeurSftpDeTest implements AutoCloseable {

    public static final String UTILISATEUR = "scheduler";

    private final SshServer serveur;
    private final Path racine;
    private final String empreinte;
    private volatile BiPredicate<String, String> authentification;

    public ServeurSftpDeTest(Path racine, String motDePasse) throws Exception {
        this.racine = Files.createDirectories(racine);
        this.authentification = (utilisateur, mdp) -> UTILISATEUR.equals(utilisateur) && motDePasse.equals(mdp);
        serveur = SshServer.setUpDefaultServer();
        serveur.setPort(0);
        SimpleGeneratorHostKeyProvider cles = new SimpleGeneratorHostKeyProvider();
        serveur.setKeyPairProvider(cles);
        serveur.setPasswordAuthenticator((utilisateur, mdp, session) -> authentification.test(utilisateur, mdp));
        serveur.setFileSystemFactory(new VirtualFileSystemFactory(this.racine));
        serveur.setSubsystemFactories(List.of(new SftpSubsystemFactory()));
        serveur.start();
        empreinte = SshExecutor.empreinte(cles.loadKeys(null).iterator().next().getPublic());
    }

    /** Remplace la règle d'authentification (ex. pour ralentir l'authentification dans un test d'abort). */
    public void authentification(BiPredicate<String, String> regle) {
        this.authentification = regle;
    }

    /**
     * Remplace le sous-système SFTP par un sous-système qui accepte le canal puis ne répond jamais : le client reste
     * bloqué en attente de la version du protocole (délai global et abort des tests).
     */
    public void bloquerSftp() {
        serveur.setSubsystemFactories(List.of(new SubsystemFactory() {
            @Override
            public String getName() {
                return "sftp";
            }

            @Override
            public Command createSubsystem(ChannelSession canal) {
                return new Command() {
                    @Override
                    public void setInputStream(InputStream in) { }

                    @Override
                    public void setOutputStream(OutputStream out) { }

                    @Override
                    public void setErrorStream(OutputStream err) { }

                    @Override
                    public void setExitCallback(ExitCallback callback) { }

                    @Override
                    public void start(ChannelSession canal, Environment env) { }

                    @Override
                    public void destroy(ChannelSession canal) { }
                };
            }
        }));
    }

    /** Nombre de sessions SSH actuellement ouvertes sur le serveur (vérifie que le client ferme tout). */
    public int sessionsActives() {
        return serveur.getActiveSessions().size();
    }

    public int port() {
        return serveur.getPort();
    }

    /** Empreinte {@code SHA256:…} de la clé d'hôte. */
    public String empreinte() {
        return empreinte;
    }

    /** Répertoire local qui est la racine « / » vue par les clients SFTP. */
    public Path racine() {
        return racine;
    }

    @Override
    public void close() throws Exception {
        serveur.stop(true);
    }
}
