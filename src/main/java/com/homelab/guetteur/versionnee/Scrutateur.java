package com.homelab.guetteur.versionnee;

import com.homelab.guetteur.config.ErreurConfiguration;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Lit le NAS : chaque sous-dossier de la racine est une application, ses {@code .cfg} son état complet. Un état nouveau
 * (et stable) devient un lot en base. La scrutation ne retire jamais rien : un NAS illisible ou un dossier vide est une
 * erreur journalisée.
 */
public class Scrutateur {

    private static final Logger LOG = LoggerFactory.getLogger(Scrutateur.class);

    private record Candidat(String application, String etat, Map<String, Long> fichiers, List<String> erreurs,
            long activation, Origine origine, Optional<Annonce> annonce) {
        Lot comme(long instant) {
            return new Lot(-1, application, origine, activation, Statut.PROGRAMME, instant, "", fichiers);
        }
    }

    private final Path racine;
    private final DepotVersions depot;
    private final ValidationEnsemble validation;
    private final BooleanSupplier chef;
    private final LongSupplier horloge;
    private final Duration validiteAnnonce;
    /** L'état vu par le scan précédent, par application : deux scans identiques de suite rendent un état stable. */
    private final Map<String, String> vus = new HashMap<>();

    public Scrutateur(Path racine, DepotVersions depot, ValidationEnsemble validation, BooleanSupplier chef,
            LongSupplier horloge, Duration validiteAnnonce) {
        this.racine = racine;
        this.depot = depot;
        this.validation = validation;
        this.chef = chef;
        this.horloge = horloge;
        this.validiteAnnonce = validiteAnnonce;
    }

    /** @param exigerStabilite vrai : un état n'est retenu que s'il est identique à celui du scan précédent */
    public synchronized void scruter(boolean exigerStabilite) {
        try {
            if (!chef.getAsBoolean()) {
                return;
            }
        } catch (RuntimeException e) {
            LOG.warn("Scrutation de la configuration ignorée : cheffe indéterminée ({})", e.toString());
            return;
        }
        long maintenant = horloge.getAsLong();
        depot.expirer(maintenant);
        List<Path> dossiers;
        try (Stream<Path> fils = Files.list(racine)) {
            dossiers = fils.filter(Files::isDirectory).filter(d -> !d.getFileName().toString().startsWith("."))
                    .sorted().toList();
        } catch (IOException | RuntimeException e) {
            LOG.error("Racine de configuration illisible, rien n'est modifié : {} ({})", racine, e.toString());
            return;
        }
        var candidats = new ArrayList<Candidat>();
        for (Path dossier : dossiers) {
            try {
                preparer(dossier, exigerStabilite, maintenant).ifPresent(candidats::add);
            } catch (IOException | RuntimeException e) {
                LOG.error("Application {} illisible, ignorée à ce passage : {}", dossier.getFileName(), e.toString());
            }
        }
        creerLots(candidats, maintenant);
    }

    private Optional<Candidat> preparer(Path dossier, boolean exigerStabilite, long maintenant) throws IOException {
        String application = dossier.getFileName().toString();
        var textes = new TreeMap<String, String>();
        try (Stream<Path> fichiers = Files.walk(dossier)) {
            for (Path f : fichiers.filter(p -> p.toString().endsWith(".cfg")).filter(Files::isRegularFile).toList()) {
                String chemin = dossier.relativize(f).toString().replace('\\', '/');
                textes.put(chemin, Texte.normaliser(Files.readString(f, StandardCharsets.UTF_8)));
            }
        }
        if (textes.isEmpty()) {
            LOG.warn("Application {} : aucun fichier .cfg, rien n'est modifié", application);
            vus.remove(application);
            return Optional.empty();
        }
        var resume = new StringBuilder();
        textes.forEach((chemin, texte) -> resume.append(chemin).append(':').append(Texte.empreinte(texte)).append('\n'));
        String etat = Texte.empreinte(resume.toString());
        String precedent = vus.put(application, etat);
        if (exigerStabilite && !etat.equals(precedent)) {
            return Optional.empty();
        }
        if (depot.observation(application).filter(etat::equals).isPresent()) {
            return Optional.empty();
        }
        var fichiers = new LinkedHashMap<String, Long>();
        var erreurs = new ArrayList<String>();
        textes.forEach((chemin, texte) -> {
            try {
                fichiers.put(chemin, depot.version(application, chemin, Texte.empreinte(texte),
                        FichierDecoupe.decouper(texte), maintenant));
            } catch (ErreurConfiguration e) {
                erreurs.add(chemin + " : " + e.getMessage());
            }
        });
        var annonce = depot.annonceOuverte(application, maintenant);
        return Optional.of(new Candidat(application, etat, fichiers, erreurs,
                annonce.map(Annonce::activation).orElse(maintenant),
                annonce.isPresent() ? Origine.ANNONCE : Origine.SCRUTATION, annonce));
    }

    /**
     * Valide chaque candidat dans l'ensemble courant, avec les candidats déjà acceptés à ce passage : une application qui
     * s'appuie sur une autre déposée en même temps est acceptée au tour suivant, quel que soit l'ordre des dossiers.
     */
    private void creerLots(List<Candidat> candidats, long maintenant) {
        var courant = depot.ensembleCourant();
        var acceptes = new LinkedHashMap<String, Candidat>();
        var raisons = new HashMap<String, String>();
        var restants = new ArrayList<>(candidats.stream().filter(c -> c.erreurs().isEmpty()).toList());
        boolean progres = true;
        while (progres && !restants.isEmpty()) {
            progres = false;
            for (var it = restants.iterator(); it.hasNext();) {
                Candidat c = it.next();
                var ensemble = new LinkedHashMap<>(courant);
                acceptes.forEach((application, a) -> ensemble.put(application, a.comme(maintenant)));
                ensemble.put(c.application(), c.comme(maintenant));
                String refus = refuser(ensemble);
                if (refus == null) {
                    acceptes.put(c.application(), c);
                    it.remove();
                    progres = true;
                } else {
                    raisons.put(c.application(), refus);
                }
            }
        }
        for (Candidat c : candidats) {
            if (acceptes.containsKey(c.application())) {
                long id = depot.creerLot(c.application(), c.origine(), c.activation(), Statut.PROGRAMME, c.fichiers(), "",
                        maintenant);
                c.annonce().ifPresent(a -> depot.rattacher(a.id(), id));
                depot.remplacerProgrammes(c.application(), c.activation(), id);
                depot.observer(c.application(), c.etat(), maintenant);
                LOG.info("Configuration {} : lot {} programmé pour {}", c.application(), id, c.activation());
            } else {
                String raison = c.erreurs().isEmpty() ? raisons.getOrDefault(c.application(), "refusé")
                        : String.join("\n", c.erreurs());
                long id = depot.creerLot(c.application(), c.origine(), c.activation(), Statut.REFUSE, c.fichiers(),
                        raison, maintenant);
                c.annonce().ifPresent(a -> depot.rattacher(a.id(), id));
                depot.observer(c.application(), c.etat(), maintenant);
                LOG.warn("Configuration {} : lot {} refusé : {}", c.application(), id, raison);
            }
        }
    }

    private String refuser(Map<String, Lot> ensemble) {
        try {
            return validation.refus(ensemble).orElse(null);
        } catch (RuntimeException e) {
            return "validation impossible : " + e;
        }
    }
}
