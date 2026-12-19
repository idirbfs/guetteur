package com.homelab.guetteur.execution;

import java.io.File;
import java.io.IOException;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * Lance un plugin sans shell, dans les seuls répertoires autorisés, avec un délai maximal.
 *
 * <p>L'exécution est asynchrone : aucun fil n'attend le processus. Sa sortie va dans un fichier temporaire (lire un tube
 * bloque un fil de plateforme, même depuis un fil virtuel), {@link Process#onExit()} signale la fin et le délai court sur
 * le même futur. Un plugin ne reste donc jamais bloqué sur un tube plein. Après une fin normale, rien n'est tué : un
 * enfant que le plugin aurait lancé en arrière-plan continue.
 */
public class Executant {

    /** Donne au plugin son propre groupe de processus, pour le tuer avec ses enfants. */

    private final List<Path> repertoires;
    private final Duration delai;
    /** Les fins de processus, les délais et les appels NRPE s'y traitent : un fil virtuel par événement. */
    private final ExecutorService fils =
            Executors.newThreadPerTaskExecutor(Thread.ofVirtual().name("executant-", 0).factory());

    private static final ClientNrpe NRPE = new ClientNrpe();
    private static final Path REPERTOIRE_SORTIES = Path.of(System.getProperty("java.io.tmpdir"));
    private static final long PID = ProcessHandle.current().pid();
    private final java.util.concurrent.atomic.AtomicLong compteur = new java.util.concurrent.atomic.AtomicLong();

    private final boolean nrpeInterne;
    private volatile int sortieMax = 8192;
    private volatile String setsid = "/usr/bin/setsid";

    /** @param sortieMax octets de sortie d'un plugin gardés ; @param setsid programme qui isole un plugin dans son groupe */
    public Executant avecReglages(int sortieMax, String setsid) {
        this.sortieMax = sortieMax;
        this.setsid = setsid;
        return this;
    }

    public Executant(List<Path> repertoires, Duration delai) {
        this(repertoires, delai, true);
    }

    /**
     * @param nrpeInterne les appels {@code check_nrpe} aux options connues passent par {@link ClientNrpe}, sans lancer de
     *        processus ; le binaire n'est alors pas nécessaire
     */
    public Executant(List<Path> repertoires, Duration delai, boolean nrpeInterne) {
        this.repertoires = repertoires.stream().map(Path::normalize).toList();
        this.delai = delai;
        this.nrpeInterne = nrpeInterne;
    }

    public boolean permet(String plugin) {
        Path chemin = Path.of(plugin).normalize();
        return chemin.isAbsolute() && repertoires.stream().anyMatch(chemin::startsWith);
    }

    /** Vrai si le contrôle se fait par le réseau seul, sans processus. */
    public boolean sansProcessus(List<String> arguments) {
        return nrpeInterne && permet(arguments.getFirst())
                && "check_nrpe".equals(Path.of(arguments.getFirst()).getFileName().toString())
                && OptionsCheckNrpe.lire(arguments.subList(1, arguments.size())).isPresent();
    }

    /** Attend le résultat. {@code null} si l'appelant est interrompu : un arrêt ne doit pas fabriquer d'état. */
    public ResultatControle executer(List<String> arguments) {
        var futur = executerAsync(arguments);
        try {
            return futur.get();
        } catch (InterruptedException e) {
            futur.cancel(true);
            Thread.currentThread().interrupt();
            return null;
        } catch (ExecutionException e) {
            throw new IllegalStateException(e.getCause());
        }
    }

    /**
     * Lance le contrôle et rend la main. Le futur se termine par le résultat ; l'annuler tue le processus et ses enfants.
     */
    public CompletableFuture<ResultatControle> executerAsync(List<String> arguments) {
        long debut = System.nanoTime();
        String plugin = arguments.getFirst();
        if (!permet(plugin)) {
            return CompletableFuture.completedFuture(echec("plugin non autorisé : " + Path.of(plugin).normalize(), debut));
        }
        if (nrpeInterne && "check_nrpe".equals(Path.of(plugin).getFileName().toString())) {
            var options = OptionsCheckNrpe.lire(arguments.subList(1, arguments.size()));
            if (options.isPresent()) {
                return CompletableFuture.supplyAsync(() -> nrpe(options.get(), debut), fils);
            }
        }
        if (!Files.isExecutable(Path.of(plugin))) {
            return CompletableFuture.completedFuture(echec("lancement impossible : " + plugin, debut));
        }
        var complete = new ArrayList<String>(arguments.size() + 1);
        complete.add(setsid);
        complete.addAll(arguments);
        Path sortie;
        try {
            // un compteur plutôt qu'un nom aléatoire (SecureRandom coûte à chaque contrôle) ; lisible du seul propriétaire
            sortie = Files.createFile(REPERTOIRE_SORTIES.resolve("guetteur-sortie-" + PID + "-" + compteur.incrementAndGet()),  // NOSONAR S5443 : fichier créé en rw------- par ce processus, nom non prévisible pour un tiers sans droits
                    PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        } catch (IOException e) {
            return CompletableFuture.completedFuture(echec("sortie illisible", debut));
        }
        var commande = new ProcessBuilder(complete).redirectErrorStream(true)  // NOSONAR S4721 : arguments = commande de la configuration, dont le plugin est dans un répertoire autorisé ; jamais de shell
                .redirectInput(new File("/dev/null")).redirectOutput(sortie.toFile());
        commande.environment().clear();
        commande.environment().put("PATH", "/usr/sbin:/usr/bin:/sbin:/bin");
        commande.environment().put("LC_ALL", "C.UTF-8");
        Process processus;
        try {
            processus = commande.start();
        } catch (IOException e) {
            supprimer(sortie);
            return CompletableFuture.completedFuture(echec("lancement impossible : " + plugin, debut));
        }
        var resultat = new CompletableFuture<ResultatControle>();
        var fin = processus.onExit().orTimeout(delai.toMillis(), TimeUnit.MILLISECONDS);
        fin.whenCompleteAsync((termine, erreur) -> {
            try {
                if (erreur != null) {
                    tuer(processus);
                    resultat.complete(depasse(debut));
                } else {
                    // un enfant resté en arrière-plan ne survit pas au contrôle
                    GroupeDeProcessus.tuer(processus.pid());
                    resultat.complete(lire(processus.exitValue(), contenu(sortie), debut));
                }
            } catch (RuntimeException e) {
                resultat.complete(echec("sortie illisible", debut));
            } finally {
                supprimer(sortie);
            }
        }, fils);
        resultat.whenCompleteAsync((r, e) -> {
            if (resultat.isCancelled()) {
                tuer(processus);
                supprimer(sortie);
            }
        }, fils);
        return resultat;
    }

    private String contenu(Path sortie) {
        try (var entree = Files.newInputStream(sortie)) {
            return new String(entree.readNBytes(sortieMax), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void supprimer(Path fichier) {
        try {
            Files.deleteIfExists(fichier);
        } catch (IOException e) {
            // /tmp nettoyé de toute façon au redémarrage
        }
    }

    /** Même résultat que {@code check_nrpe} : le code du démon, ou CRITICAL (UNKNOWN si délai et {@code -u}) en cas d'erreur. */
    private ResultatControle nrpe(OptionsCheckNrpe o, long debut) {
        var limite = o.delai().compareTo(delai) < 0 ? o.delai() : delai;
        try {
            var reponse = NRPE.interroger(o.hote(), o.port(), o.commande(), limite, o.tls());
            return lire(reponse.code(), reponse.texte(), debut);
        } catch (SocketTimeoutException e) {
            return new ResultatControle(o.inconnuSiDelai() ? 3 : 2, e.getMessage(), "", "", duree(debut));
        } catch (IOException e) {
            return new ResultatControle(2, e.getMessage(), "", "", duree(debut));
        }
    }

    private ResultatControle depasse(long debut) {
        return new ResultatControle(2, "(délai dépassé après " + delai.toMillis() + " ms)", "", "", duree(debut));
    }

    private static void tuer(Process processus) {
        // le groupe entier : un enfant orphelin n'apparaît plus parmi les descendants
        GroupeDeProcessus.tuer(processus.pid());
        processus.descendants().forEach(ProcessHandle::destroyForcibly);
        processus.destroyForcibly();
    }

    private static ResultatControle lire(int code, String texte, long debut) {
        String[] lignes = texte.strip().split("\n", 2);
        String[] premiere = lignes[0].split("\\|", 2);
        int etat = code >= 0 && code <= 3 ? code : 3;
        String sortie = premiere[0].strip() + (etat == code ? "" : " (code retour " + code + ")");
        return new ResultatControle(etat, sortie, premiere.length > 1 ? premiere[1].strip() : "",
                lignes.length > 1 ? lignes[1].strip() : "", duree(debut));
    }

    private static ResultatControle echec(String message, long debut) {
        return new ResultatControle(3, message, "", "", duree(debut));
    }

    private static long duree(long debut) {
        return (System.nanoTime() - debut) / 1_000_000;
    }
}
