package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.securite.CatalogueDroits;
import com.homelab.app.securite.CodeDroit;
import com.homelab.app.securite.Droit;
import com.homelab.app.securite.DroitRepository;
import com.homelab.app.securite.Profil;
import com.homelab.app.securite.ProfilRepository;
import com.homelab.app.securite.Utilisateur;
import com.homelab.app.securite.UtilisateurRepository;
import com.homelab.app.securite.VersionSecuriteRepository;
import org.springframework.context.ApplicationContext;
import org.springframework.test.web.servlet.request.RequestPostProcessor;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;

import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;

/**
 * Outil des tests de sécurité : crée un utilisateur (clé : claim {@code sub}) avec un profil portant exactement
 * les droits demandés (codes {@code <ancien code>:TYPE:ACTION}, {@code ENV:<code>:TYPE:ACTION},
 * {@code APP:<id de la chaîne>:TYPE:ACTION} ou {@code GLOBAL:TYPE:ACTION}) et rend le jeton correspondant.
 * Le catalogue des droits d'une application, d'un environnement ou d'une chaîne créés directement en base est complété à la demande.
 */
public final class DroitsDeTest {

    private final ApplicationRepository applications;
    private final com.homelab.app.repository.EnvironmentRepository environnements;
    private final com.homelab.app.repository.ChainRepository chaines;
    private final CatalogueDroits catalogue;
    private final DroitRepository droits;
    private final ProfilRepository profils;
    private final UtilisateurRepository utilisateurs;
    private final VersionSecuriteRepository versions;
    private final TransactionTemplate tx;

    public DroitsDeTest(ApplicationContext ctx) {
        this.applications = ctx.getBean(ApplicationRepository.class);
        this.environnements = ctx.getBean(com.homelab.app.repository.EnvironmentRepository.class);
        this.chaines = ctx.getBean(com.homelab.app.repository.ChainRepository.class);
        this.catalogue = ctx.getBean(CatalogueDroits.class);
        this.droits = ctx.getBean(DroitRepository.class);
        this.profils = ctx.getBean(ProfilRepository.class);
        this.utilisateurs = ctx.getBean(UtilisateurRepository.class);
        this.versions = ctx.getBean(VersionSecuriteRepository.class);
        this.tx = ctx.getBean(TransactionTemplate.class);
    }

    /** Attribue à l'utilisateur {@code sujet} un profil propre portant ces droits ; rend son jeton. */
    public RequestPostProcessor utilisateur(String sujet, String... codes) {
        for (String code : codes) {
            CodeDroit c = CodeDroit.parse(code);
            if (c.portee() != null && droits.findByPorteeAndTypeAndAction(c.portee(), c.type(), c.action()).isEmpty()) {
                if (c.deEnvironnement()) {
                    String codeEnv = c.portee().substring(CodeDroit.PREFIXE_ENVIRONNEMENT.length());
                    catalogue.environnementCree(environnements.findByCode(codeEnv).orElseThrow());
                } else if (c.deApplication()) {
                    Long id = Long.valueOf(c.portee().substring(CodeDroit.PREFIXE_APPLICATION.length()));
                    catalogue.chaineCreee(chaines.findById(id).orElseThrow());
                } else {
                    Application app = applications.findByCode(c.portee()).orElseThrow();
                    catalogue.applicationCreee(app);
                }
            }
        }
        tx.executeWithoutResult(s -> {
            String codeProfil = "T-" + sujet;
            Profil profil = profils.findByCode(codeProfil).orElseGet(() -> {
                Profil p = new Profil();
                p.setCode(codeProfil);
                p.setLibelle(codeProfil);
                return p;
            });
            profil.getDroits().clear();
            for (String code : codes) {
                CodeDroit c = CodeDroit.parse(code);
                Droit d = droits.findByPorteeAndTypeAndAction(c.portee() == null ? CodeDroit.GLOBAL : c.portee(),
                        c.type(), c.action()).orElseThrow(() -> new IllegalStateException("Droit hors catalogue : " + code));
                profil.getDroits().add(d);
            }
            Profil sauve = profils.save(profil);
            Utilisateur u = utilisateurs.findBySujet(sujet).orElseGet(() -> {
                Utilisateur n = new Utilisateur();
                n.setSujet(sujet);
                n.setIdentifiant(sujet);
                n.setPremiereConnexion(Instant.now());
                n.setDerniereConnexion(Instant.now());
                return n;
            });
            u.getProfils().clear();
            u.getProfils().add(sauve);
            utilisateurs.save(u);
            versions.verrouiller();
            versions.incrementer();
        });
        return jeton(sujet);
    }

    /** Complète le catalogue des droits des applications créées directement en base (profils ADMIN / LECTURE inclus). */
    public void cataloguer(Application... apps) {
        for (Application app : apps) {
            if (droits.findByPorteeAndTypeAndAction(app.getCode(), com.homelab.app.securite.TypeDroit.CHAINE,
                    com.homelab.app.securite.ActionDroit.READ).isEmpty()) {
                catalogue.applicationCreee(app);
            }
        }
    }

    /** Attribue le profil système ADMIN (tous les droits) à {@code sujet}. */
    public void administrateur(String sujet) {
        tx.executeWithoutResult(s -> {
            Utilisateur u = utilisateurs.findBySujet(sujet).orElseGet(() -> {
                Utilisateur n = new Utilisateur();
                n.setSujet(sujet);
                n.setIdentifiant(sujet);
                n.setPremiereConnexion(Instant.now());
                n.setDerniereConnexion(Instant.now());
                return n;
            });
            u.getProfils().clear();
            u.getProfils().add(profils.findByCode("ADMIN").orElseThrow());
            utilisateurs.save(u);
            versions.verrouiller();
            versions.incrementer();
        });
    }

    public static RequestPostProcessor jeton(String sujet) {
        return jwt().jwt(j -> j.subject(sujet).claim("preferred_username", sujet).claim("groups", List.of("ordonnanceur")));
    }
}
