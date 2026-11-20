package com.homelab.app;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.tempsreel.TempsReelProperties;
import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;

import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Properties;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Le fichier de configuration livré ({@code src/main/resources/application.properties}) documente chaque réglage avec sa
 * valeur par défaut : lié aux classes de propriétés, il doit donner EXACTEMENT les valeurs codées par défaut. Un écart
 * signifie qu'une valeur par défaut a changé d'un côté seulement (code ou fichier).
 */
class ConfigurationParDefautTest {

    private static final ObjectMapper JSON = new ObjectMapper()
            .configure(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS, true)
            .configure(SerializationFeature.FAIL_ON_EMPTY_BEANS, false);

    private static Binder binderDuFichierLivre() throws Exception {
        Properties p = new Properties();
        try (Reader r = Files.newBufferedReader(Path.of("src/main/resources/application.properties"),
                StandardCharsets.UTF_8)) {
            p.load(r);
        }
        Map<String, String> valeurs = new LinkedHashMap<>();
        // les valeurs à résoudre (${DB_URL:…}) ne concernent pas les propriétés comparées
        p.forEach((k, v) -> {
            if (!String.valueOf(v).contains("${")) {
                valeurs.put(String.valueOf(k), String.valueOf(v));
            }
        });
        return new Binder(new MapConfigurationPropertySource(valeurs));
    }

    @Test
    void le_fichier_livre_donne_les_valeurs_par_defaut_du_moteur() throws Exception {
        SchedulerProperties lies = binderDuFichierLivre()
                .bindOrCreate("scheduler", Bindable.of(SchedulerProperties.class));
        assertThat(JSON.writeValueAsString(lies)).isEqualTo(JSON.writeValueAsString(new SchedulerProperties()));
    }

    @Test
    void le_fichier_livre_donne_les_valeurs_par_defaut_du_temps_reel() throws Exception {
        TempsReelProperties lies = binderDuFichierLivre()
                .bindOrCreate("scheduler.realtime", Bindable.of(TempsReelProperties.class));
        assertThat(JSON.writeValueAsString(lies)).isEqualTo(JSON.writeValueAsString(new TempsReelProperties()));
    }

    @Test
    void une_cle_du_fichier_change_bien_la_valeur() throws Exception {
        Map<String, String> valeurs = Map.of(
                "scheduler.timeout-defaut-secondes", "120",
                "scheduler.notifications.threads", "4",
                "scheduler.agents.superviseur-presence-secondes", "300",
                "scheduler.creneaux.horizon-cyclique-jours", "7");
        SchedulerProperties lies = new Binder(new MapConfigurationPropertySource(valeurs))
                .bindOrCreate("scheduler", Bindable.of(SchedulerProperties.class));
        assertThat(lies.getTimeoutDefautSecondes()).isEqualTo(120);
        assertThat(lies.timeoutDe(null)).isEqualTo(120);
        assertThat(lies.timeoutDe(30)).isEqualTo(30);
        assertThat(lies.getNotifications().getThreads()).isEqualTo(4);
        assertThat(lies.getAgents().getSuperviseurPresenceSecondes()).isEqualTo(300);
        assertThat(lies.getCreneaux().getHorizonCycliqueJours()).isEqualTo(7);
    }
}
