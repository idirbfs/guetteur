package com.homelab.guetteur.mesures;

import com.homelab.guetteur.execution.Traitement;
import com.homelab.guetteur.livestatus.Donnees;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Envoie les mesures des plugins ({@code perfdata}) en protocole de lignes InfluxDB. Les mesures ne sont pas des
 * alertes : au-delà de la file, les plus anciennes sont perdues.
 */
public class Mesures implements Traitement.Observateur {

    private static final Logger LOG = LoggerFactory.getLogger(Mesures.class);
    // 'étiquette'=valeur[unité];avertissement;critique;...
    private static final Pattern MESURE = Pattern.compile(
            "(?:'((?:[^']|'')*)'|([^\\s='][^\\s=]*))=(\\S*)");  // NOSONAR S5852 : alternatives disjointes, pas de retour arrière catastrophique
    private static final Pattern NOMBRE = Pattern.compile("-?\\d+(?:\\.\\d+)?");

    private final URI adresse;
    private final HttpClient client;
    private final LinkedBlockingDeque<String> file;
    private final Reglages reglages;

    /** File d'attente, taille d'un envoi, délai de connexion et délai d'une requête. */
    public record Reglages(int fileMax, int lot, Duration delaiConnexion, Duration delai) {
        public static final Reglages DEFAUT = new Reglages(200_000, 5_000, Duration.ofSeconds(3), Duration.ofSeconds(10));
    }

    public Mesures(URI adresse) {
        this(adresse, Reglages.DEFAUT);
    }

    public Mesures(URI adresse, Reglages reglages) {
        this.adresse = adresse;
        this.reglages = reglages;
        this.client = HttpClient.newBuilder().connectTimeout(reglages.delaiConnexion()).build();
        this.file = new LinkedBlockingDeque<>(reglages.fileMax());
    }

    /** Ajoute aux objets sans {@code action_url} un lien vers leur graphe. */
    public void lier(Donnees donnees, String modele) {
        if (modele.isBlank()) {
            return;
        }
        for (var s : donnees.surveilles()) {
            if ("".equals(s.ligne().get("action_url"))) {
                var d = s.definition();
                String url = modele.replace("$HOSTNAME$", coder(d.hote()))
                        .replace("$SERVICEDESC$", coder(d.service() == null ? "_hote_" : d.service()));
                s.ligne().maj(Map.of("action_url", url, "action_url_expanded", url));
            }
        }
    }

    private static String coder(String texte) {
        return URLEncoder.encode(texte, StandardCharsets.UTF_8).replace("+", "%20");
    }

    @Override
    public void apres(Donnees.Surveille cible, Traitement.Transition transition) {
        String perfdata = String.valueOf(cible.ligne().get("perf_data"));
        if (perfdata.isEmpty()) {
            return;
        }
        var d = cible.definition();
        for (String ligne : lignes(d.hote(), d.service() == null ? "_hote_" : d.service(), perfdata,
                ((Number) cible.ligne().get("last_check")).longValue())) {
            while (!file.offerLast(ligne)) {
                file.pollFirst();
            }
        }
    }

    static List<String> lignes(String hote, String service, String perfdata, long secondes) {
        var lignes = new ArrayList<String>();
        Matcher m = MESURE.matcher(perfdata);
        while (m.find()) {
            String etiquette = m.group(1) != null ? m.group(1).replace("''", "'") : m.group(2);
            String[] champs = m.group(3).split(";", -1);
            Matcher valeur = NOMBRE.matcher(champs[0]);
            if (etiquette.isBlank() || !valeur.lookingAt()) {
                continue;
            }
            var ligne = new StringBuilder("perfdata,host=").append(echapper(hote)).append(",service=")
                    .append(echapper(service)).append(",label=").append(echapper(etiquette)).append(" value=")
                    .append(Double.parseDouble(valeur.group()));
            String[] noms = {"warn", "crit"};
            for (int i = 0; i < noms.length; i++) {
                // les seuils en intervalle (« @1:2 ») ne se tracent pas
                if (champs.length > i + 1 && NOMBRE.matcher(champs[i + 1]).matches()) {
                    ligne.append(',').append(noms[i]).append('=').append(Double.parseDouble(champs[i + 1]));
                }
            }
            lignes.add(ligne.append(' ').append(secondes * 1_000_000_000L).toString());
        }
        return lignes;
    }

    private static String echapper(String texte) {
        return texte.replace("\\", "/").replaceAll("[\\r\\n]", " ").replaceAll("([,= ])", "\\\\$1");
    }

    /** Vide la file par lots. Un lot refusé est remis en tête et attend le passage suivant. */
    public void envoyer() {
        var lot = new ArrayList<String>(reglages.lot());
        while (file.drainTo(lot, reglages.lot()) > 0) {
            try {
                var reponse = client.send(HttpRequest.newBuilder(adresse).timeout(reglages.delai())
                        .POST(HttpRequest.BodyPublishers.ofString(String.join("\n", lot))).build(),
                        HttpResponse.BodyHandlers.discarding());
                if (reponse.statusCode() == 400) {
                    // refusé pour son contenu : le rejouer bloquerait toutes les mesures suivantes
                    LOG.warn("Mesures refusées comme mal formées, {} ligne(s) abandonnée(s)", lot.size());
                } else if (reponse.statusCode() >= 300) {
                    remettre(lot, "réponse " + reponse.statusCode());
                    return;
                }
            } catch (IOException e) {
                remettre(lot, e.getClass().getSimpleName());
                return;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            lot.clear();
        }
    }

    private void remettre(List<String> lot, String raison) {
        for (int i = lot.size() - 1; i >= 0 && file.offerFirst(lot.get(i)); i--) {
            // la file pleine garde les plus récentes
        }
        LOG.warn("Mesures non envoyées ({}), nouvel essai plus tard", raison);
    }
}
