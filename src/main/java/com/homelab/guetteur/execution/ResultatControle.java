package com.homelab.guetteur.execution;

public record ResultatControle(int code, String sortie, String mesures, String suite, long dureeMs) {
}
