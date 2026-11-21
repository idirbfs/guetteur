package com.homelab.app.tempsreel;

import java.util.function.Consumer;

/**
 * Transport Pub/Sub entre répliques pour les indices temps réel (#152) : Redis en production ({@link CanalLettuce}),
 * en mémoire dans les tests. Un message publié est remis à tous les abonnés, l'émetteur compris ; livraison au mieux
 * (un abonné déconnecté manque les messages de la coupure), comme le contrat des indices.
 */
public interface CanalRepliques {

    /** Publie un message ; faux s'il n'a pas pu l'être (non connecté, échec, délai) : l'appelant se replie. Ne lève jamais. */
    boolean publier(String message);

    /** Abonne {@code recepteur} au canal ; appelé une fois au démarrage, le transport se réabonne seul après une coupure. */
    void abonner(Consumer<String> recepteur);

    /** Vrai si le transport est connecté (une publication a des chances d'aboutir). */
    boolean connecte();

    void fermer();
}
