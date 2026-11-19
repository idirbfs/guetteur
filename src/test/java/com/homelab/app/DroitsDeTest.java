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
 * les droits demandés (codes {@code ENV:<code>:TYPE:ACTION}, {@code APP:<id de la chaîne>:TYPE:ACTION} ou
 * {@code GLOBAL:TYPE:ACTION}) et rend le jeton correspondant.
 * Raccourci de test : un code {@code <CODE>:TYPE:ACTION} dont la portée est le code d'un regroupement de test
 * (table {@code application}, qui subsiste pour les fixtures) est converti comme la migration V39 le fait : droit
 * d'application sur chaque chaîne du regroupement (types d'application) ou d'environnement sur ses environnements
 * (connexion, calendrier, ressource). Les chaînes doivent exister à l'appel.
 * Le catalogue des droits d'un environnement ou d'une chaîne créés directement en base est complété à la demande.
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
    public RequestPostProcessor utilisateur(String sujet, String... codesDemandes) {
        String[] codes = traduire(codesDemandes);
        for (String code : codes) {
            CodeDroit c = CodeDroit.parse(code);
            if (c.portee() != null && droits.findByPorteeAndTypeAndAction(c.portee(), c.type(), c.action()).isEmpty()) {
                if (c.deEnvironnement()) {
                    String codeEnv = c.portee().substring(CodeDroit.PREFIXE_ENVIRONNEMENT.length());
                    catalogue.environnementCree(environnements.findByCode(codeEnv).orElseThrow());
                } else {
                    Long id = Long.valueOf(c.portee().substring(CodeDroit.PREFIXE_APPLICATION.length()));
                    catalogue.chaineCreee(chaines.findById(id).orElseThrow());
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

    /** Conversion de test des codes de regroupement (voir la description de la classe). */
    private String[] traduire(String[] codes) {
        java.util.List<String> sortie = new java.util.ArrayList<>();
        for (String code : codes) {
            String[] p = code.split(":", -1);
            if (p.length != 3 || CodeDroit.GLOBAL.equals(p[0])) {
                sortie.add(code);
                continue;
            }
            var type = com.homelab.app.securite.TypeDroit.valueOf(p[1]);
            var app = applications.findByCode(p[0]).orElseThrow(() -> new IllegalArgumentException("Portée inconnue : " + code));
            var liste = chaines.findByApplicationIdOrderByName(app.getId());
            if (type.pourApplication()) {
                liste.forEach(c -> sortie.add("APP:" + c.getId() + ":" + p[1] + ":" + p[2]));
            } else {
                java.util.Set<String> envs = new java.util.TreeSet<>();
                liste.forEach(c -> envs.add(c.getEnvironmentCode()));
                envs.add("_OLD_");
                envs.forEach(e -> sortie.add("ENV:" + e + ":" + p[1] + ":" + p[2]));
            }
        }
        return sortie.toArray(new String[0]);
    }

    /** Sans effet : les droits ne dépendent plus des regroupements (conservé pour les appelants des tests). */
    public void cataloguer(Application... apps) {
    }

    /** Complète le catalogue des droits d'environnements créés directement en base (profils ADMIN / LECTURE inclus). */
    public void cataloguer(com.homelab.app.domain.Environment... envs) {
        for (var env : envs) {
            catalogue.environnementCree(env);
        }
    }

    /** Complète le catalogue des droits de chaînes créées directement en base (profils ADMIN / LECTURE inclus). */
    public void cataloguer(com.homelab.app.domain.Chain... chaines) {
        for (var chaine : chaines) {
            catalogue.chaineCreee(chaine);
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
