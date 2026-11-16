package com.homelab.app.scheduler.run;

import com.homelab.app.scheduler.SchedulerProperties;
import org.springframework.stereotype.Component;

import java.net.InetAddress;
import java.net.URI;
import java.net.UnknownHostException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Function;

/**
 * Filtre anti-SSRF des appels HTTP sortants. Refusé par défaut : bouclage, adresse nulle, link-local (169.254.0.0/16 dont les
 * métadonnées cloud 169.254.169.254, fe80::/10), multicast, plages des services Kubernetes et noms internes
 * ({@code *.svc}, {@code *.cluster.local}) ; les réseaux privés ordinaires (192.168/16, 172.16/12, 10/8 hors services)
 * restent joignables. {@code scheduler.http.hotes-autorises} lève le refus pour un hôte (motif de nom) ou un réseau (CIDR) ;
 * avec {@code mode-strict}, seule cette liste est joignable.
 *
 * <p>Le nom est résolu au moment de l'appel et TOUTES les adresses obtenues sont contrôlées (un nom qui pointe, même en
 * partie, vers une adresse refusée est refusé) ; chaque redirection est revérifiée par l'appelant. La JVM met en cache les
 * résolutions positives (30 s par défaut) : la connexion qui suit réutilise la même réponse, ce qui limite la fenêtre
 * de « DNS rebinding » entre le contrôle et la connexion sans l'éliminer pour un DNS à TTL nul.
 */
@Component
public class FiltreSortantHttp {

    /** Destination refusée : message lisible, sans valeur secrète (l'URL n'est pas répétée en entier). */
    public static class DestinationRefusee extends RuntimeException {
        public DestinationRefusee(String message) {
            super(message);
        }
    }

    private record Reseau(byte[] adresse, int prefixe) {
        boolean contient(InetAddress a) {
            byte[] autre = a.getAddress();
            if (autre.length != adresse.length) {
                return false;
            }
            int octets = prefixe / 8;
            for (int i = 0; i < octets; i++) {
                if (autre[i] != adresse[i]) {
                    return false;
                }
            }
            int reste = prefixe % 8;
            if (reste == 0) {
                return true;
            }
            int masque = (0xFF << (8 - reste)) & 0xFF;
            return (autre[octets] & masque) == (adresse[octets] & masque);
        }
    }

    private final SchedulerProperties properties;
    private final Function<String, InetAddress[]> resolveur;

    @org.springframework.beans.factory.annotation.Autowired
    public FiltreSortantHttp(SchedulerProperties properties) {
        this(properties, FiltreSortantHttp::resoudre);
    }

    /** Résolveur injectable (tests). */
    public FiltreSortantHttp(SchedulerProperties properties, Function<String, InetAddress[]> resolveur) {
        this.properties = properties;
        this.resolveur = resolveur;
    }

    private static InetAddress[] resoudre(String hote) {
        try {
            return InetAddress.getAllByName(hote);
        } catch (UnknownHostException e) {
            throw new DestinationRefusee("Hôte introuvable : " + hote);
        }
    }

    /**
     * Contrôle une destination (appel initial ou redirection).
     *
     * @throws DestinationRefusee si le schéma, l'hôte ou une des adresses résolues est refusé
     */
    public void verifier(URI uri) {
        String schema = uri.getScheme() == null ? "" : uri.getScheme().toLowerCase(Locale.ROOT);
        if (!schema.equals("http") && !schema.equals("https")) {
            throw new DestinationRefusee("Schéma refusé (http ou https attendu) : " + schema);
        }
        String hote = uri.getHost();
        if (hote == null || hote.isBlank()) {
            throw new DestinationRefusee("URL sans hôte");
        }
        hote = hote.toLowerCase(Locale.ROOT);
        if (hote.startsWith("[") && hote.endsWith("]")) {
            hote = hote.substring(1, hote.length() - 1);
        }
        SchedulerProperties.Http cfg = properties.getHttp();
        boolean nomAutorise = nomAutorise(hote, cfg.getHotesAutorises());
        if (nomAutorise) {
            return; // hôte désigné par l'exploitant : joignable même si son adresse est dans une plage refusée
        }
        InetAddress[] adresses = resolveur.apply(hote);
        if (adresses == null || adresses.length == 0) {
            throw new DestinationRefusee("Hôte introuvable : " + hote);
        }
        List<Reseau> autorises = reseaux(cfg.getHotesAutorises());
        List<Reseau> refuses = reseaux(cfg.getReseauxRefuses());
        for (InetAddress a : adresses) {
            boolean listee = autorises.stream().anyMatch(r -> r.contient(a));
            if (listee) {
                continue;
            }
            if (cfg.isModeStrict()) {
                throw new DestinationRefusee("Hôte non autorisé (scheduler.http.hotes-autorises) : " + hote);
            }
            String motif = motifDeRefus(hote, a, refuses, cfg.getSuffixesRefuses());
            if (motif != null) {
                throw new DestinationRefusee("Destination refusée (" + motif + ") : " + hote
                        + " ; l'exploitant peut l'autoriser par scheduler.http.hotes-autorises");
            }
        }
    }

    private static String motifDeRefus(String hote, InetAddress a, List<Reseau> refuses, List<String> suffixes) {
        for (String s : suffixes) {
            String x = s.startsWith(".") ? s.substring(1) : s;
            if (!x.isBlank() && (hote.equals(x) || hote.endsWith("." + x))) {
                return "nom interne";
            }
        }
        if (a.isLoopbackAddress()) {
            return "bouclage";
        }
        if (a.isAnyLocalAddress()) {
            return "adresse nulle";
        }
        if (a.isLinkLocalAddress()) {
            return "link-local / métadonnées cloud";
        }
        if (a.isMulticastAddress()) {
            return "multicast";
        }
        if (refuses.stream().anyMatch(r -> r.contient(a))) {
            return "réseau interne refusé";
        }
        return null;
    }

    private static boolean nomAutorise(String hote, List<String> motifs) {
        for (String m : motifs) {
            String motif = m.trim().toLowerCase(Locale.ROOT);
            if (motif.isEmpty() || motif.indexOf('/') >= 0 || estLitteralIp(motif)) {
                continue;
            }
            if (motif.startsWith("*.")) {
                if (hote.endsWith(motif.substring(1)) && hote.length() > motif.length() - 1) {
                    return true;
                }
            } else if (motif.contains("*")) {
                String regex = java.util.regex.Pattern.quote(motif).replace("*", "\\E[^.]*\\Q");
                if (hote.matches(regex)) {
                    return true;
                }
            } else if (hote.equals(motif)) {
                return true;
            }
        }
        return false;
    }

    private static boolean estLitteralIp(String s) {
        return s.matches("[0-9.]+") || s.contains(":");
    }

    /** Réseaux CIDR (ou adresses seules) d'une liste ; les motifs de noms et entrées invalides sont ignorés. */
    private static List<Reseau> reseaux(List<String> entrees) {
        List<Reseau> out = new ArrayList<>();
        for (String e : entrees) {
            String t = e.trim();
            if (t.isEmpty() || !(estLitteralIp(t.split("/")[0]))) {
                continue;
            }
            try {
                String[] p = t.split("/", 2);
                byte[] adresse = InetAddress.getByName(p[0]).getAddress();
                int prefixe = p.length == 2 ? Integer.parseInt(p[1]) : adresse.length * 8;
                if (prefixe < 0 || prefixe > adresse.length * 8) {
                    continue;
                }
                out.add(new Reseau(adresse, prefixe));
            } catch (UnknownHostException | NumberFormatException ex) {
                // entrée invalide : ignorée (jamais plus permissive)
            }
        }
        return out;
    }
}
