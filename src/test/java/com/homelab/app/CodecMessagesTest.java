package com.homelab.app;

import com.homelab.app.agent.protocole.CodecMessages;
import com.homelab.app.agent.protocole.CodecMessages.MessageInvalide;
import com.homelab.app.agent.protocole.MessageAgent;
import com.homelab.app.agent.protocole.MessageAgent.Acquitte;
import com.homelab.app.agent.protocole.MessageAgent.Arreter;
import com.homelab.app.agent.protocole.MessageAgent.Battement;
import com.homelab.app.agent.protocole.MessageAgent.Bienvenue;
import com.homelab.app.agent.protocole.MessageAgent.Bonjour;
import com.homelab.app.agent.protocole.MessageAgent.Demarre;
import com.homelab.app.agent.protocole.MessageAgent.Fini;
import com.homelab.app.agent.protocole.MessageAgent.Lancer;
import com.homelab.app.agent.protocole.MessageAgent.Recu;
import com.homelab.app.agent.protocole.MessageAgent.Refus;
import com.homelab.app.agent.protocole.MessageAgent.Suspension;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Codec des messages du protocole agent (v1). Les chaînes {@code *_REFERENCE} sont le CONTRAT PARTAGÉ avec le projet
 * de l'agent : son propre test copie ces mêmes littéraux. Ne les modifier qu'en changeant la version du protocole.
 * Les champs nuls sont écrits explicitement ({@code "motif":null}), dans l'ordre fixe de la spécification.
 */
class CodecMessagesTest {

    private static final String LANCEMENT = "3f2b8c1e-5d4a-4e7b-9a10-2c6d8e0f1a23";
    private static final String AUTRE_LANCEMENT = "9b1d7a40-62c3-4f58-8e21-7a5c3d9e4b10";
    private static final Instant T0 = Instant.parse("2026-11-14T10:00:00Z");

    /** BONJOUR de référence : un lancement en cours, un résultat non acquitté (motif nul) dans {@code resultats}. */
    static final String BONJOUR_REFERENCE = "{\"type\":\"BONJOUR\",\"nom\":\"srv-batch-01\",\"version\":\"1.0.0\","
            + "\"protocole\":1,\"java\":\"21.0.5\",\"os\":\"Linux 6.8.0\",\"hote\":\"srv-batch-01.homelab.local\","
            + "\"ts\":\"2026-11-14T10:00:00Z\",\"enCours\":[\"" + LANCEMENT + "\"],"
            + "\"resultats\":[{\"type\":\"FINI\",\"lancementId\":\"" + AUTRE_LANCEMENT + "\",\"code\":0,"
            + "\"ts\":\"2026-11-14T09:59:58Z\",\"finSortie\":\"ok\",\"motif\":null}]}";

    /** FINI de référence avec un motif. */
    static final String FINI_REFERENCE = "{\"type\":\"FINI\",\"lancementId\":\"" + LANCEMENT + "\",\"code\":-1,"
            + "\"ts\":\"2026-11-14T10:05:30.250Z\",\"finSortie\":\"ligne 1\\nligne 2 é\",\"motif\":\"DELAI\"}";

    /** FINI de référence sans motif (cas normal : le code retour décide). */
    static final String FINI_SANS_MOTIF_REFERENCE = "{\"type\":\"FINI\",\"lancementId\":\"" + LANCEMENT + "\",\"code\":2,"
            + "\"ts\":\"2026-11-14T10:05:30Z\",\"finSortie\":\"échec\",\"motif\":null}";

    /** LANCER de référence (l'ordre des variables est celui de l'insertion). */
    static final String LANCER_REFERENCE = "{\"type\":\"LANCER\",\"lancementId\":\"" + LANCEMENT + "\",\"runId\":42,"
            + "\"script\":\"/opt/scripts/sauvegarde.sh\",\"args\":[\"--complet\",\"a b\"],"
            + "\"variables\":{\"ENV\":\"prod\",\"MOT_DE_PASSE\":\"s3cr3t\"},\"timeoutSeconds\":3600}";

    private static Fini finiSansMotif() {
        return new Fini(AUTRE_LANCEMENT, 0, Instant.parse("2026-11-14T09:59:58Z"), "ok", null);
    }

    private static Lancer lancer() {
        Map<String, String> variables = new LinkedHashMap<>();
        variables.put("ENV", "prod");
        variables.put("MOT_DE_PASSE", "s3cr3t");
        return new Lancer(LANCEMENT, 42L, "/opt/scripts/sauvegarde.sh", List.of("--complet", "a b"), variables, 3600);
    }

    private static Bonjour bonjour() {
        return new Bonjour("srv-batch-01", "1.0.0", 1, "21.0.5", "Linux 6.8.0", "srv-batch-01.homelab.local", T0,
                List.of(LANCEMENT), List.of(finiSansMotif()));
    }

    private static Fini finiAvecMotif() {
        return new Fini(LANCEMENT, -1, Instant.parse("2026-11-14T10:05:30.250Z"), "ligne 1\nligne 2 é", Fini.Motif.DELAI);
    }

    private static void assertAllerRetour(MessageAgent m) {
        String json = CodecMessages.ecrire(m);
        assertEquals(m, CodecMessages.lire(json), "aller-retour de " + m.getClass().getSimpleName());
        // Écrire ce qu'on vient de lire redonne exactement la même chaîne (déterminisme).
        assertEquals(json, CodecMessages.ecrire(CodecMessages.lire(json)));
    }

    // ---- Aller-retour de chaque type ----

    @Test
    void allerRetourBonjour() {
        assertAllerRetour(bonjour());
        assertAllerRetour(new Bonjour("a", "1", 1, null, null, null, null, List.of(), List.of()));
    }

    @Test
    void allerRetourBienvenueEtRefus() {
        assertAllerRetour(new Bienvenue(10, false, 10));
        assertAllerRetour(new Bienvenue(3, true, 10));
        assertAllerRetour(new Refus("protocole 2 non supporté (attendu : 1)"));
    }

    @Test
    void allerRetourBattement() {
        assertAllerRetour(new Battement(T0, 3));
        assertAllerRetour(new Battement(null, 0));
    }

    @Test
    void allerRetourLancer() {
        assertAllerRetour(lancer());
        assertAllerRetour(new Lancer(LANCEMENT, 1L, "/opt/s.sh", List.of(), Map.of(), 60));
    }

    @Test
    void allerRetourAccusesEtOrdres() {
        assertAllerRetour(new Recu(LANCEMENT));
        assertAllerRetour(new Acquitte(LANCEMENT));
        assertAllerRetour(new Arreter(LANCEMENT));
        assertAllerRetour(new Suspension(true));
        assertAllerRetour(new Suspension(false));
    }

    @Test
    void allerRetourDemarre() {
        assertAllerRetour(new Demarre(LANCEMENT, 12345L, T0));
        assertAllerRetour(new Demarre(LANCEMENT, null, null));
    }

    @Test
    void allerRetourFiniAvecChaqueMotif() {
        assertAllerRetour(finiAvecMotif());
        assertAllerRetour(finiSansMotif());
        for (Fini.Motif motif : Fini.Motif.values()) {
            assertAllerRetour(new Fini(LANCEMENT, 1, T0, "x", motif));
        }
        assertAllerRetour(new Fini(LANCEMENT, 0, null, null, null));
    }

    @Test
    void lesInstantsSontEcritsEnIsoPasEnNombre() {
        String json = CodecMessages.ecrire(new Battement(Instant.parse("2026-11-14T10:00:00.123Z"), 1));
        assertTrue(json.contains("\"ts\":\"2026-11-14T10:00:00.123Z\""), json);
    }

    // ---- JSON de référence figé (contrat partagé avec le projet agent) ----

    @Test
    void bonjourJsonDeReference() {
        assertEquals(BONJOUR_REFERENCE, CodecMessages.ecrire(bonjour()));
        assertEquals(bonjour(), CodecMessages.lire(BONJOUR_REFERENCE));
    }

    @Test
    void finiJsonDeReference() {
        assertEquals(FINI_REFERENCE, CodecMessages.ecrire(finiAvecMotif()));
        assertEquals(finiAvecMotif(), CodecMessages.lire(FINI_REFERENCE));
        Fini sansMotif = new Fini(LANCEMENT, 2, Instant.parse("2026-11-14T10:05:30Z"), "échec", null);
        assertEquals(FINI_SANS_MOTIF_REFERENCE, CodecMessages.ecrire(sansMotif));
        assertEquals(sansMotif, CodecMessages.lire(FINI_SANS_MOTIF_REFERENCE));
    }

    @Test
    void lancerJsonDeReference() {
        assertEquals(LANCER_REFERENCE, CodecMessages.ecrire(lancer()));
        assertEquals(lancer(), CodecMessages.lire(LANCER_REFERENCE));
    }

    // ---- Secrets : jamais dans les journaux ----

    @Test
    void lancerNeJournaliseJamaisLesVariables() {
        String texte = lancer().toString();
        assertFalse(texte.contains("s3cr3t"), texte);
        assertFalse(texte.contains("MOT_DE_PASSE"), texte);
        assertTrue(texte.contains(LANCEMENT), "le lancementId reste utile au diagnostic : " + texte);
        assertTrue(texte.contains("sauvegarde.sh"), texte);
    }

    @Test
    void finiEtBonjourNeJournalisentPasLaSortieDuScript() {
        Fini f = new Fini(LANCEMENT, 1, T0, "jeton=abcdef123456", null);
        assertFalse(f.toString().contains("abcdef123456"), f.toString());
        assertFalse(new Bonjour("a", "1", 1, null, null, null, null, List.of(), List.of(f)).toString()
                .contains("abcdef123456"));
    }

    @Test
    void messageInvalideNeReveleJamaisLesValeurs() {
        List<String> messages = List.of(
                // champ obligatoire absent
                "{\"type\":\"LANCER\",\"lancementId\":\"" + LANCEMENT + "\",\"script\":\"/s.sh\","
                        + "\"timeoutSeconds\":10,\"variables\":{\"MOT_DE_PASSE\":\"s3cr3t\"}}",
                // champ obligatoire mal typé, avec la valeur secrète dedans
                "{\"type\":\"LANCER\",\"lancementId\":\"x\",\"runId\":\"s3cr3t\",\"script\":\"/s.sh\","
                        + "\"timeoutSeconds\":10}",
                // variable non texte
                "{\"type\":\"LANCER\",\"lancementId\":\"x\",\"runId\":1,\"script\":\"/s.sh\",\"timeoutSeconds\":10,"
                        + "\"variables\":{\"s3cr3t\":1}}",
                // erreur de syntaxe : Jackson recopierait « s3cr3tvalue » dans son message
                "{\"type\":\"RECU\",\"lancementId\":s3cr3tvalue}",
                "{\"type\":\"LANCER\",\"variables\":{\"A\":\"s3cr3t\" \"B\":\"x\"}}",
                "{\"type\":\"RECU\",\"lancementId\":\"x\"} s3cr3tvalue",
                "s3cr3tvalue",
                "{\"type\":\"RECU\",\"lancementId\":\"s3cr3t",
                // type inconnu : seul le type est cité
                "{\"type\":\"TYPE_INCONNU\",\"variables\":{\"A\":\"s3cr3t\"}}");
        for (String json : messages) {
            MessageInvalide e = assertThrows(MessageInvalide.class, () -> CodecMessages.lire(json), json);
            assertFalse(String.valueOf(e.getMessage()).contains("s3cr3t"), e.getMessage());
            assertNull(e.getCause(), "pas de cause Jackson : elle citerait un extrait du message");
        }
    }

    @Test
    void erreurDeSyntaxeDonneUnTexteFixe() {
        MessageInvalide e = assertThrows(MessageInvalide.class,
                () -> CodecMessages.lire("{\"type\":\"RECU\",\"lancementId\":s3cr3tvalue}"));
        assertEquals("JSON illisible", e.getMessage());
    }

    // ---- Lecture tolérante ----

    @Test
    void champsInconnusIgnores() {
        String json = "{\"type\":\"BONJOUR\",\"futur\":{\"a\":[1,2]},\"nom\":\"n\",\"version\":\"1\",\"protocole\":1,"
                + "\"enCours\":[],\"resultats\":[{\"type\":\"FINI\",\"lancementId\":\"x\",\"code\":0,\"nouveau\":true}],"
                + "\"autre\":null}";
        Bonjour b = assertInstanceOf(Bonjour.class, CodecMessages.lire(json));
        assertEquals("n", b.nom());
        assertEquals(1, b.resultats().size());
        assertEquals("x", b.resultats().get(0).lancementId());
    }

    @Test
    void champsFacultatifsAbsentsOuNuls() {
        Fini f1 = assertInstanceOf(Fini.class, CodecMessages.lire("{\"type\":\"FINI\",\"lancementId\":\"x\",\"code\":0}"));
        assertNull(f1.ts());
        assertNull(f1.finSortie());
        assertNull(f1.motif());
        Fini f2 = assertInstanceOf(Fini.class, CodecMessages.lire(
                "{\"type\":\"FINI\",\"lancementId\":\"x\",\"code\":1,\"ts\":null,\"finSortie\":null,\"motif\":null}"));
        assertEquals(new Fini("x", 1, null, null, null), f2);
        Demarre d = assertInstanceOf(Demarre.class, CodecMessages.lire("{\"type\":\"DEMARRE\",\"lancementId\":\"x\"}"));
        assertNull(d.pid());
        assertNull(d.ts());
    }

    @Test
    void champsFacultatifsIllisiblesDeviennentNulsSansRefuserLeMessage() {
        // Un FINI refusé ne serait jamais acquitté : l'agent le renverrait à chaque connexion.
        for (String ts : List.of("\"hier\"", "\"2026-11-14T10:00:00\"", "\"2026-11-14T10:00Z\"", "1731578400", "true",
                "{}", "[]")) {
            Fini f = assertInstanceOf(Fini.class, CodecMessages.lire(
                    "{\"type\":\"FINI\",\"lancementId\":\"x\",\"code\":4,\"ts\":" + ts + "}"), ts);
            assertEquals(new Fini("x", 4, null, null, null), f, ts);
        }
        for (String motif : List.of("\"OOM\"", "\"refuse\"", "\"\"", "12", "true", "{}")) {
            Fini f = assertInstanceOf(Fini.class, CodecMessages.lire(
                    "{\"type\":\"FINI\",\"lancementId\":\"x\",\"code\":4,\"motif\":" + motif + "}"), motif);
            assertEquals(new Fini("x", 4, null, null, null), f, motif);
        }
        for (String sortie : List.of("12", "true", "{\"a\":1}", "[\"a\"]")) {
            Fini f = assertInstanceOf(Fini.class, CodecMessages.lire(
                    "{\"type\":\"FINI\",\"lancementId\":\"x\",\"code\":4,\"finSortie\":" + sortie + "}"), sortie);
            assertEquals(new Fini("x", 4, null, null, null), f, sortie);
        }
        // Les champs lisibles voisins sont conservés.
        Fini f = assertInstanceOf(Fini.class, CodecMessages.lire(
                "{\"type\":\"FINI\",\"lancementId\":\"x\",\"code\":4,\"ts\":\"hier\",\"finSortie\":\"sortie\","
                        + "\"motif\":\"OOM\"}"));
        assertEquals(new Fini("x", 4, null, "sortie", null), f);
        // Même règle pour les autres horodatages indicatifs.
        assertNull(assertInstanceOf(Demarre.class, CodecMessages.lire(
                "{\"type\":\"DEMARRE\",\"lancementId\":\"x\",\"ts\":\"hier\"}")).ts());
        assertNull(assertInstanceOf(Battement.class, CodecMessages.lire(
                "{\"type\":\"BATTEMENT\",\"ts\":\"hier\",\"runsEnCours\":1}")).ts());
        assertNull(assertInstanceOf(Bonjour.class, CodecMessages.lire(
                "{\"type\":\"BONJOUR\",\"nom\":\"n\",\"version\":\"1\",\"protocole\":1,\"ts\":\"hier\"}")).ts());
    }

    @Test
    void bonjourResteValideQuandUneEntreeDeResultatsEstIrrecuperable() {
        // a, e : récupérables (e perd ses champs illisibles) ; les 7 autres sont écartées, les voisines conservées.
        Bonjour b = assertInstanceOf(Bonjour.class, CodecMessages.lire(
                "{\"type\":\"BONJOUR\",\"nom\":\"n\",\"version\":\"1\",\"protocole\":1,\"enCours\":[\"z\"],\"resultats\":["
                        + "{\"type\":\"FINI\",\"lancementId\":\"a\",\"code\":0,\"ts\":\"2026-11-14T10:00:00Z\"},"
                        + "{\"lancementId\":\"sans-code\"},"
                        + "{\"code\":1},"
                        + "{\"lancementId\":\"code-texte\",\"code\":\"1\"},"
                        + "{\"type\":\"RECU\",\"lancementId\":\"mauvais-type\"},"
                        + "42,\"x\",null,"
                        + "{\"lancementId\":\"e\",\"code\":2,\"ts\":\"hier\",\"motif\":\"OOM\",\"finSortie\":12}]}"));
        assertEquals(List.of("z"), b.enCours());
        assertEquals(List.of(
                new Fini("a", 0, Instant.parse("2026-11-14T10:00:00Z"), null, null),
                new Fini("e", 2, null, null, null)), b.resultats());
    }

    @Test
    void bonjourSansAucuneEntreeRecuperableResteValide() {
        Bonjour b = assertInstanceOf(Bonjour.class, CodecMessages.lire(
                "{\"type\":\"BONJOUR\",\"nom\":\"n\",\"version\":\"1\",\"protocole\":1,\"resultats\":[{},1]}"));
        assertTrue(b.resultats().isEmpty());
    }

    @Test
    void listesEtTablesAbsentesDeviennentVides() {
        Lancer l = assertInstanceOf(Lancer.class, CodecMessages.lire(
                "{\"type\":\"LANCER\",\"lancementId\":\"x\",\"runId\":1,\"script\":\"/s.sh\",\"timeoutSeconds\":5}"));
        assertTrue(l.args().isEmpty());
        assertTrue(l.variables().isEmpty());
        Bonjour b = assertInstanceOf(Bonjour.class, CodecMessages.lire(
                "{\"type\":\"BONJOUR\",\"nom\":\"n\",\"version\":\"1\",\"protocole\":1}"));
        assertTrue(b.enCours().isEmpty());
        assertTrue(b.resultats().isEmpty());
    }

    @Test
    void resultatsImbriquesAcceptentUnFiniSansType() {
        Bonjour b = assertInstanceOf(Bonjour.class, CodecMessages.lire(
                "{\"type\":\"BONJOUR\",\"nom\":\"n\",\"version\":\"1\",\"protocole\":1,"
                        + "\"resultats\":[{\"lancementId\":\"x\",\"code\":3}]}"));
        assertEquals(new Fini("x", 3, null, null, null), b.resultats().get(0));
    }

    // ---- Lecture stricte : MessageInvalide ----

    @Test
    void typeInconnuLeveMessageInvalide() {
        MessageInvalide e = assertThrows(MessageInvalide.class,
                () -> CodecMessages.lire("{\"type\":\"TELEPORTER\",\"lancementId\":\"x\"}"));
        assertTrue(e.getMessage().contains("TELEPORTER"), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            // JSON illisible ou pas un objet
            "", "   ", "pas du json", "{", "[]", "\"BONJOUR\"", "42", "null",
            "{\"type\":\"RECU\",\"lancementId\":\"x\"} {\"type\":\"RECU\",\"lancementId\":\"y\"}",
            // type absent, nul, non textuel, en minuscules
            "{}", "{\"type\":null}", "{\"type\":42}", "{\"type\":\"recu\",\"lancementId\":\"x\"}",
            // identifiant absent, vide, nul, mal typé
            "{\"type\":\"RECU\"}", "{\"type\":\"RECU\",\"lancementId\":\"\"}", "{\"type\":\"RECU\",\"lancementId\":null}",
            "{\"type\":\"RECU\",\"lancementId\":12}", "{\"type\":\"ACQUITTE\"}", "{\"type\":\"ARRETER\"}",
            "{\"type\":\"DEMARRE\"}", "{\"type\":\"DEMARRE\",\"lancementId\":\"x\",\"pid\":\"12\"}",
            // FINI
            "{\"type\":\"FINI\",\"lancementId\":\"x\"}", "{\"type\":\"FINI\",\"code\":0}",
            "{\"type\":\"FINI\",\"lancementId\":\"x\",\"code\":\"0\"}",
            "{\"type\":\"FINI\",\"lancementId\":\"x\",\"code\":1.5}",
            "{\"type\":\"FINI\",\"lancementId\":\"x\",\"code\":99999999999}",
            // LANCER
            "{\"type\":\"LANCER\",\"runId\":1,\"script\":\"/s.sh\",\"timeoutSeconds\":5}",
            "{\"type\":\"LANCER\",\"lancementId\":\"x\",\"script\":\"/s.sh\",\"timeoutSeconds\":5}",
            "{\"type\":\"LANCER\",\"lancementId\":\"x\",\"runId\":1,\"timeoutSeconds\":5}",
            "{\"type\":\"LANCER\",\"lancementId\":\"x\",\"runId\":1,\"script\":\"/s.sh\"}",
            "{\"type\":\"LANCER\",\"lancementId\":\"x\",\"runId\":\"1\",\"script\":\"/s.sh\",\"timeoutSeconds\":5}",
            "{\"type\":\"LANCER\",\"lancementId\":\"x\",\"runId\":1,\"script\":\"/s.sh\",\"timeoutSeconds\":5,"
                    + "\"args\":\"pas-une-liste\"}",
            "{\"type\":\"LANCER\",\"lancementId\":\"x\",\"runId\":1,\"script\":\"/s.sh\",\"timeoutSeconds\":5,"
                    + "\"args\":[\"a\",3]}",
            "{\"type\":\"LANCER\",\"lancementId\":\"x\",\"runId\":1,\"script\":\"/s.sh\",\"timeoutSeconds\":5,"
                    + "\"variables\":{\"A\":1}}",
            "{\"type\":\"LANCER\",\"lancementId\":\"x\",\"runId\":1,\"script\":\"/s.sh\",\"timeoutSeconds\":5,"
                    + "\"variables\":[\"A\"]}",
            // BONJOUR
            "{\"type\":\"BONJOUR\",\"version\":\"1\",\"protocole\":1}",
            "{\"type\":\"BONJOUR\",\"nom\":\"n\",\"protocole\":1}",
            "{\"type\":\"BONJOUR\",\"nom\":\"n\",\"version\":\"1\"}",
            "{\"type\":\"BONJOUR\",\"nom\":\"n\",\"version\":\"1\",\"protocole\":\"1\"}",
            "{\"type\":\"BONJOUR\",\"nom\":\"n\",\"version\":\"1\",\"protocole\":1,\"enCours\":\"x\"}",
            "{\"type\":\"BONJOUR\",\"nom\":\"n\",\"version\":\"1\",\"protocole\":1,\"enCours\":[1]}",
            "{\"type\":\"BONJOUR\",\"nom\":\"n\",\"version\":\"1\",\"protocole\":1,\"resultats\":\"x\"}",
            "{\"type\":\"BONJOUR\",\"nom\":\"n\",\"version\":\"1\",\"protocole\":1,\"resultats\":{}}",
            // BIENVENUE, REFUS, BATTEMENT, SUSPENSION
            "{\"type\":\"BIENVENUE\",\"suspendu\":false,\"battementSecondes\":10}",
            "{\"type\":\"BIENVENUE\",\"runsMax\":10,\"battementSecondes\":10}",
            "{\"type\":\"BIENVENUE\",\"runsMax\":10,\"suspendu\":false}",
            "{\"type\":\"BIENVENUE\",\"runsMax\":10,\"suspendu\":\"false\",\"battementSecondes\":10}",
            "{\"type\":\"REFUS\"}", "{\"type\":\"REFUS\",\"raison\":\"\"}", "{\"type\":\"REFUS\",\"raison\":null}",
            "{\"type\":\"BATTEMENT\",\"ts\":\"2026-11-14T10:00:00Z\"}",
            "{\"type\":\"BATTEMENT\",\"ts\":\"2026-11-14T10:00:00Z\",\"runsEnCours\":null}",
            "{\"type\":\"SUSPENSION\"}", "{\"type\":\"SUSPENSION\",\"suspendu\":null}",
            "{\"type\":\"SUSPENSION\",\"suspendu\":1}"
    })
    void messageMalFormeLeveMessageInvalide(String json) {
        assertThrows(MessageInvalide.class, () -> CodecMessages.lire(json), json);
    }

    @Test
    void lireNullLeveMessageInvalide() {
        assertThrows(MessageInvalide.class, () -> CodecMessages.lire(null));
    }

    /** BONJOUR avec capacités (champ facultatif, écrit seulement s'il est non vide). */
    static final String BONJOUR_CAPACITES_REFERENCE = "{\"type\":\"BONJOUR\",\"nom\":\"srv-batch-01\",\"version\":\"1.0.0\","
            + "\"protocole\":1,\"java\":\"21.0.5\",\"os\":\"Linux 6.8.0\",\"hote\":\"srv-batch-01.homelab.local\","
            + "\"ts\":\"2026-11-14T10:00:00Z\",\"enCours\":[],\"resultats\":[],\"capacites\":[\"MAJ_SUPERVISEUR\"]}";

    /** MAJ_SUPERVISEUR de référence (serveur vers agent). */
    static final String MAJ_SUPERVISEUR_REFERENCE = "{\"type\":\"MAJ_SUPERVISEUR\",\"ordreId\":12,\"version\":\"1.4.0\","
            + "\"sha256\":\"9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08\",\"taille\":123456,"
            + "\"javaMinimum\":21}";

    /** RAPPORT_MAJ_SUPERVISEUR de référence (agent vers serveur). */
    static final String RAPPORT_MAJ_SUPERVISEUR_REFERENCE = "{\"type\":\"RAPPORT_MAJ_SUPERVISEUR\",\"ordreId\":12,"
            + "\"etape\":\"ECHEC\",\"message\":\"disque plein\",\"versionInstallee\":\"1.3.0\"}";

    @Test
    void bonjourSansCapacitesAccepte() {
        Bonjour b = assertInstanceOf(Bonjour.class, CodecMessages.lire(BONJOUR_REFERENCE));
        assertEquals(List.of(), b.capacites());
        Bonjour nul = assertInstanceOf(Bonjour.class, CodecMessages.lire(
                "{\"type\":\"BONJOUR\",\"nom\":\"a\",\"version\":\"1\",\"protocole\":1,\"capacites\":null}"));
        assertEquals(List.of(), nul.capacites());
    }

    @Test
    void bonjourAvecCapacites() {
        Bonjour attendu = new Bonjour("srv-batch-01", "1.0.0", 1, "21.0.5", "Linux 6.8.0",
                "srv-batch-01.homelab.local", T0, List.of(), List.of(), List.of("MAJ_SUPERVISEUR"));
        assertEquals(attendu, CodecMessages.lire(BONJOUR_CAPACITES_REFERENCE));
        assertEquals(BONJOUR_CAPACITES_REFERENCE, CodecMessages.ecrire(attendu));
    }

    @Test
    void majSuperviseurSerialiseExactement() {
        MessageAgent.MajSuperviseur m = new MessageAgent.MajSuperviseur(12L, "1.4.0",
                "9f86d081884c7d659a2feaa0c55ad015a3bf4f1b2b0b822cd15d6c15b0f00a08", 123456L, 21);
        assertEquals(MAJ_SUPERVISEUR_REFERENCE, CodecMessages.ecrire(m));
        assertEquals(m, CodecMessages.lire(MAJ_SUPERVISEUR_REFERENCE));
    }

    @Test
    void rapportLuAvecChampsNuls() {
        MessageAgent.RapportMajSuperviseur plein = new MessageAgent.RapportMajSuperviseur(12L,
                MessageAgent.EtapeMaj.ECHEC, "disque plein", "1.3.0");
        assertEquals(plein, CodecMessages.lire(RAPPORT_MAJ_SUPERVISEUR_REFERENCE));
        assertEquals(RAPPORT_MAJ_SUPERVISEUR_REFERENCE, CodecMessages.ecrire(plein));
        MessageAgent.RapportMajSuperviseur vide = new MessageAgent.RapportMajSuperviseur(7L,
                MessageAgent.EtapeMaj.TELECHARGEMENT, null, null);
        assertEquals(vide, CodecMessages.lire(
                "{\"type\":\"RAPPORT_MAJ_SUPERVISEUR\",\"ordreId\":7,\"etape\":\"TELECHARGEMENT\"}"));
        assertEquals(vide, CodecMessages.lire("{\"type\":\"RAPPORT_MAJ_SUPERVISEUR\",\"ordreId\":7,"
                + "\"etape\":\"TELECHARGEMENT\",\"message\":null,\"versionInstallee\":null}"));
    }

    @Test
    void rapportEtapeInconnue() {
        assertThrows(MessageInvalide.class, () -> CodecMessages.lire(
                "{\"type\":\"RAPPORT_MAJ_SUPERVISEUR\",\"ordreId\":7,\"etape\":\"AUTRE\"}"));
        assertThrows(MessageInvalide.class, () -> CodecMessages.lire(
                "{\"type\":\"RAPPORT_MAJ_SUPERVISEUR\",\"ordreId\":7}"));
        assertThrows(MessageInvalide.class, () -> CodecMessages.lire(
                "{\"type\":\"RAPPORT_MAJ_SUPERVISEUR\",\"etape\":\"ECHEC\"}"));
    }
}
