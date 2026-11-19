package com.homelab.app;

import com.homelab.app.domain.Chain;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.web.AppAuth;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/** Sécurité désactivée (configuration par défaut) : tout est permis et tout est lisible. */
@SpringBootTest
class AppAuthDesactiveTest {

    @Autowired AppAuth auth;

    @Test
    void securiteDesactiveeToutPermis() {
        Chain chaine = new Chain();
        chaine.setName("quelconque");
        assertThat(auth.isEnabled()).isFalse();
        for (TypeDroit type : TypeDroit.values()) {
            for (ActionDroit action : type.actions()) {
                if (type.global()) {
                    assertThatCode(() -> auth.assertDroitGlobal(type, action)).doesNotThrowAnyException();
                    assertThat(auth.possedeGlobal(type, action)).isTrue();
                } else {
                    assertThatCode(() -> auth.assertDroit(chaine, type, action)).doesNotThrowAnyException();
                    assertThat(auth.possede(chaine, type, action)).isTrue();
                }
            }
        }
        assertThat(auth.applicationsLisibles(TypeDroit.JOB)).isEqualTo(Set.of("*"));
        assertThat(auth.applicationsLisibles(null, TypeDroit.PRODUCTION)).isEqualTo(Set.of("*"));
        assertThat(auth.operatorName()).isEqualTo("homelab");
    }
}
