package com.homelab.app;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;

/** Le CLI {@code scripts/schedctl} : syntaxe shell valide et aide disponible. */
class SchedctlScriptTest {

    private static final Path SCRIPT = Path.of("scripts", "schedctl").toAbsolutePath();

    private static String[] executer(String... args) throws Exception {
        Process p = new ProcessBuilder(args).redirectErrorStream(true).start();
        String sortie = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
        return new String[]{String.valueOf(p.waitFor()), sortie};
    }

    @Test
    void syntaxeValide() throws Exception {
        assertThat(executer("bash", "-n", SCRIPT.toString())[0]).isEqualTo("0");
    }

    @Test
    void aideEtCommandeInconnue() throws Exception {
        String[] aide = executer("bash", SCRIPT.toString(), "help");
        assertThat(aide[0]).isEqualTo("0");
        assertThat(aide[1]).contains("Usage", "export", "import", "promote");
        assertThat(executer("bash", SCRIPT.toString(), "nimporte")[0]).isNotEqualTo("0");
    }
}
