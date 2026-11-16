package com.homelab.app;

import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.scheduler.run.FiltreSortantHttp;
import org.junit.jupiter.api.Test;

import java.net.InetAddress;
import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Filtre anti-SSRF des jobs HTTP : refus par défaut, exceptions configurables, résolution revérifiée. */
class FiltreSortantHttpTest {

    private static InetAddress ip(String s) {
        try {
            return InetAddress.getByName(s);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** Filtre dont le DNS est simulé (nom -> adresses) ; un littéral IP se résout lui-même. */
    private static FiltreSortantHttp filtre(SchedulerProperties p, Map<String, List<String>> dns) {
        return new FiltreSortantHttp(p, hote -> {
            if (dns.containsKey(hote)) {
                return dns.get(hote).stream().map(FiltreSortantHttpTest::ip).toArray(InetAddress[]::new);
            }
            return new InetAddress[]{ip(hote)};
        });
    }

    private static SchedulerProperties vide() {
        return new SchedulerProperties();
    }

    @Test
    void refuseBouclageLinkLocalEtMetadonnees() {
        FiltreSortantHttp f = filtre(vide(), Map.of());
        for (String url : List.of("http://127.0.0.1/", "http://[::1]/", "http://0.0.0.0/", "http://169.254.169.254/latest/meta-data",
                "http://169.254.1.1/", "http://[fe80::1]/", "http://224.0.0.1/", "http://10.96.0.1/", "http://10.43.5.5/",
                "http://[fd00::1]/")) {
            assertThatThrownBy(() -> f.verifier(URI.create(url)))
                    .as(url).isInstanceOf(FiltreSortantHttp.DestinationRefusee.class);
        }
    }

    @Test
    void refuseLesNomsInternesKubernetes() {
        FiltreSortantHttp f = filtre(vide(), Map.of("vault.vault.svc.cluster.local", List.of("192.168.1.10"),
                "localhost", List.of("127.0.0.1"), "metadata.google.internal", List.of("192.168.1.11")));
        for (String hote : List.of("vault.vault.svc.cluster.local", "localhost", "metadata.google.internal")) {
            assertThatThrownBy(() -> f.verifier(URI.create("http://" + hote + "/")))
                    .as(hote).isInstanceOf(FiltreSortantHttp.DestinationRefusee.class).hasMessageContaining("nom interne");
        }
    }

    @Test
    void autoriseLesReseauxPrivesOrdinairesEtInternet() {
        FiltreSortantHttp f = filtre(vide(), Map.of("exemple.org", List.of("93.184.216.34")));
        assertThatCode(() -> f.verifier(URI.create("http://192.168.20.5:8080/x"))).doesNotThrowAnyException();
        assertThatCode(() -> f.verifier(URI.create("https://172.20.0.4/"))).doesNotThrowAnyException();
        assertThatCode(() -> f.verifier(URI.create("https://exemple.org/"))).doesNotThrowAnyException();
    }

    @Test
    void refuseLesSchemasAutresQueHttp() {
        FiltreSortantHttp f = filtre(vide(), Map.of());
        assertThatThrownBy(() -> f.verifier(URI.create("file:///etc/passwd"))).isInstanceOf(FiltreSortantHttp.DestinationRefusee.class);
        assertThatThrownBy(() -> f.verifier(URI.create("ftp://exemple.org/"))).isInstanceOf(FiltreSortantHttp.DestinationRefusee.class);
        assertThatThrownBy(() -> f.verifier(URI.create("http:///x"))).isInstanceOf(FiltreSortantHttp.DestinationRefusee.class);
    }

    @Test
    void listeBlancheParNomMotifOuReseau() {
        SchedulerProperties p = vide();
        p.getHttp().setHotesAutorises(List.of("*.monitoring.svc.cluster.local", "vault.vault.svc.cluster.local", "10.43.0.0/16"));
        FiltreSortantHttp f = filtre(p, Map.of(
                "grafana.monitoring.svc.cluster.local", List.of("10.43.1.1"),
                "vault.vault.svc.cluster.local", List.of("10.43.9.9"),
                "autre.default.svc.cluster.local", List.of("10.96.4.4")));
        assertThatCode(() -> f.verifier(URI.create("http://grafana.monitoring.svc.cluster.local:3000/"))).doesNotThrowAnyException();
        assertThatCode(() -> f.verifier(URI.create("http://vault.vault.svc.cluster.local:8200/"))).doesNotThrowAnyException();
        assertThatCode(() -> f.verifier(URI.create("http://10.43.2.2/"))).doesNotThrowAnyException();
        // l'exception ne s'étend pas : un autre service reste refusé, et le link-local aussi
        assertThatThrownBy(() -> f.verifier(URI.create("http://autre.default.svc.cluster.local/")))
                .isInstanceOf(FiltreSortantHttp.DestinationRefusee.class);
        assertThatThrownBy(() -> f.verifier(URI.create("http://169.254.169.254/")))
                .isInstanceOf(FiltreSortantHttp.DestinationRefusee.class);
    }

    @Test
    void dnsRebindingUnNomDontUneAdresseEstRefuseeEstRefuse() {
        FiltreSortantHttp f = filtre(vide(), Map.of("pirate.exemple.org", List.of("93.184.216.34", "169.254.169.254")));
        assertThatThrownBy(() -> f.verifier(URI.create("http://pirate.exemple.org/")))
                .isInstanceOf(FiltreSortantHttp.DestinationRefusee.class).hasMessageContaining("link-local");
        // résolu une seconde fois vers le bouclage (changement de réponse DNS) : refusé aussi
        FiltreSortantHttp g = filtre(vide(), Map.of("pirate.exemple.org", List.of("127.0.0.1")));
        assertThatThrownBy(() -> g.verifier(URI.create("http://pirate.exemple.org/")))
                .isInstanceOf(FiltreSortantHttp.DestinationRefusee.class);
    }

    @Test
    void modeStrictNeLaisseQueLaListeBlanche() {
        SchedulerProperties p = vide();
        p.getHttp().setModeStrict(true);
        p.getHttp().setHotesAutorises(List.of("api.exemple.org", "192.168.20.0/24"));
        FiltreSortantHttp f = filtre(p, Map.of("api.exemple.org", List.of("93.184.216.34"),
                "autre.exemple.org", List.of("93.184.216.35")));
        assertThatCode(() -> f.verifier(URI.create("https://api.exemple.org/"))).doesNotThrowAnyException();
        assertThatCode(() -> f.verifier(URI.create("http://192.168.20.7/"))).doesNotThrowAnyException();
        assertThatThrownBy(() -> f.verifier(URI.create("https://autre.exemple.org/")))
                .isInstanceOf(FiltreSortantHttp.DestinationRefusee.class).hasMessageContaining("non autorisé");
        assertThatThrownBy(() -> f.verifier(URI.create("http://192.168.21.7/")))
                .isInstanceOf(FiltreSortantHttp.DestinationRefusee.class);
    }

    @Test
    void messageDeRefusNeContientPasLeCheminNiLesParametres() {
        FiltreSortantHttp f = filtre(vide(), Map.of());
        assertThatThrownBy(() -> f.verifier(URI.create("http://169.254.169.254/latest?token=SECRET")))
                .hasMessageNotContaining("SECRET").hasMessageNotContaining("latest");
        assertThat(true).isTrue();
    }
}
