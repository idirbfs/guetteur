package com.homelab.app.securite;

import com.homelab.app.domain.Application;
import com.homelab.app.repository.ApplicationRepository;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** Tient le catalogue des droits à jour et l'étend aux profils système à inclusion automatique. */
@Service
public class CatalogueDroits {

    private final DroitRepository droitRepository;
    private final ProfilRepository profilRepository;
    private final ApplicationRepository applicationRepository;
    private final VersionSecuriteRepository versionRepository;

    public CatalogueDroits(DroitRepository droitRepository, ProfilRepository profilRepository,
                           ApplicationRepository applicationRepository, VersionSecuriteRepository versionRepository) {
        this.droitRepository = droitRepository;
        this.profilRepository = profilRepository;
        this.applicationRepository = applicationRepository;
        this.versionRepository = versionRepository;
    }

    /** Au démarrage : droits manquants (globaux et par application) et inclusion dans les profils système. */
    @EventListener(ApplicationReadyEvent.class)
    @Transactional
    public void reconcilier() {
        versionRepository.verrouiller(); // sérialise les répliques ; le catalogue est lu après le verrou
        // une seule lecture du catalogue : pas de requête (ni d'auto-flush) par droit
        Set<String> existants = new HashSet<>();
        droitRepository.findAll().forEach(d -> existants.add(d.codeDroit().code()));
        List<Droit> nouveaux = new ArrayList<>(manquants(null, existants));
        for (Application app : applicationRepository.findAll()) {
            nouveaux.addAll(manquants(app, existants));
        }
        retroattribuerMep(droitRepository.saveAll(nouveaux));
        finaliser(!nouveaux.isEmpty());
    }

    /**
     * Droit de mise en production (MEP) tout juste créé : il est donné aux profils qui peuvent déjà modifier les chaînes de
     * l'application (CHAINE:WRITE), pour que la mise en place du droit ne retire à personne la publication qu'il avait.
     * Une seule fois : seuls les droits MEP nouvellement créés sont attribués (ensuite, Administration décide).
     */
    private void retroattribuerMep(List<Droit> crees) {
        List<Droit> mep = crees.stream().filter(d -> d.getType() == TypeDroit.MEP).toList();
        if (mep.isEmpty()) {
            return;
        }
        for (Profil profil : profilRepository.findAll()) {
            for (Droit m : mep) {
                boolean ecrit = profil.getDroits().stream().anyMatch(d -> d.getType() == TypeDroit.CHAINE
                        && d.getAction() == ActionDroit.WRITE && d.getApplication() != null && m.getApplication() != null
                        && d.getApplication().getId().equals(m.getApplication().getId()));
                if (ecrit) {
                    profil.getDroits().add(m);
                }
            }
        }
    }

    /** Appelée dans la transaction de création d'une application. */
    @Transactional
    public void applicationCreee(Application application) {
        versionRepository.verrouiller();
        Set<String> existants = new HashSet<>();
        droitRepository.findAll().forEach(d -> existants.add(d.codeDroit().code()));
        List<Droit> nouveaux = manquants(application, existants);
        droitRepository.saveAll(nouveaux);
        finaliser(!nouveaux.isEmpty());
    }

    /**
     * À appeler en tête de la transaction de suppression d'une application, avant toute écriture : le verrou de la
     * version de sécurité se prend toujours en premier (même ordre que {@link #reconcilier()}).
     */
    @Transactional
    public void verrouillerAvantSuppression() {
        versionRepository.verrouiller();
    }

    /** Appelée dans la transaction de suppression (les droits partent par cascade) : invalide les caches. */
    @Transactional
    public void applicationSupprimee(Application application) {
        versionRepository.verrouiller();
        versionRepository.incrementer();
    }

    @Transactional(readOnly = true)
    public List<Droit> catalogue() {
        return droitRepository.findAll();
    }

    /** Droits d'une portée (null = global) absents du catalogue. */
    private List<Droit> manquants(Application application, Set<String> existants) {
        List<Droit> manquants = new ArrayList<>();
        for (TypeDroit type : TypeDroit.values()) {
            if (type.global() != (application == null)) {
                continue;
            }
            for (ActionDroit action : type.actions()) {
                Droit droit = new Droit(application, type, action);
                if (existants.add(droit.codeDroit().code())) {
                    manquants.add(droit);
                }
            }
        }
        return manquants;
    }

    private void finaliser(boolean droitsCrees) {
        boolean profilsModifies = completerProfils();
        if (droitsCrees || profilsModifies) {
            versionRepository.incrementer();
        }
    }

    /** Ajoute aux profils TOUT / LECTURE les droits qui leur manquent ; vrai si un profil a changé. */
    private boolean completerProfils() {
        List<Droit> tous = droitRepository.findAll();
        boolean modifie = false;
        List<Profil> profils = new ArrayList<>(profilRepository.findAll());
        for (Profil profil : profils) {
            Set<Droit> voulus = new HashSet<>();
            switch (profil.getInclusionAuto()) {
                case TOUT -> voulus.addAll(tous);
                case LECTURE -> tous.stream().filter(d -> d.getAction() == ActionDroit.READ).forEach(voulus::add);
                default -> { }
            }
            if (profil.getDroits().addAll(voulus)) {
                modifie = true;
            }
        }
        return modifie;
    }
}
