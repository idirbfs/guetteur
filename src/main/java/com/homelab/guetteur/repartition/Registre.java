package com.homelab.guetteur.repartition;

import java.util.List;
import java.util.Optional;

/** Ce que les réplicas partagent pour se répartir les hôtes : présence, chef, affectation publiée. */
public interface Registre extends AutoCloseable {

    /** Signale que ce réplica est vivant ; il le reste {@code duree} sans nouvel appel. */
    void annoncer(int indice);

    /** Les réplicas dont le signal n'a pas expiré, triés. */
    List<Integer> vivants();

    /** Vrai si ce réplica est le chef, qu'il le soit déjà ou le devienne à l'instant (le chef d'avant a expiré). */
    boolean chef();

    /** Numéro de la dernière affectation publiée, 0 s'il n'y en a pas : peu coûteux, interrogé souvent. */
    long generation();

    Optional<Affectation> lire();

    /**
     * Ce réplica ne supervise plus que les hôtes de l'affectation {@code generation} : ceux qu'elle donne à d'autres ne
     * sont plus contrôlés ici, et leur dernier état est écrit.
     */
    void acquitter(long generation, int indice);

    /** Les réplicas qui ont acquitté l'affectation {@code generation} ou une plus récente. */
    java.util.Set<Integer> acquittes(long generation);

    /** Remplace l'affectation, et seulement après elle le numéro de génération que les autres surveillent. */
    void publier(Affectation affectation);

    @Override
    void close();
}
