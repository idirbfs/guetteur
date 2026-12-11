package com.homelab.guetteur.execution;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Lance un plugin sans shell, dans les seuls répertoires autorisés, avec un délai maximal. */
public class Executant {

    private static final int SORTIE_MAX = 8192;
    /** Laissé à la sortie après la fin du plugin, avant de conclure qu'un enfant la retient. */
    private static final long GRACE_MS = 500;
    /** Donne au plugin son propre groupe de processus, pour le tuer avec ses enfants. */
    private static final String SETSID = "/usr/bin/setsid";

    private final List<Path> repertoires;
    private final Duration delai;
    // des fils ordinaires : la lecture d'un tube bloque son porteur, même dans un fil virtuel
    private final ExecutorService lecteurs =
            Executors.newCachedThreadPool(Thread.ofPlatform().daemon().name("lecture-", 0).factory());

    private static final ClientNrpe NRPE = new ClientNrpe();

    private final boolean nrpeInterne;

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

    /** Vrai si le contrôle se fait par le réseau seul, sans processus : il n'occupe alors aucun fil de plateforme. */
    public boolean sansProcessus(List<String> arguments) {
        return nrpeInterne && permet(arguments.getFirst())
                && Path.of(arguments.getFirst()).getFileName().toString().equals("check_nrpe")
                && OptionsCheckNrpe.lire(arguments.subList(1, arguments.size())).isPresent();
    }

    /** {@code null} si l'appelant est interrompu : un arrêt ne doit pas fabriquer d'état. */
    public ResultatControle executer(List<String> arguments) {
        long debut = System.nanoTime();
        String plugin = arguments.getFirst();
        if (!permet(plugin)) {
            return echec("plugin non autorisé : " + Path.of(plugin).normalize(), debut);
        }
        if (nrpeInterne && Path.of(plugin).getFileName().toString().equals("check_nrpe")) {
            var options = OptionsCheckNrpe.lire(arguments.subList(1, arguments.size()));
            if (options.isPresent()) {
                return nrpe(options.get(), debut);
            }
        }
        if (!Files.isExecutable(Path.of(plugin))) {
            return echec("lancement impossible : " + plugin, debut);
        }
        var complete = new ArrayList<String>(arguments.size() + 1);
        complete.add(SETSID);
        complete.addAll(arguments);
        var commande = new ProcessBuilder(complete).redirectErrorStream(true);
        commande.environment().clear();
        commande.environment().put("PATH", "/usr/sbin:/usr/bin:/sbin:/bin");
        commande.environment().put("LC_ALL", "C.UTF-8");
        Process processus;
        try {
            processus = commande.start();
        } catch (IOException e) {
            return echec("lancement impossible : " + plugin, debut);
        }
        var lu = new ByteArrayOutputStream();
        Future<?> lecture = lecteurs.submit(() -> copier(processus.getInputStream(), lu));
        try {
            processus.getOutputStream().close();
            if (!processus.waitFor(delai.toMillis(), TimeUnit.MILLISECONDS)) {
                tuer(processus);
                return depasse(debut);
            }
            if (!attendre(lecture)) {
                tuer(processus);
                attendre(lecture);
            }
            return lire(processus.exitValue(), lu.toString(StandardCharsets.UTF_8), debut);
        } catch (IOException e) {
            tuer(processus);
            return echec("sortie illisible", debut);
        } catch (InterruptedException e) {
            tuer(processus);
            Thread.currentThread().interrupt();
            return null;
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
            if (Thread.currentThread().isInterrupted()) {
                return null;
            }
            return new ResultatControle(2, e.getMessage(), "", "", duree(debut));
        }
    }

    private static boolean attendre(Future<?> lecture) throws InterruptedException {
        try {
            lecture.get(GRACE_MS, TimeUnit.MILLISECONDS);
            return true;
        } catch (TimeoutException e) {
            return false;
        } catch (ExecutionException e) {
            return true;
        }
    }

    /** Garde le début de la sortie et vide le reste, pour que le plugin ne bloque pas sur un tube plein. */
    private static void copier(InputStream sortie, ByteArrayOutputStream lu) {
        var tampon = new byte[4096];
        try (sortie) {
            for (int n = sortie.read(tampon); n >= 0; n = sortie.read(tampon)) {
                lu.write(tampon, 0, Math.min(n, Math.max(0, SORTIE_MAX - lu.size())));
            }
        } catch (IOException e) {
            // le processus a été tué : ce qui est lu reste valable
        }
    }

    private ResultatControle depasse(long debut) {
        return new ResultatControle(2, "(délai dépassé après " + delai.toMillis() + " ms)", "", "", duree(debut));
    }

    private static void tuer(Process processus) {
        try {
            // le groupe entier : un enfant orphelin n'apparaît plus parmi les descendants
            new ProcessBuilder("/bin/kill", "-s", "KILL", "--", "-" + processus.pid())
                    .redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start()
                    .waitFor(GRACE_MS, TimeUnit.MILLISECONDS);
        } catch (IOException e) {
            // sans /bin/kill, au moins le processus et ses descendants
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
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
