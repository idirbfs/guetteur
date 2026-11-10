package com.homelab.app.tempsreel;

import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.WebSocketMessage;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/** Canal de test : mémorise les trames texte déposées dans une session. */
final class CanalCapture implements SessionTempsReel.Canal {

    final List<String> trames = new CopyOnWriteArrayList<>();

    @Override
    public void envoyer(WebSocketMessage<?> message) {
        trames.add(String.valueOf(message.getPayload()));
    }

    @Override
    public void fermer(CloseStatus statut) {
        // rien
    }

    /** Attend (au plus 5 s) que le nombre de trames soit atteint. */
    void attendre(int nombre) throws InterruptedException {
        long fin = System.currentTimeMillis() + 5000;
        while (trames.size() < nombre && System.currentTimeMillis() < fin) {
            Thread.sleep(5);
        }
    }
}
