package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.domain.Variable;
import com.homelab.app.domain.VariableScope;
import com.homelab.app.repository.VariableRepository;
import com.homelab.app.scheduler.VariableService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.time.LocalDate;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** Variables de sortie entre jobs (exécution SHELL réelle) et transmission par une étape SUB_CHAIN. */
class VariablesSortieTest extends SubChainTestBase {

    @Autowired VariableRepository variableRepository;
    @Autowired VariableService variableService;

    private void variable(VariableScope portee, long id, String nom, String valeur, boolean secret) {
        Variable v = new Variable();
        v.setScope(portee);
        v.setScopeId(id);
        v.setName(nom);
        v.setValue(valeur);
        v.setSecret(secret);
        variableRepository.save(v);
    }

    @Test
    void sortieStdoutVisibleDeLAvalEtPrioritaireSurLaChaine() throws Exception {
        Environment app = app("VS-STDOUT");
        Chain c = chain(app, "c");
        variable(VariableScope.CHAIN, c.getId(), "VAL", "valeur-chaine", false);
        ChainStep a = shell(c, "a", "echo 'bruit'; echo '##sortie VAL=sortie-a'; echo '##sortie AUTRE=42'");
        ChainStep b = shell(c, "b", "test \"$VAL\" = sortie-a && test \"$AUTRE\" = 42");
        dep(b, a);
        Production p = produire(c, LocalDate.of(2031, 4, 1));

        avancerJusquaFin(p);

        assertThat(statut(p)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(variableService.deProduction(p.getId())).extracting(VariableService.VariableDeProduction::nom)
                .containsExactly("VAL", "AUTRE");
        assertThat(runDe(p, a).getDetails()).contains("##sortie AUTRE=42");
    }

    @Test
    void sortieParFichierDedie() throws Exception {
        Environment app = app("VS-FICHIER");
        Chain c = chain(app, "c");
        ChainStep a = shell(c, "a", "echo \"FICHIER_VAL=depuis-fichier\" >> \"$APP0000_SORTIES\"");
        ChainStep b = shell(c, "b", "test \"$FICHIER_VAL\" = depuis-fichier");
        dep(b, a);
        Production p = produire(c, LocalDate.of(2031, 4, 2));

        avancerJusquaFin(p);

        assertThat(statut(p)).isEqualTo(ProductionStatus.DONE_OK);
    }

    @Test
    void secretJamaisEcritDansUneSortie() throws Exception {
        Environment app = app("VS-SECRET");
        Chain c = chain(app, "c");
        variable(VariableScope.CHAIN, c.getId(), "MDP", "tres-secret-123", true);
        ChainStep a = shell(c, "a", "echo \"##sortie COPIE=$MDP\"");
        ChainStep b = shell(c, "b", "test \"$COPIE\" = '***'");
        dep(b, a);
        Production p = produire(c, LocalDate.of(2031, 4, 3));

        avancerJusquaFin(p);

        assertThat(statut(p)).isEqualTo(ProductionStatus.DONE_OK);
        assertThat(variableService.deProduction(p.getId())).extracting(VariableService.VariableDeProduction::valeur)
                .containsExactly("***");
        assertThat(runDe(p, a).getDetails()).doesNotContain("tres-secret-123");
    }

    @Test
    void sortieDUnRunQuiEchoueNEstPasVisible() throws Exception {
        Environment app = app("VS-KO");
        Chain c = chain(app, "c");
        ChainStep a = shell(c, "a", "echo '##sortie X=1'; exit 2");
        Production p = produire(c, LocalDate.of(2031, 4, 4));

        avancerJusquaFin(p);

        assertThat(runDe(p, a).getStatus()).isEqualTo(RunStatus.DONE_KO);
        assertThat(variableService.deProduction(p.getId())).isEmpty();
    }

    @Test
    void lAvalNeVoitPasLesSortiesTantQueLAmontNEstPasOk() throws Exception {
        Environment app = app("VS-ORDRE");
        Chain c = chain(app, "c");
        ChainStep a = shell(c, "a", "echo '##sortie VERS=2'");
        Production p = produire(c, LocalDate.of(2031, 4, 5));
        Run r = runDe(p, a);
        variableService.enregistrerSorties(r, Map.of("VERS", "1"));
        assertThat(variableService.deProduction(p.getId())).as("run pas DONE_OK : invisible").isEmpty();
    }

    // ---- sous-chaîne ----

    @Test
    void sousChaineTransmetEtRemonteDesVariables() throws Exception {
        Environment app = app("VS-SUB");
        Chain fille = chain(app, "fille");
        ChainStep f1 = shell(fille, "f1", "test \"$ENTREE_FILLE\" = 7 && echo '##sortie RESULTAT=ok-fille'");
        Chain parent = chain(app, "parent");
        ChainStep p0 = shell(parent, "p0", "echo '##sortie VALEUR_PARENT=7'");
        ChainStep sc = sub(parent, "lancer", "{\"chainId\": " + fille.getId()
                + ", \"variables\": {\"ENTREE_FILLE\": \"VALEUR_PARENT\"}, \"sorties\": {\"RETOUR\": \"RESULTAT\"}}");
        ChainStep apres = shell(parent, "apres", "test \"$RETOUR\" = ok-fille");
        dep(sc, p0);
        dep(apres, sc);
        Production pp = produire(parent, LocalDate.of(2031, 4, 6));

        avancerJusquaFin(pp);

        assertThat(statut(pp)).isEqualTo(ProductionStatus.DONE_OK);
        Production pf = fille(fille, LocalDate.of(2031, 4, 6));
        assertThat(variableService.deProduction(pf.getId())).extracting(VariableService.VariableDeProduction::nom)
                .contains("ENTREE_FILLE", "RESULTAT");
        assertThat(runDe(pp, sc).getStatus()).isEqualTo(RunStatus.DONE_OK);
    }

    @Test
    void sousChaineRefuseDeTransmettreUnSecret() throws Exception {
        Environment app = app("VS-SUBSEC");
        Chain fille = chain(app, "fille");
        shell(fille, "f1", "true");
        Chain parent = chain(app, "parent");
        variable(VariableScope.CHAIN, parent.getId(), "MDP", "secret-a-ne-pas-copier", true);
        ChainStep sc = sub(parent, "lancer", "{\"chainId\": " + fille.getId() + ", \"variables\": {\"X\": \"MDP\"}}");
        Production pp = produire(parent, LocalDate.of(2031, 4, 7));

        avancerJusquaFin(pp);

        assertThat(statut(pp)).isEqualTo(ProductionStatus.DONE_KO);
        Run r = runDe(pp, sc);
        assertThat(r.getDetails()).contains("introuvable (ou secrète)").doesNotContain("secret-a-ne-pas-copier");
        assertThat(productionRepository.findByChainIdAndDateProduction(fille.getId(), LocalDate.of(2031, 4, 7))).isEmpty();
    }

    @Test
    void sousChaineSortieAbsenteDeLaFilleFaitEchouerLEtape() throws Exception {
        Environment app = app("VS-SUBABS");
        Chain fille = chain(app, "fille");
        shell(fille, "f1", "true");
        Chain parent = chain(app, "parent");
        ChainStep sc = sub(parent, "lancer", "{\"chainId\": " + fille.getId() + ", \"sorties\": {\"R\": \"INEXISTANTE\"}}");
        Production pp = produire(parent, LocalDate.of(2031, 4, 8));

        avancerJusquaFin(pp);

        assertThat(statut(pp)).isEqualTo(ProductionStatus.DONE_KO);
        assertThat(runDe(pp, sc).getDetails()).contains("INEXISTANTE").contains("absente");
    }
}
