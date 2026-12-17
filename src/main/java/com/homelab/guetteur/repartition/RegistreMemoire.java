package com.homelab.guetteur.repartition;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongSupplier;

/** Registre en mémoire, pour les essais : plusieurs {@code RegistreMemoire} d'un même {@link Commun} jouent plusieurs pods. */
public class RegistreMemoire implements Registre {

    /** Ce que partagent les pods : un « Redis » et son horloge. */
    public static final class Commun {
        private final LongSupplier horloge;
        private final Map<Integer, Long> expirations = new HashMap<>();
        private String chef;
        private long chefExpire;
        private Affectation affectation;
        private long generation;
        private final Map<Integer, Long> acquittements = new HashMap<>();

        public Commun(LongSupplier horlogeMs) {
            this.horloge = horlogeMs;
        }
    }

    private final Commun commun;
    private final String moi;
    private final Duration presence;
    private final Duration mandat;

    public RegistreMemoire(Commun commun, String moi, Duration presence, Duration mandat) {
        this.commun = commun;
        this.moi = moi;
        this.presence = presence;
        this.mandat = mandat;
    }

    @Override
    public void annoncer(int indice) {
        synchronized (commun) {
            commun.expirations.put(indice, commun.horloge.getAsLong() + presence.toMillis());
        }
    }

    @Override
    public List<Integer> vivants() {
        synchronized (commun) {
            long maintenant = commun.horloge.getAsLong();
            return new ArrayList<>(commun.expirations.entrySet().stream().filter(e -> e.getValue() > maintenant)
                    .map(Map.Entry::getKey).sorted().toList());
        }
    }

    @Override
    public boolean chef() {
        synchronized (commun) {
            long maintenant = commun.horloge.getAsLong();
            if (commun.chef == null || commun.chef.equals(moi) || commun.chefExpire <= maintenant) {
                commun.chef = moi;
                commun.chefExpire = maintenant + mandat.toMillis();
                return true;
            }
            return false;
        }
    }

    @Override
    public long generation() {
        synchronized (commun) {
            return commun.generation;
        }
    }

    @Override
    public Optional<Affectation> lire() {
        synchronized (commun) {
            return Optional.ofNullable(commun.affectation);
        }
    }

    @Override
    public void publier(Affectation affectation) {
        synchronized (commun) {
            commun.affectation = affectation;
            commun.generation = affectation.generation();
        }
    }

    @Override
    public void acquitter(long generation, int indice) {
        synchronized (commun) {
            commun.acquittements.put(indice, generation);
        }
    }

    @Override
    public java.util.Set<Integer> acquittes(long generation) {
        synchronized (commun) {
            return commun.acquittements.entrySet().stream().filter(e -> e.getValue() >= generation)
                    .map(Map.Entry::getKey).collect(java.util.stream.Collectors.toSet());
        }
    }

    @Override
    public void close() {
    }
}
