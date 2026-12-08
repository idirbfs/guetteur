package com.homelab.guetteur;

import java.nio.file.Path;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
public class GuetteurApplication {

    /** Le processus se termine avec ce code pour être relancé par son lanceur. */
    static final int REDEMARRER = 75;

    public static void main(String[] args) {
        if (args.length == 2 && args[0].equals("--verifier")) {
            System.exit(Verification.executer(Path.of(args[1]), System.out));
        }
        SpringApplication.run(GuetteurApplication.class, args);
    }
}
