package com.homelab.guetteur.suivi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.homelab.guetteur.alerte.Notificateur;
import com.homelab.guetteur.config.Configuration;
import com.homelab.guetteur.execution.Executant;
import com.homelab.guetteur.execution.ResultatControle;
import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.livestatus.Donnees;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class SauvegardeTest {

    private static final class Memoire implements Sauvegarde.Magasin {
        final Map<String, String> champs = new HashMap<>();
        boolean casse;
        int ecritures;

        @Override
        public Map<String, String> lire() {
            return new HashMap<>(champs);
        }

        @Override
        public void ecrire(Map<String, String> valeurs) {
            if (casse) {
                throw new IllegalStateException("magasin injoignable");
            }
            ecritures += valeurs.size();
            champs.putAll(valeurs);
        }

        @Override
        public void supprimer(Collection<String> cles) {
            cles.forEach(champs::remove);
        }
    }

    private static Donnees donnees() {
        var minute = Duration.ofMinutes(1);
        return new Donnees(new Configuration(
                List.of(new Configuration.Supervise("h", null, "h", "127.0.0.1", "c", List.of("c"), minute, minute, 1)),
                List.of(new Configuration.Supervise("h", "s", "h", "127.0.0.1", "c", List.of("c"), minute, minute, 1))));
    }

    private static Object lire(Donnees donnees, String colonne) {
        return donnees.trouver("h", "s").orElseThrow().ligne().get(colonne);
    }

    private static void resultat(Donnees donnees, Traitement traitement, int code) {
        traitement.appliquer(donnees.trouver("h", "s").orElseThrow(), new ResultatControle(code, "sortie", "m=1", "", 5));
    }

    @Test
    void etatsEtInterrupteursReviennentApresRedemarrage() {
        var magasin = new Memoire();
        var avant = donnees();
        var sauvegarde = new Sauvegarde(magasin, avant);
        resultat(avant, new Traitement(() -> 1000, List.of()), 2);
        avant.trouver("h", "").orElseThrow().ligne().maj(Map.of("notifications_enabled", 0));
        avant.statut().maj(Map.of("enable_flap_detection", 0));
        sauvegarde.ecrire();
        int ecritures = magasin.ecritures;
        sauvegarde.ecrire();
        assertEquals(ecritures, magasin.ecritures, "rien n'a changé : rien n'est réécrit");
        magasin.champs.put("disparu\nx", "{}");

        var apres = donnees();
        new Sauvegarde(magasin, apres);
        assertEquals(2, lire(apres, "state"));
        assertEquals(1, lire(apres, "has_been_checked"));
        assertEquals("sortie", lire(apres, "plugin_output"));
        assertEquals("m=1", lire(apres, "perf_data"));
        assertEquals(1, lire(apres, "notifications_enabled"), "le service n'avait pas été modifié");
        assertEquals(0, apres.trouver("h", "").orElseThrow().ligne().get("notifications_enabled"));
        assertEquals(0, apres.statut().get("enable_flap_detection"));
        assertEquals(1, apres.statut().get("enable_notifications"));
        assertFalse(magasin.champs.containsKey("disparu\nx"), "un objet retiré de la configuration est oublié");
    }

    @Test
    void unePanneDuMagasinNePerdRien() {
        var magasin = new Memoire();
        var donnees = donnees();
        var sauvegarde = new Sauvegarde(magasin, donnees);
        resultat(donnees, new Traitement(() -> 1000, List.of()), 1);
        magasin.casse = true;
        sauvegarde.ecrire();
        magasin.casse = false;
        sauvegarde.ecrire();
        var apres = donnees();
        new Sauvegarde(magasin, apres);
        assertEquals(1, lire(apres, "state"));
    }

    @Test
    void unRedemarrageNeRelanceNiNeLevePasLesAlertes() {
        var base = Base.memoire();
        var magasin = new Memoire();
        var avant = donnees();
        var journal = new Journal(base, avant, () -> 1000);
        var notificateur = new Notificateur(base, avant, journal, new Executant(List.of(), Duration.ofSeconds(1)),
                () -> 1000, LocalDateTime::now);
        var sauvegarde = new Sauvegarde(magasin, avant);
        avant.trouver("h", "s").orElseThrow().ligne()
                .maj(Map.of("current_notification_number", 1, "last_notification", 1000, "is_flapping", 0));
        resultat(avant, new Traitement(() -> 1000, List.of()), 2);
        sauvegarde.ecrire();

        var apres = donnees();
        new Sauvegarde(magasin, apres);
        resultat(apres, new Traitement(() -> 1060, List.of(new Notificateur(base, apres, journal,
                new Executant(List.of(), Duration.ofSeconds(1)), () -> 1060, LocalDateTime::now))), 2);
        assertEquals(1, lire(apres, "current_notification_number"));
        assertEquals(0, base.sql().sql("select count(*) from notification").query(Integer.class).single());
    }

    @Test
    void redisReel() {
        String url = System.getProperty("test.redis.url");
        assumeTrue(url != null, "-Dtest.redis.url=redis://127.0.0.1:6379/15");
        String cle = "test:" + UUID.randomUUID();
        try (var magasin = new MagasinRedis(url, cle)) {
            magasin.ecrire(Map.of("a\nb", "{\"state\":1}", "c", "{}"));
            magasin.supprimer(List.of("c"));
            assertEquals(Map.of("a\nb", "{\"state\":1}"), magasin.lire());
            magasin.supprimer(List.of("a\nb"));
        }
    }
}
