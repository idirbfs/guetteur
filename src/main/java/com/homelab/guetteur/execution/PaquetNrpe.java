package com.homelab.guetteur.execution;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;

/**
 * Paquet NRPE version 2 : 1036 octets, dans les deux sens (2 de version, 2 de type, 4 de CRC32, 2 de code retour,
 * 1024 de texte, 2 d'alignement). Le CRC32 couvre le paquet entier, champ CRC à zéro.
 */
final class PaquetNrpe {

    static final int TAILLE = 1036;
    static final int TEXTE_MAX = 1023;
    private static final int VERSION = 2;
    private static final int REQUETE = 1;
    private static final int REPONSE = 2;
    private static final int DEBUT_TEXTE = 10;
    private static final int CHAMP_CRC = 4;

    record Reponse(int code, String texte) {
    }

    private PaquetNrpe() {
    }

    /** « commande!argument!argument » ; au plus 1023 octets, l'octet nul final étant réservé. */
    static byte[] requete(String commande) {
        byte[] texte = commande.getBytes(StandardCharsets.UTF_8);
        if (texte.length > TEXTE_MAX) {
            throw new IllegalArgumentException("commande NRPE trop longue : " + texte.length + " octets, 1023 au plus");
        }
        var b = ByteBuffer.allocate(TAILLE);
        b.putShort((short) VERSION).putShort((short) REQUETE).putInt(0).putShort((short) 0);
        b.put(texte);
        b.putInt(CHAMP_CRC, (int) crc(b.array()));
        return b.array();
    }

    static Reponse lire(byte[] paquet) throws IOException {
        if (paquet.length != TAILLE) {
            throw new IOException("CHECK_NRPE: Receive buffer is " + paquet.length + " bytes, " + TAILLE + " expected.");
        }
        var b = ByteBuffer.wrap(paquet);
        if (b.getShort(2) != REPONSE) {
            throw new IOException("CHECK_NRPE: Response packet type is " + b.getShort(2) + ", not a response.");
        }
        if (b.getInt(CHAMP_CRC) != (int) crc(paquet)) {
            throw new IOException("CHECK_NRPE: Response packet had invalid CRC32.");
        }
        int fin = DEBUT_TEXTE;
        while (fin < DEBUT_TEXTE + 1024 && paquet[fin] != 0) {
            fin++;
        }
        return new Reponse(b.getShort(8), new String(paquet, DEBUT_TEXTE, fin - DEBUT_TEXTE, StandardCharsets.UTF_8));
    }

    private static long crc(byte[] paquet) {
        var copie = paquet.clone();
        ByteBuffer.wrap(copie).putInt(CHAMP_CRC, 0);
        var crc = new CRC32();
        crc.update(copie);
        return crc.getValue();
    }
}
