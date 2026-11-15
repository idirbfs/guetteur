package com.homelab.app.securite;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.Environment;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.EnvironmentRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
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

    private static final Logger log = LoggerFactory.getLogger(CatalogueDroits.class);

    private final DroitRepository droitRepository;
    private final ProfilRepository profilRepository;
    private final ApplicationRepository applicationRepository;
    private final VersionSecuriteRepository versionRepository;
    private final EnvironmentRepository environmentRepository;
    private final ChainRepository chainRepository;

    public CatalogueDroits(DroitRepository droitRepository, ProfilRepository profilRepository,
                           ApplicationRepository applicationRepository, VersionSecuriteRepository versionRepository,
                           EnvironmentRepository environmentRepository, ChainRepository chainRepository) {
        this.droitRepository = droitRepository;
        this.profilRepository = profilRepository;
        this.applicationRepository = applicationRepository;
        this.versionRepository = versionRepository;
        this.environmentRepository = environmentRepository;
        this.chainRepository = chainRepository;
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
        for (Environment env : environmentRepository.findAll()) {
            nouveaux.addAll(manquantsEnvironnement(env, existants));
        }
        for (Long id : chainRepository.findAllIds()) {
            nouveaux.addAll(manquantsChaine(id, existants));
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
     * Appelée dans la transaction de création d'un environnement : ses droits (portée {@code ENV:<code>}) sont créés et
     * donnés aux profils système (TOUT / LECTURE). Aucun autre profil ne reçoit rien : les droits s'additionnent, jamais d'office.
     */
    @Transactional
    public void environnementCree(Environment environment) {
        versionRepository.verrouiller();
        Set<String> existants = new HashSet<>();
        droitRepository.findByPortee(CodeDroit.porteeEnvironnement(environment.getCode()))
                .forEach(d -> existants.add(d.codeDroit().code()));
        creerEtInclure(manquantsEnvironnement(environment, existants), CodeDroit.porteeEnvironnement(environment.getCode()));
    }

    /** Appelée dans la transaction de création d'une application (chaîne) : ses droits (portée {@code APP:<id>}). */
    @Transactional
    public void chaineCreee(Chain chain) {
        versionRepository.verrouiller();
        Set<String> existants = new HashSet<>();
        droitRepository.findByPortee(CodeDroit.porteeApplication(chain.getId()))
                .forEach(d -> existants.add(d.codeDroit().code()));
        creerEtInclure(manquantsChaine(chain.getId(), existants), CodeDroit.porteeApplication(chain.getId()));
    }

    /**
     * Appelée quand le code d'un environnement change : les droits gardent leur ligne (donc les profils qui les portent)
     * et prennent la nouvelle portée ; manquants éventuels créés. Un code invalide pour une portée (voir
     * {@link CodeDroit#codeEnvironnementValide}) n'a pas de droits : ceux qui existaient sont alors laissés tels quels
     * (le contrôleur refuse de toute façon un tel code).
     */
    @Transactional
    public void environnementRenomme(Environment environment) {
        versionRepository.verrouiller();
        if (CodeDroit.codeEnvironnementValide(environment.getCode())) {
            String portee = CodeDroit.porteeEnvironnement(environment.getCode());
            droitRepository.renommerPorteeEnvironnement(environment.getId(), portee);
            Set<String> existants = new HashSet<>();
            droitRepository.findByPortee(portee).forEach(d -> existants.add(d.codeDroit().code()));
            creerEtInclure(manquantsEnvironnement(environment, existants), portee);
        }
        versionRepository.incrementer();
    }

    /** Appelée après la suppression d'un environnement ou d'une application (les droits partent par cascade) : invalide les caches. */
    @Transactional
    public void porteeSupprimee() {
        versionRepository.verrouiller();
        versionRepository.incrementer();
    }

    private void creerEtInclure(List<Droit> nouveaux, String portee) {
        droitRepository.saveAll(nouveaux);
        droitRepository.flush();
        int inclus = droitRepository.inclureAuxProfilsSysteme(portee);
        if (!nouveaux.isEmpty() || inclus > 0) {
            versionRepository.incrementer();
        }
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

    private List<Droit> manquantsEnvironnement(Environment env, Set<String> existants) {
        if (!CodeDroit.codeEnvironnementValide(env.getCode())) {
            log.warn("Environnement {} : code hors [A-Z0-9_-]{1,32}, aucun droit d'environnement créé (renommez-le)", env.getId());
            return List.of();
        }
        List<Droit> manquants = new ArrayList<>();
        for (TypeDroit type : TypeDroit.values()) {
            if (!type.pourEnvironnement()) {
                continue;
            }
            for (ActionDroit action : type.actions()) {
                Droit droit = Droit.pourEnvironnement(env.getId(), env.getCode(), type, action);
                if (existants.add(droit.codeDroit().code())) {
                    manquants.add(droit);
                }
            }
        }
        return manquants;
    }

    private List<Droit> manquantsChaine(Long chainId, Set<String> existants) {
        List<Droit> manquants = new ArrayList<>();
        for (TypeDroit type : TypeDroit.values()) {
            if (!type.pourApplication()) {
                continue;
            }
            for (ActionDroit action : type.actions()) {
                Droit droit = Droit.pourChaine(chainId, type, action);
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
