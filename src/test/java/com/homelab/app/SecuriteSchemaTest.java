package com.homelab.app;

import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.CodeDroit;
import com.homelab.app.securite.InclusionAuto;
import com.homelab.app.securite.Profil;
import com.homelab.app.securite.ProfilRepository;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.securite.VersionSecuriteRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
class SecuriteSchemaTest {

    @Autowired
    ProfilRepository profilRepository;
    @Autowired
    VersionSecuriteRepository versionSecurite;

    @Test
    void profilsSystemePresents() {
        Profil admin = profilRepository.findByCode("ADMIN").orElseThrow();
        assertThat(admin.isSysteme()).isTrue();
        assertThat(admin.getInclusionAuto()).isEqualTo(InclusionAuto.TOUT);
        Profil lecture = profilRepository.findByCode("LECTURE_GLOBALE").orElseThrow();
        assertThat(lecture.isSysteme()).isTrue();
        assertThat(lecture.getInclusionAuto()).isEqualTo(InclusionAuto.LECTURE);
    }

    @Test
    void codeDroitAllerRetour() {
        String code = "ENV:CHARGE-REPRISE:CONNEXION:READ";
        assertThat(CodeDroit.parse(code).code()).isEqualTo(code);
        CodeDroit global = CodeDroit.parse("GLOBAL:AGENT:WRITE");
        assertThat(global.portee()).isNull();
        assertThat(global.code()).isEqualTo("GLOBAL:AGENT:WRITE");
        assertThat(CodeDroit.parse(code).libelle()).isEqualTo("Lecture des connexions de l'environnement CHARGE-REPRISE");
        assertThat(global.libelle()).isEqualTo("Écriture des agents");
        // plus de portée d'ancien regroupement
        assertThatThrownBy(() -> CodeDroit.parse("CHARGE-REPRISE:CONNEXION:READ")).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> CodeDroit.parse("APP:abc:CONNEXION:READ")).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void typesEtActions() {
        assertThat(TypeDroit.PLANNING.actions()).isEqualTo(Set.of(ActionDroit.READ));
        assertThat(TypeDroit.PRODUCTION.actions()).isEqualTo(Set.of(ActionDroit.READ, ActionDroit.EXECUTE));
        assertThat(TypeDroit.AGENT.global()).isTrue();
        assertThat(TypeDroit.CHAINE.global()).isFalse();
    }

    @Test
    void versionSecuriteIncrementee() {
        long avant = versionSecurite.lire();
        versionSecurite.incrementer();
        assertThat(versionSecurite.lire()).isEqualTo(avant + 1);
    }
}
