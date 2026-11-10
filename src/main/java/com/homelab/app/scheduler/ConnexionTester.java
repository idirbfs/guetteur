package com.homelab.app.scheduler;

import com.homelab.app.domain.Connexion;
import com.homelab.app.scheduler.run.executors.MessageExecutor;
import com.homelab.app.scheduler.run.executors.EmailExecutor;
import com.homelab.app.scheduler.run.executors.SqlScriptExecutor;
import com.homelab.app.scheduler.run.executors.SshExecutor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

/** Teste une connexion sans lancer de job ; un type dont le drapeau est coupé le signale au lieu d'échouer. */
@Service
public class ConnexionTester {

    /** Issue d'un test : jamais de valeur de secret dans {@code message}. */
    public record Resultat(boolean ok, String message) {
    }

    private final ObjectProvider<SqlScriptExecutor> sql;
    private final ObjectProvider<SshExecutor> ssh;
    private final ObjectProvider<MessageExecutor> message;
    private final ObjectProvider<EmailExecutor> email;

    public ConnexionTester(ObjectProvider<SqlScriptExecutor> sql, ObjectProvider<SshExecutor> ssh,
                           ObjectProvider<MessageExecutor> message, ObjectProvider<EmailExecutor> email) {
        this.sql = sql;
        this.ssh = ssh;
        this.message = message;
        this.email = email;
    }

    public Resultat tester(Connexion connexion) {
        switch (connexion.getType()) {
            case JDBC -> {
                SqlScriptExecutor executeur = sql.getIfAvailable();
                return executeur != null ? executeur.tester(connexion)
                        : new Resultat(false, "Type désactivé : scheduler.sql.enabled");
            }
            case SSH -> {
                SshExecutor executeur = ssh.getIfAvailable();
                return executeur != null ? executeur.tester(connexion)
                        : new Resultat(false, "Type désactivé : scheduler.ssh.enabled");
            }
            case KAFKA -> {
                MessageExecutor executeur = message.getIfAvailable();
                return executeur != null ? executeur.tester(connexion)
                        : new Resultat(false, "Type désactivé : scheduler.message.enabled");
            }
            case SMTP -> {
                EmailExecutor executeur = email.getIfAvailable();
                return executeur != null ? executeur.tester(connexion)
                        : new Resultat(false, "Type désactivé : scheduler.email.enabled");
            }
            default -> throw new IllegalStateException("Type de connexion inconnu : " + connexion.getType());
        }
    }
}
