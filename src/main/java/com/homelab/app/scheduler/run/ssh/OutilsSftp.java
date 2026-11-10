package com.homelab.app.scheduler.run.ssh;

import org.apache.sshd.sftp.client.SftpClient;
import org.apache.sshd.sftp.common.SftpConstants;
import org.apache.sshd.sftp.common.SftpException;

import java.io.IOException;
import java.util.concurrent.TimeoutException;

/** Petits outils communs aux exécuteurs SFTP et FILE_WATCH distant. */
public final class OutilsSftp {

    private OutilsSftp() {
    }

    /** Attributs du chemin distant, {@code null} s'il n'existe pas ; toute autre erreur est propagée. */
    public static SftpClient.Attributes statOuNull(SftpClient sftp, String chemin) throws IOException {
        try {
            return sftp.stat(chemin);
        } catch (SftpException e) {
            if (e.getStatus() == SftpConstants.SSH_FX_NO_SUCH_FILE
                    || e.getStatus() == SftpConstants.SSH_FX_NO_SUCH_PATH) {
                return null;
            }
            throw e;
        }
    }

    /** Un nom de fichier distant est une donnée non fiable : pas de caractère de contrôle dans la sortie. */
    public static String assainir(String nom) {
        StringBuilder s = new StringBuilder(nom.length());
        nom.chars().forEach(c -> s.append(c < 0x20 || c == 0x7f ? '?' : (char) c));
        return s.toString();
    }

    /** Ferme sans lever : la session est fermée juste après, une fermeture en échec ne change pas l'issue. */
    public static void fermerSilencieusement(SftpClient sftp) {
        if (sftp == null) {
            return;
        }
        try {
            sftp.close();
        } catch (Exception e) {
            // ignoré, voir ci-dessus
        }
    }

    /** Vrai si une cause de l'exception est un délai d'attente expiré (connexion ou authentification). */
    public static boolean causeDeDelai(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof TimeoutException) {
                return true;
            }
        }
        return false;
    }
}
