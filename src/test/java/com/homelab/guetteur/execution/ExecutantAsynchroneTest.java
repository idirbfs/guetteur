package com.homelab.guetteur.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ExecutantAsynchroneTest {

    @TempDir
    Path plugins;

    private String plugin(String nom, String corps) throws IOException {
        Path script = plugins.resolve(nom);
        Files.writeString(script, "#!/bin/sh\n" + corps + "\n");
        Files.setPosixFilePermissions(script, PosixFilePermissions.fromString("rwx------"));
        return script.toString();
    }

    private Executant executant(Duration delai) {
        return new Executant(List.of(plugins), delai);
    }

    private static long fichiersTemporaires() throws IOException {
        try (Stream<Path> s = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
            return s.filter(p -> p.getFileName().toString().startsWith("guetteur-sortie-")).count();
        }
    }

    @Test
    void lAppelRendLaMainAvantLaFinDuPlugin() throws Exception {
        var futur = executant(Duration.ofSeconds(5)).executerAsync(List.of(plugin("lent", "sleep 1; echo FINI")));
        assertFalse(futur.isDone(), "rendu tout de suite, plugin encore en cours");
        var r = futur.get(5, TimeUnit.SECONDS);
        assertEquals(0, r.code());
        assertEquals("FINI", r.sortie());
    }

    @Test
    void aucunFilNEstRetenuPendantQueLesProcessusTournent() throws Exception {
        var executant = executant(Duration.ofSeconds(10));
        String lent = plugin("lent", "sleep 1; echo OK");
        var avant = new java.util.HashSet<>(Thread.getAllStackTraces().keySet());
        var futurs = new ArrayList<java.util.concurrent.CompletableFuture<ResultatControle>>();
        for (int i = 0; i < 40; i++) {
            futurs.add(executant.executerAsync(List.of(lent)));
        }
        Thread.sleep(400);
        // seuls restent les « process reaper » du JDK (un par processus, hors de notre main) : ni lecteurs ni attente
        var ajoutes = Thread.getAllStackTraces().keySet().stream().filter(t -> !avant.contains(t)).map(Thread::getName)
                .filter(n -> !n.startsWith("process reaper")).toList();
        assertEquals(List.of(), ajoutes, "fils de plateforme ajoutés autres que les reapers du JDK");
        for (var f : futurs) {
            assertEquals("OK", f.get(10, TimeUnit.SECONDS).sortie());
        }
    }

    @Test
    void uneGrosseSortieNeBloquePasLePlugin() throws Exception {
        var r = executant(Duration.ofSeconds(5)).executerAsync(List.of(plugin("bavard",
                "head -c 300000 /dev/zero | tr '\\0' x; echo; echo FIN; exit 1"))).get(10, TimeUnit.SECONDS);
        assertEquals(1, r.code(), "le plugin est allé au bout, pas de délai dépassé");
        assertTrue(r.sortie().length() <= 8192, "sortie tronquée, longueur " + r.sortie().length());
    }

    @Test
    void lAnnulationTueLeProcessusEtSesEnfants() throws Exception {
        Path pid = plugins.resolve("pid");
        var futur = executant(Duration.ofSeconds(30)).executerAsync(List.of(plugin("long",
                "sleep 60 & echo $! > '" + pid + "'; wait")));
        for (int i = 0; i < 50 && !Files.exists(pid); i++) {
            Thread.sleep(50);
        }
        long enfant = Long.parseLong(Files.readString(pid).strip());
        assertTrue(ProcessHandle.of(enfant).isPresent(), "l'enfant tourne");
        futur.cancel(true);
        for (int i = 0; i < 60 && enVie(enfant); i++) {
            Thread.sleep(50);
        }
        assertFalse(enVie(enfant), "enfant tué avec le groupe");
    }

    /** Un zombie est mort : sans PID 1 qui récolte les orphelins (conteneur de build), un enfant tué y reste affiché. */
    private static boolean enVie(long pid) throws IOException {
        Path etat = Path.of("/proc/" + pid + "/stat");
        if (!Files.exists(etat)) {
            return false;
        }
        try {
            String ligne = Files.readString(etat);
            return ligne.charAt(ligne.lastIndexOf(')') + 2) != 'Z';
        } catch (IOException e) {
            return false;
        }
    }

    @Test
    void leDelaiTueLePluginSansLaisserDeFichier() throws Exception {
        long avant = fichiersTemporaires();
        var r = executant(Duration.ofMillis(300)).executerAsync(List.of(plugin("bloque", "sleep 30")))
                .get(5, TimeUnit.SECONDS);
        assertEquals(2, r.code());
        assertTrue(r.sortie().contains("délai dépassé"));
        assertEquals(avant, fichiersTemporaires(), "fichier de sortie supprimé");
        var ok = executant(Duration.ofSeconds(5)).executerAsync(List.of(plugin("ok", "echo bon"))).get(5, TimeUnit.SECONDS);
        assertEquals("bon", ok.sortie());
        assertEquals(avant, fichiersTemporaires(), "fichier de sortie supprimé après un succès aussi");
    }
}
