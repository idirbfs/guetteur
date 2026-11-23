package com.homelab.app.execution.lecture;

import java.time.Instant;
import java.util.Map;

/** Lecture tolérante des champs bruts du magasin : absent ou vide = inconnu ; instants en ISO-8601 ou en millisecondes. */
final class Champs {

    private Champs() {
    }

    static String texte(String s) {
        return s == null || s.isEmpty() ? null : s;
    }

    static Instant instant(String s) {
        if (s == null || s.isEmpty()) {
            return null;
        }
        return s.chars().allMatch(Character::isDigit) ? Instant.ofEpochMilli(Long.parseLong(s)) : Instant.parse(s);
    }

    static Long longueOuNull(String s) {
        return s == null || s.isEmpty() ? null : Long.valueOf(s);
    }

    static long longue(Map<String, String> h, String nom, long defaut) {
        Long v = longueOuNull(h.get(nom));
        return v == null ? defaut : v;
    }

    static Integer entier(String s) {
        return s == null || s.isEmpty() ? null : Integer.valueOf(s);
    }

    static boolean booleen(String s) {
        return "1".equals(s) || "true".equalsIgnoreCase(s);
    }
}
