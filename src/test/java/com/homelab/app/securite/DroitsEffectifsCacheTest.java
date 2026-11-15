package com.homelab.app.securite;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.transaction.support.TransactionTemplate;

import java.time.Instant;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** Course du cache : une entrée calculée sous une version ancienne n'est jamais servie sous une version plus récente. */
@SpringBootTest
class DroitsEffectifsCacheTest {

    @Autowired DroitsEffectifs droits;
    @Autowired UtilisateurRepository utilisateurRepository;
    @Autowired ProfilRepository profilRepository;
    @Autowired VersionSecuriteRepository versionRepository;
    @Autowired TransactionTemplate tx;

    private final String sujet = "cache-" + System.nanoTime();

    @AfterEach
    void nettoyer() {
        tx.executeWithoutResult(s -> utilisateurRepository.findBySujet(sujet).ifPresent(utilisateurRepository::delete));
    }

    private void profils(boolean admin) {
        tx.executeWithoutResult(s -> {
            Utilisateur u = utilisateurRepository.findBySujet(sujet).orElseGet(() -> {
                Utilisateur n = new Utilisateur();
                n.setSujet(sujet);
                n.setPremiereConnexion(Instant.now());
                n.setDerniereConnexion(Instant.now());
                return n;
            });
            u.getProfils().clear();
            if (admin) {
                u.getProfils().add(profilRepository.findByCode("ADMIN").orElseThrow());
            }
            utilisateurRepository.save(u);
        });
    }

    @Test
    void uneEntreeAncienneNEstJamaisServieNiInsereeApresUneVersionPlusRecente() {
        long v = versionRepository.lire() + 1000; // versions injectées, au-dessus de toute valeur réelle
        profils(true);
        assertThat(droits.de(sujet, v)).isNotEmpty();
        assertThat(droits.enCache(sujet)).isTrue();

        // le droit est retiré et la version avance ; un lecteur de la nouvelle version ne voit rien de périmé
        profils(false);
        assertThat(droits.de(sujet, v + 1)).isEmpty();
        assertThat(droits.versionEnCache()).isEqualTo(v + 1);

        // lecteur en retard (version v) : calcule sans insérer ni faire reculer l'instantané
        profils(true);
        Set<CodeDroit> enRetard = droits.de(sujet, v);
        assertThat(enRetard).isNotEmpty();
        assertThat(droits.versionEnCache()).isEqualTo(v + 1);
        assertThat(droits.enCache(sujet)).isTrue(); // entrée v+1 (vide) conservée
        assertThat(droits.de(sujet, v + 1)).isEmpty(); // l'entrée de la version v n'a pas pollué v+1
    }
}
