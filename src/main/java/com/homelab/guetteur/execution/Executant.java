package com.homelab.guetteur.execution;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/** Lance un plugin sans shell, dans les seuls répertoires autorisés, avec un délai maximal. */
public class Executant {

    private static final int SORTIE_MAX = 8192;

    private final List<Path> repertoires;
    private final Duration delai;
    private final ScheduledExecutorService gardien;

    public Executant(List<Path> repertoires, Duration delai) {
        this.repertoires = repertoires.stream().map(Path::normalize).toList();
        this.delai = delai;
        var pool = new ScheduledThreadPoolExecutor(2, Thread.ofPlatform().daemon().name("gardien-delai-", 0).factory());
        pool.setRemoveOnCancelPolicy(true);
        this.gardien = pool;
    }

    public ResultatControle executer(List<String> arguments) {
        long debut = System.nanoTime();
        Path plugin = Path.of(arguments.getFirst()).normalize();
        if (!plugin.isAbsolute() || repertoires.stream().noneMatch(plugin::startsWith)) {
            return echec("plugin non autorisé : " + plugin, debut);
        }
        var commande = new ProcessBuilder(arguments).redirectErrorStream(true);
        commande.environment().clear();
        commande.environment().put("PATH", "/usr/sbin:/usr/bin:/sbin:/bin");
        commande.environment().put("LC_ALL", "C.UTF-8");
        Process processus;
        try {
            processus = commande.start();
        } catch (IOException e) {
            return echec("lancement impossible : " + plugin, debut);
        }
        ScheduledFuture<?> coupure = gardien.schedule(() -> tuer(processus), delai.toMillis(), TimeUnit.MILLISECONDS);
        try (InputStream sortie = processus.getInputStream()) {
            processus.getOutputStream().close();
            String texte = new String(sortie.readNBytes(SORTIE_MAX), StandardCharsets.UTF_8);
            sortie.transferTo(OutputStream.nullOutputStream());
            int code = processus.waitFor();
            return coupure.cancel(false) ? lire(code, texte, debut) : depasse(debut);
        } catch (IOException e) {
            // tuer un processus ferme aussi son flux : une coupure arrive ici autant que ci-dessus
            boolean coupe = !coupure.cancel(false);
            tuer(processus);
            return coupe ? depasse(debut) : echec("sortie illisible", debut);
        } catch (InterruptedException e) {
            tuer(processus);
            Thread.currentThread().interrupt();
            return echec("interrompu", debut);
        } finally {
            coupure.cancel(false);
        }
    }

    private ResultatControle depasse(long debut) {
        return new ResultatControle(2, "(délai dépassé après " + delai.toMillis() + " ms)", "", "", duree(debut));
    }

    private static void tuer(Process processus) {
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
