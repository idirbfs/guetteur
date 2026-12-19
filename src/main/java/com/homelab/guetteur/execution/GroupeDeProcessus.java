package com.homelab.guetteur.execution;

import java.io.IOException;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.util.concurrent.TimeUnit;

/**
 * Tue le groupe de processus d'un plugin ({@code setsid} en fait un chef de groupe : son identifiant est celui du groupe).
 * Appelle {@code kill(-pgid, SIGKILL)} de libc par l'API FFM : sans processus à lancer, donc utilisable après chaque contrôle.
 * Sans libc accessible, repli sur {@code /bin/kill}.
 */
final class GroupeDeProcessus {

    private static final int SIGKILL = 9;
    private static final MethodHandle KILL = chercherKill();

    private GroupeDeProcessus() {
    }

    private static MethodHandle chercherKill() {
        try {
            var linker = Linker.nativeLinker();
            return linker.downcallHandle(linker.defaultLookup().find("kill").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.JAVA_INT, ValueLayout.JAVA_INT));
        } catch (RuntimeException | LinkageError e) {
            return null;
        }
    }

    /** Sans effet si le groupe est déjà vide. */
    static void tuer(long pid) {
        if (KILL != null) {
            try {
                @SuppressWarnings("unused") // invokeExact exige le type de retour exact : le résultat est ignoré
                int ignore = (int) KILL.invokeExact(-(int) pid, SIGKILL);
                return;
            } catch (Throwable e) { // NOSONAR java:S1181 : invokeExact déclare Throwable ; le repli ci-dessous couvre toute panne
                // repli ci-dessous
            }
        }
        try {
            new ProcessBuilder("/bin/kill", "-s", "KILL", "--", "-" + pid).redirectErrorStream(true)  // NOSONAR S4721 : commande fixe, seul le numéro de groupe vient du processus lancé
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).start().waitFor(500, TimeUnit.MILLISECONDS);
        } catch (IOException e) {
            // sans /bin/kill, l'appelant tue au moins le processus
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
