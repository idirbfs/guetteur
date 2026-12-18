package com.homelab.guetteur.versionnee;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.function.Consumer;
import java.util.function.LongConsumer;
import java.util.stream.Stream;

/**
 * Suit la dernière ligne « ensemble actif » : à chaque nouveau numéro, régénère les {@code .cfg} dans un répertoire local
 * ({@code <racine>/<numéro>}) puis appelle le rechargement à chaud. Toutes les instances suivent la même ligne, donc
 * chargent le même ensemble.
 */
public class Suiveur {

    private static final long PAS_MS = 500;

    private final DepotVersions depot;
    private final Materialiseur materialiseur;
    private final Path racineLocale;
    private final LongConsumer pause;
    private volatile Consumer<Path> appliquer;
    private volatile long numeroCharge = -1;
    private volatile Path courant;

    public Suiveur(DepotVersions depot, Materialiseur materialiseur, Path racineLocale) {
        this(depot, materialiseur, racineLocale, Suiveur::dormir);
    }

    Suiveur(DepotVersions depot, Materialiseur materialiseur, Path racineLocale, LongConsumer pause) {
        this.depot = depot;
        this.materialiseur = materialiseur;
        this.racineLocale = racineLocale;
        this.pause = pause;
    }

    private static void dormir(long millisecondes) {
        try {
            Thread.sleep(millisecondes);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("attente interrompue", e);
        }
    }

    /** Ce que {@link #verifier()} appelle quand un nouvel ensemble est prêt, avec son répertoire. */
    public void surChangement(Consumer<Path> appliquer) {
        this.appliquer = appliquer;
    }

    /** Le répertoire de l'ensemble chargé ; échoue tant qu'aucun ensemble n'est chargé. */
    public Path courant() {
        Path chemin = courant;
        if (chemin == null) {
            throw new IllegalStateException("aucun ensemble de configuration chargé");
        }
        return chemin;
    }

    public synchronized void verifier() {
        var ensemble = depot.ensembleActif();
        if (ensemble.isEmpty() || ensemble.get().numero() == numeroCharge) {
            return;
        }
        Path dossier = charger(ensemble.get());
        var rappel = appliquer;
        if (rappel != null) {
            rappel.accept(dossier);
        }
    }

    /**
     * Au démarrage : si la base n'a aucun ensemble, appelle l'amorce de la cheffe (qui scrute sans stabilité et active) ;
     * attend ensuite un ensemble actif jusqu'à {@code attente}, le charge sans appeler {@link #surChangement} et rend son
     * répertoire.
     */
    public synchronized Path amorcer(Duration attente, Runnable amorceDeLaCheffe) {
        if (depot.ensembleActif().isEmpty()) {
            amorceDeLaCheffe.run();
        }
        long restant = attente.toMillis();
        while (true) {
            var ensemble = depot.ensembleActif();
            if (ensemble.isPresent()) {
                return charger(ensemble.get());
            }
            if (restant <= 0) {
                throw new IllegalStateException("aucune configuration active après " + attente);
            }
            pause.accept(PAS_MS);
            restant -= PAS_MS;
        }
    }

    private Path charger(Ensemble ensemble) {
        var lots = new LinkedHashMap<String, Lot>();
        for (long id : ensemble.lots()) {
            Lot lot = depot.lot(id).orElseThrow(() -> new IllegalStateException("lot de l'ensemble introuvable : " + id));
            lots.put(lot.application(), lot);
        }
        Path dossier = racineLocale.resolve(String.valueOf(ensemble.numero()));
        supprimer(dossier);
        try {
            Files.createDirectories(dossier);
        } catch (IOException e) {
            throw new UncheckedIOException("répertoire local impossible : " + dossier, e);
        }
        materialiseur.ecrire(lots, dossier);
        long precedent = numeroCharge;
        courant = dossier;
        numeroCharge = ensemble.numero();
        nettoyer(ensemble.numero(), precedent);
        return dossier;
    }

    /** Ne garde que l'ensemble chargé et le précédent. */
    private void nettoyer(long actuel, long precedent) {
        try (Stream<Path> fils = Files.list(racineLocale)) {
            for (Path enfant : fils.toList()) {
                String nom = enfant.getFileName().toString();
                if (nom.matches("\\d+") && Long.parseLong(nom) != actuel && Long.parseLong(nom) != precedent) {
                    supprimer(enfant);
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("répertoire local illisible : " + racineLocale, e);
        }
    }

    private static void supprimer(Path dossier) {
        if (!Files.exists(dossier)) {
            return;
        }
        try (Stream<Path> chemins = Files.walk(dossier)) {
            chemins.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
        } catch (IOException e) {
            throw new UncheckedIOException("suppression impossible : " + dossier, e);
        }
    }
}
