package com.homelab.app.tempsreel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

import java.util.List;

/**
 * Les {@link AbonneEvenements} et {@link ClientsLocaux} du contexte, résolus à la première utilisation (les beans
 * des agents dépendent du temps réel : les résoudre à la construction ferait un cycle).
 */
@Component
class Abonnes {

    private static final Logger log = LoggerFactory.getLogger(Abonnes.class);

    private final ObjectProvider<AbonneEvenements> abonnes;
    private final ObjectProvider<ClientsLocaux> clients;
    private volatile List<AbonneEvenements> abonnesResolus;
    private volatile List<ClientsLocaux> clientsResolus;

    Abonnes(ObjectProvider<AbonneEvenements> abonnes, ObjectProvider<ClientsLocaux> clients) {
        this.abonnes = abonnes;
        this.clients = clients;
    }

    /** Transmet l'événement à chaque abonné ; ne lève jamais. */
    void notifier(EvenementTempsReel evenement) {
        List<AbonneEvenements> liste = abonnesResolus;
        if (liste == null) {
            liste = abonnesResolus = abonnes.orderedStream().toList();
        }
        for (AbonneEvenements abonne : liste) {
            try {
                abonne.surEvenement(evenement);
            } catch (RuntimeException e) {
                log.warn("Abonné aux événements temps réel en échec ({})", e.getClass().getSimpleName());
            }
        }
    }

    /** Nombre de clients non navigateurs connectés à cette réplique. */
    int clientsLocaux() {
        List<ClientsLocaux> liste = clientsResolus;
        if (liste == null) {
            liste = clientsResolus = clients.orderedStream().toList();
        }
        int total = 0;
        for (ClientsLocaux c : liste) {
            total += c.nombre();
        }
        return total;
    }
}
