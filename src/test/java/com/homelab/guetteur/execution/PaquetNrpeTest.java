package com.homelab.guetteur.execution;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

class PaquetNrpeTest {

    private static long crc(byte[] paquet) {
        var copie = paquet.clone();
        ByteBuffer.wrap(copie).putInt(4, 0);
        var crc = new CRC32();
        crc.update(copie);
        return crc.getValue();
    }

    /** Une réponse telle que l'envoie un démon NRPE : version 2, type 2, CRC32 calculé CRC à zéro. */
    private static byte[] reponse(int code, String texte) {
        var b = ByteBuffer.allocate(PaquetNrpe.TAILLE);
        b.putShort((short) 2).putShort((short) 2).putInt(0).putShort((short) code);
        b.put(texte.getBytes(StandardCharsets.UTF_8));
        b.putInt(4, (int) crc(b.array()));
        return b.array();
    }

    @Test
    void laRequeteFait1036OctetsAvecEnTeteEtCrc() {
        byte[] requete = PaquetNrpe.requete("check_load");
        var b = ByteBuffer.wrap(requete);
        assertEquals(1036, requete.length);
        assertEquals(2, b.getShort(0), "version 2");
        assertEquals(1, b.getShort(2), "type requête");
        assertEquals((int) crc(requete), b.getInt(4), "CRC32 calculé avec le champ CRC à zéro");
        assertEquals("check_load", new String(requete, 10, 10, StandardCharsets.UTF_8));
        assertEquals(0, requete[20], "le texte est terminé par un octet nul");
    }

    @Test
    void laReponseDonneLeCodeEtLeTexteJusquAuPremierOctetNul() throws IOException {
        var lue = PaquetNrpe.lire(reponse(1, "LOAD WARNING | load1=2.3"));
        assertEquals(1, lue.code());
        assertEquals("LOAD WARNING | load1=2.3", lue.texte());
    }

    @Test
    void uneReponseAuCrcFauxEstRefusee() {
        byte[] paquet = reponse(0, "OK");
        paquet[12] ^= 1;
        var erreur = assertThrows(IOException.class, () -> PaquetNrpe.lire(paquet));
        assertEquals("CHECK_NRPE: Response packet had invalid CRC32.", erreur.getMessage());
    }

    @Test
    void unPaquetQuiNEstPasUneReponseV2EstRefuse() {
        byte[] requete = PaquetNrpe.requete("check_load");
        assertThrows(IOException.class, () -> PaquetNrpe.lire(requete), "type requête au lieu de réponse");
        assertThrows(IOException.class, () -> PaquetNrpe.lire(new byte[10]), "trop court");
    }

    @Test
    void uneCommandeTropLongueEstRefuseeAvantEnvoi() {
        assertThrows(IllegalArgumentException.class, () -> PaquetNrpe.requete("x".repeat(1024)));
    }

    @Test
    void laRequeteNEstPasModifieeParLaLecture() throws IOException {
        byte[] paquet = reponse(2, "CRITICAL");
        byte[] avant = paquet.clone();
        PaquetNrpe.lire(paquet);
        assertArrayEquals(avant, paquet);
    }
}
