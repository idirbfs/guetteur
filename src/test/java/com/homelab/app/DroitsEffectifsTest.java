package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.securite.*;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Droits effectifs : union des profils, implications, invalidation par le compteur de version. */
@SpringBootTest
class DroitsEffectifsTest {

    @Autowired DroitsEffectifs droits;
    @Autowired CatalogueDroits catalogue;
    @Autowired DroitRepository droitRepository;
    @Autowired ProfilRepository profilRepository;
    @Autowired UtilisateurRepository utilisateurRepository;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired VersionSecuriteRepository versionRepository;
    @Autowired TransactionTemplate tx;

    private final String sujet = "sujet-de-" + System.nanoTime();
    private final String codeApp = "DE" + (System.nanoTime() % 100000);
    private final String codeApp2 = "DF" + (System.nanoTime() % 100000);

    @AfterEach
    void nettoyer() {
        tx.executeWithoutResult(s -> {
            utilisateurRepository.findBySujet(sujet).ifPresent(utilisateurRepository::delete);
            profilRepository.findAll().stream().filter(p -> p.getCode().startsWith("TDE-")
                    && p.getCode().endsWith(sujet)).forEach(profilRepository::delete);
        });
        environmentRepository.findAll().stream()
                .filter(e -> e.getCode().equals(codeApp) || e.getCode().equals(codeApp2))
                .forEach(environmentRepository::delete);
    }

    private void application(String code) {
        Environment e = environmentRepository.save(new Environment(code));
        catalogue.environnementCree(e); // droits ENV:<code>
    }

    private Profil profil(String suffixe, String... codes) {
        return tx.execute(s -> {
            Profil p = new Profil();
            p.setCode("TDE-" + suffixe + sujet);
            p.setLibelle(suffixe);
            for (String code : codes) {
                CodeDroit c = CodeDroit.parse(code);
                droitRepository.findAll().stream().filter(d -> d.codeDroit().equals(c)).findFirst()
                        .ifPresent(p.getDroits()::add);
            }
            return profilRepository.save(p);
        });
    }

    private void attribuer(Profil... profils) {
        tx.executeWithoutResult(s -> {
            Utilisateur u = utilisateurRepository.findBySujet(sujet).orElseGet(() -> {
                Utilisateur n = new Utilisateur();
                n.setSujet(sujet);
                n.setIdentifiant(sujet);
                n.setPremiereConnexion(Instant.now());
                n.setDerniereConnexion(Instant.now());
                return n;
            });
            u.getProfils().clear();
            for (Profil p : profils) {
                u.getProfils().add(profilRepository.findById(p.getId()).orElseThrow());
            }
            utilisateurRepository.save(u);
            versionRepository.verrouiller();
            versionRepository.incrementer();
        });
    }

    @Test
    void unionDesProfils() {
        application(codeApp);
        Profil a = profil("A", "ENV:" + codeApp + ":CHAINE:READ");
        Profil b = profil("B", "ENV:" + codeApp + ":JOB:READ", "GLOBAL:AGENT:READ");
        attribuer(a, b);

        assertThat(droits.de(sujet)).containsExactlyInAnyOrder(
                CodeDroit.parse("ENV:" + codeApp + ":CHAINE:READ"), CodeDroit.parse("ENV:" + codeApp + ":JOB:READ"),
                CodeDroit.parse("GLOBAL:AGENT:READ"));
        assertThat(droits.possede(sujet, CodeDroit.parse("ENV:" + codeApp + ":JOB:READ"))).isTrue();
        assertThat(droits.possede(sujet, CodeDroit.parse("ENV:" + codeApp + ":JOB:WRITE"))).isFalse();
    }

    @Test
    void writeImpliqueRead() {
        application(codeApp);
        attribuer(profil("W", "ENV:" + codeApp + ":CHAINE:WRITE", "GLOBAL:AGENT:WRITE"));

        assertThat(droits.possede(sujet, CodeDroit.parse("ENV:" + codeApp + ":CHAINE:READ"))).isTrue();
        assertThat(droits.possede(sujet, CodeDroit.parse("GLOBAL:AGENT:READ"))).isTrue();
        // pas d'implication entre types ni entre applications
        assertThat(droits.possede(sujet, CodeDroit.parse("ENV:" + codeApp + ":JOB:READ"))).isFalse();
    }

    @Test
    void executeImpliqueLectureProduction() {
        application(codeApp);
        attribuer(profil("X", "ENV:" + codeApp + ":PRODUCTION:EXECUTE"));

        assertThat(droits.possede(sujet, CodeDroit.parse("ENV:" + codeApp + ":PRODUCTION:READ"))).isTrue();
        assertThat(droits.possede(sujet, CodeDroit.parse("ENV:" + codeApp + ":CHAINE:READ"))).isFalse();
    }

    @Test
    void retraitDeDroitEffectifSansReconnexion() {
        application(codeApp);
        Profil p = profil("R", "ENV:" + codeApp + ":CHAINE:READ");
        attribuer(p);
        CodeDroit droit = CodeDroit.parse("ENV:" + codeApp + ":CHAINE:READ");
        assertThat(droits.possede(sujet, droit)).isTrue();

        attribuer(); // attribution retirée : le compteur change, le cache est vidé
        assertThat(droits.possede(sujet, droit)).isFalse();
    }

    @Test
    void applicationsAvecFiltreParType() {
        application(codeApp);
        application(codeApp2);
        attribuer(profil("F", "ENV:" + codeApp + ":CHAINE:READ", "ENV:" + codeApp2 + ":JOB:WRITE", "GLOBAL:AGENT:READ"));

        assertThat(droits.applicationsAvec(sujet, TypeDroit.CHAINE, ActionDroit.READ)).isEqualTo(Set.of("ENV:" + codeApp));
        assertThat(droits.applicationsAvec(sujet, TypeDroit.JOB, ActionDroit.READ)).isEqualTo(Set.of("ENV:" + codeApp2));
        assertThat(droits.applicationsAvec(sujet, TypeDroit.JOB, ActionDroit.WRITE)).isEqualTo(Set.of("ENV:" + codeApp2));
        assertThat(droits.applicationsAvec(sujet, TypeDroit.AGENT, ActionDroit.READ)).isEmpty();
        assertThat(droits.applicationsAvec("inconnu-" + sujet, TypeDroit.CHAINE, ActionDroit.READ)).isEmpty();
        assertThat(List.copyOf(droits.de("inconnu-" + sujet))).isEmpty();
    }
}
