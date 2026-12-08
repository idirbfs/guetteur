package com.homelab.guetteur.config;

public class ErreurConfiguration extends RuntimeException {

    public ErreurConfiguration(String message) {
        super(message);
    }
}
