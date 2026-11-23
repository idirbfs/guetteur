package com.homelab.app.web;

import java.util.Optional;
import java.util.Set;

/** Fabrique d'accès restreints pour les tests (le constructeur de {@link AppAuth.Acces} est propre au paquet). */
public final class AccesDeTest {

    private AccesDeTest() {
    }

    /** Accès limité à ces portées ({@code APP:<id>}, {@code ENV:<code>}). */
    public static AppAuth.Acces portees(String... portees) {
        return new AppAuth.Acces(false, Set.of(portees), id -> Optional.empty());
    }
}
