package com.homelab.app.scheduler.run;

import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.scheduler.VariableService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/** Les secrets ajoutés par un exécuteur (ex. mot de passe d'une connexion) sont masqués dans les détails. */
class ExecutorSupportSecretsTest {

    /** Exécuteur minimal : capture les détails transmis au RunStateService. */
    private static final class Sonde extends ExecutorSupport {

        Sonde(AtomicReference<String> details) {
            super(new RunStateService(null, null, null, null, null) {
                @Override
                public void markTerminal(Run run, RunStatus s, Integer code, String ref, String d) {
                    details.set(d);
                }
            }, new VariableService(null) {
                @Override
                public Set<String> secretValues(Run run) {
                    return Set.of();
                }
            });
        }

        void reussir(Run run, Set<String> secrets, String sortie) {
            ajouterSecrets(run, secrets);
            succeed(run, 0, "ref", sortie);
        }
    }

    private static Run run(long id) {
        Run run = new Run();
        ReflectionTestUtils.setField(run, "id", id);
        return run;
    }

    @Test
    void secretAjouteMasqueDansLesDetails() {
        AtomicReference<String> recu = new AtomicReference<>();
        new Sonde(recu).reussir(run(42L), Set.of("tr0p-secret"), "sortie tr0p-secret fin");
        assertThat(recu.get()).isEqualTo("sortie *** fin");
    }

    @Test
    void secretAjouteMasqueSousSaFormeEchappeeJson() {
        AtomicReference<String> recu = new AtomicReference<>();
        new Sonde(recu).reussir(run(43L), Set.of("a\"b"), "{\"p\":\"a\\\"b\"}");
        assertThat(recu.get()).doesNotContain("a\\\"b").contains("***");
    }
}
