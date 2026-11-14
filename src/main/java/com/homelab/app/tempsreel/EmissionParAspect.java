package com.homelab.app.tempsreel;

import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.RunStatus;
import org.aspectj.lang.annotation.AfterReturning;
import org.aspectj.lang.annotation.Aspect;
import org.springframework.stereotype.Component;

/**
 * Émission automatique sur les points de passage uniques des changements d'état :
 * <ul>
 *   <li>les CAS SQL {@code RunRepository.cas} et {@code ProductionRepository.cas} / {@code casTerminal} : toutes les
 *       transitions de {@code RunStateService}, la réconciliation des orphelins et le forçage OK y passent ;</li>
 *   <li>le CAS de remise à un agent {@code RunRepository.remettreAgent} ({@code PENDING -> RUNNING} d'un run
 *       {@code AGENT}) et le CAS du résultat d'un agent {@code RunRepository.terminerAgent} ({@code RUNNING ->
 *       DONE_OK / DONE_KO}, ou {@code PENDING} pour une relance). Les UPDATE ciblés {@code marquerRecu} /
 *       {@code marquerRenvoi} / {@code demarrageAgent} ne changent pas le statut : aucun événement ;</li>
 *   <li>{@code ChainRepository.bumpVersion} / {@code compareAndBump} : la version de conception d'une chaîne est
 *       incrémentée par la publication et par tous les écrans hérités (règle de CLAUDE.md), donc chaque
 *       changement de conception est annoncé sans rien ajouter à l'écran.</li>
 * </ul>
 * L'événement n'est émis que si le CAS a réellement modifié une ligne, et seulement après le commit de la
 * transaction englobante ({@link PublicateurTempsReel#publier}). Les actions qui changent l'état sans CAS
 * (maintien, relance, création de production…) appellent le publicateur explicitement.
 */
@Aspect
@Component
class EmissionParAspect {

    private final PublicateurTempsReel publicateur;

    EmissionParAspect(PublicateurTempsReel publicateur) {
        this.publicateur = publicateur;
    }

    @AfterReturning(pointcut = "execution(int com.homelab.app.repository.RunRepository.cas(..)) && args(id, expected, target, ..)",
            returning = "lignes")
    void transitionDeRun(Long id, RunStatus expected, RunStatus target, int lignes) {
        if (lignes == 1) {
            publicateur.publier(EvenementTempsReel.run(id, target.name()));
        }
    }

    @AfterReturning(pointcut = "execution(int com.homelab.app.repository.RunRepository.remettreAgent(..)) && args(id, ..)",
            returning = "lignes")
    void remiseAUnAgent(Long id, int lignes) {
        if (lignes == 1) {
            publicateur.publier(EvenementTempsReel.run(id, RunStatus.RUNNING.name()));
        }
    }

    @AfterReturning(pointcut = "execution(int com.homelab.app.repository.RunRepository.terminerAgent(..))"
            + " && args(id, lancementId, cible, ..)", returning = "lignes")
    void resultatDAgent(Long id, String lancementId, RunStatus cible, int lignes) {
        if (lignes == 1) {
            publicateur.publier(EvenementTempsReel.run(id, cible.name()));
        }
    }

    @AfterReturning(pointcut = "execution(int com.homelab.app.repository.ProductionRepository.cas*(..)) && args(id, expected, target, ..)",
            returning = "lignes")
    void transitionDeProduction(Long id, ProductionStatus expected, ProductionStatus target, int lignes) {
        if (lignes == 1) {
            publicateur.publier(EvenementTempsReel.production(id, target.name()));
        }
    }

    @AfterReturning(pointcut = "execution(int com.homelab.app.repository.ChainRepository.bumpVersion(..)) && args(id)",
            returning = "lignes")
    void versionIncrementee(Long id, int lignes) {
        if (lignes == 1) {
            publicateur.publier(EvenementTempsReel.chaine(id));
        }
    }

    @AfterReturning(pointcut = "execution(int com.homelab.app.repository.ChainRepository.compareAndBump(..)) && args(id, expected)",
            returning = "lignes")
    void versionComparee(Long id, Long expected, int lignes) {
        if (lignes == 1) {
            publicateur.publier(EvenementTempsReel.chaine(id));
        }
    }
}
