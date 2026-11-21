package com.homelab.app.scheduler;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Exclusion locale des passages du moteur sur une instance (#141) : un seul passage à la fois (tick complet, créneaux,
 * avancement), avec <b>priorité au tick complet</b>.
 *
 * <p>Sous charge, l'avancement est redemandé à chaque fin de run ({@code ReveilMoteur}) et reprend le verrou dès qu'il est
 * libre : un tick complet qui se contentait d'un {@code tryLock()} ne passait plus jamais (0 en 10 min au test de charge
 * du 2026-11-21), et avec lui la réconciliation des orphelins et la détection des dépassements. Désormais le tick complet
 * annonce son attente et attend le verrou ; tant qu'il l'annonce, les passages sans attente cèdent ({@code OCCUPE} : leurs
 * appelants rejouent leur signal, et le tick complet fait lui-même avancer les productions).
 */
public class ExclusionMoteur {

    private final ReentrantLock verrou = new ReentrantLock();
    private final AtomicInteger completsEnAttente = new AtomicInteger();

    /** Avancement ou créneaux : entre seulement si le verrou est libre et qu'aucun tick complet n'attend. */
    public boolean entrerSansAttente() {
        if (completsEnAttente.get() > 0) {
            return false;
        }
        return verrou.tryLock();
    }

    /**
     * Tick complet : annonce son attente (les passages sans attente cèdent) et attend le verrou au plus {@code attenteMs}.
     * Faux si le délai est écoulé ou si le fil est interrompu.
     */
    public boolean entrerComplet(long attenteMs) {
        completsEnAttente.incrementAndGet();
        try {
            return verrou.tryLock(Math.max(0, attenteMs), TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        } finally {
            completsEnAttente.decrementAndGet();
        }
    }

    /** Vrai tant qu'un tick complet attend le verrou (tests, diagnostic). */
    public boolean completEnAttente() {
        return completsEnAttente.get() > 0;
    }

    /** Libère le verrou pris par {@link #entrerSansAttente()} ou {@link #entrerComplet(long)}. */
    public void sortir() {
        verrou.unlock();
    }
}
