package com.homelab.app.scheduler;

import org.aspectj.lang.annotation.AfterReturning;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Component;

/**
 * Toute modification d'un élément rattaché à une chaîne bumpe sa version ({@code ChainRepository.bumpVersion} /
 * {@code compareAndBump}, règle de conception des chaînes) : on s'y accroche pour annuler les productions anticipées de la
 * chaîne, dans la transaction de la modification (déclencheur désactivé ou modifié, publication, étape, lien, variable, alerte).
 * Le service est résolu à la demande : il dépend lui-même de {@code ChainRepository}, que cet aspect conseille.
 */
@Aspect
@Component
public class AnnulationAnticipeesParAspect {

    private final ObjectProvider<ProductionsAnticipees> anticipees;

    public AnnulationAnticipeesParAspect(ObjectProvider<ProductionsAnticipees> anticipees) {
        this.anticipees = anticipees;
    }

    @AfterReturning(pointcut = "execution(int com.homelab.app.repository.ChainRepository.bumpVersion(..)) && args(id)",
            returning = "lignes")
    void apresBump(Long id, int lignes) {
        if (lignes == 1) {
            anticipees.getObject().annulerPourChaine(id);
        }
    }

    @AfterReturning(pointcut = "execution(int com.homelab.app.repository.ChainRepository.compareAndBump(..)) && args(id, expected)",
            returning = "lignes")
    void apresCompareAndBump(Long id, Long expected, int lignes) {
        if (lignes == 1) {
            anticipees.getObject().annulerPourChaine(id);
        }
    }
}
