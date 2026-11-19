package com.homelab.app;

import com.homelab.app.domain.Environment;
import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.domain.AuditLog;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.ChainVersion;
import com.homelab.app.domain.Job;
import com.homelab.app.scheduler.ChainSnapshotService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.request.RequestPostProcessor;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Sécurité activée : lecture des versions limitée aux applications où l'on a {@code CHAINE:READ} ; le
 * {@code taskPayload} n'est rendu qu'à qui a aussi {@code JOB:READ} sur l'application, masqué ({@code ***}) sinon ;
 * le retour arrière exige {@code CHAINE:WRITE} (et {@code JOB:WRITE} quand il modifie des jobs).
 */
@TestPropertySource(properties = {"scheduler.security.enabled=true", "scheduler.security.admins-initiaux=chef-test"})
class ChainVersionAclTest extends AbstractVersionsTest {

    private static final String PAYLOAD1 = "curl -H 'Authorization: Bearer PAYLOAD-SENSIBLE-1' https://x";
    private static final String PAYLOAD2 = "curl -H 'Authorization: Bearer PAYLOAD-SENSIBLE-2' https://x";

    @MockitoBean JwtDecoder jwtDecoder;
    @Autowired ApplicationContext contexte;
    @Autowired ChainSnapshotService snapshotService;

    /** Chaîne à deux versions dont seul le payload du job diffère. */
    private Chain chaineVersionnee(Environment app) {
        Job job = job(app, "appel", PAYLOAD1, 60);
        Chain chain = chaine(app, "acl");
        ChainStep a = new ChainStep();
        a.setChain(chain);
        a.setJob(job);
        a.setName("A");
        stepRepository.save(a);
        enregistrerVersion(chain, 1);
        job.setTaskPayload(PAYLOAD2);
        jobRepository.save(job);
        enregistrerVersion(chain, 2);
        return chain;
    }

    private void enregistrerVersion(Chain chain, long numero) {
        transactions.executeWithoutResult(t -> chainRepository.bumpVersion(chain.getId()));
        versionRepository.save(new ChainVersion(chain.getId(), numero, snapshotService.snapshot(chain.getId()),
                "alice", null, "PUBLISHED", Instant.now()));
        auditLogRepository.save(new AuditLog("PUBLISH_CHAIN_DESIGN", "chain " + chain.getId(), "alice",
                "{\"versionAvant\":" + (numero - 1) + ",\"versionApres\":" + numero + ",\"changes\":[\"étape ajoutée : A\"]}"));
    }

    /** Lecture des chaînes seulement : les payloads des jobs restent masqués. */
    private RequestPostProcessor lecteur(String codeApp) {
        return new DroitsDeTest(contexte).utilisateur("lecteur-" + codeApp, codeApp + ":CHAINE:READ");
    }

    /** Lit aussi les jobs : voit les payloads. */
    private RequestPostProcessor operateur(String codeApp) {
        return new DroitsDeTest(contexte).utilisateur("operateur-" + codeApp, codeApp + ":CHAINE:READ",
                codeApp + ":JOB:READ");
    }

    /** Peut restaurer une version (modifie chaîne et jobs). */
    private RequestPostProcessor concepteur(String codeApp) {
        return new DroitsDeTest(contexte).utilisateur("concepteur-" + codeApp, codeApp + ":CHAINE:WRITE", codeApp + ":MEP:EXECUTE",
                codeApp + ":JOB:WRITE", codeApp + ":JOB:EXECUTE_CODE");
    }

    private RequestPostProcessor sansDroit(String sujet) {
        return DroitsDeTest.jeton(sujet);
    }

    private JsonNode obtenir(String url, RequestPostProcessor jeton) throws Exception {
        return arbre(mvc.perform(get(url).with(jeton)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString());
    }

    private String corps(String url, RequestPostProcessor jeton) throws Exception {
        return mvc.perform(get(url).with(jeton)).andExpect(status().isOk()).andReturn().getResponse()
                .getContentAsString();
    }

    @Test
    void unLecteurVoitLesVersionsSansLesPayloads() throws Exception {
        Environment app = application("VA-LECTEUR");
        Chain chain = chaineVersionnee(app);
        RequestPostProcessor jeton = lecteur(app.getCode());

        assertThat(obtenir(versions(chain), jeton).get("total").asLong()).isEqualTo(2);
        JsonNode detail = obtenir(versions(chain) + "/2", jeton);
        assertThat(detail.get("payloadsMasked").asBoolean()).isTrue();
        assertThat(detail.at("/snapshot/jobs/0/taskPayload").asText()).isEqualTo("***");
        JsonNode comparaison = obtenir(versions(chain) + "/compare?from=1&to=2", jeton);
        assertThat(comparaison.get("payloadsMasked").asBoolean()).isTrue();
        assertThat(comparaison.get("identical").asBoolean()).isFalse(); // le changement reste visible
        JsonNode champ = comparaison.at("/jobs/modified/0/changes/0");
        assertThat(champ.get("field").asText()).isEqualTo("taskPayload");
        assertThat(champ.get("from").asText()).isEqualTo("***");
        assertThat(champ.get("to").asText()).isEqualTo("***");

        for (String url : List.of(versions(chain), versions(chain) + "/1", versions(chain) + "/2",
                versions(chain) + "/compare?from=1&to=2")) {
            assertThat(corps(url, jeton)).as(url).doesNotContain("PAYLOAD-SENSIBLE").doesNotContain("Bearer");
        }
    }

    @Test
    void unOperateurEtUnAdminVoientLesPayloads() throws Exception {
        Environment app = application("VA-OPERATEUR");
        Chain chain = chaineVersionnee(app);

        JsonNode operateur = obtenir(versions(chain) + "/1", operateur(app.getCode()));
        assertThat(operateur.get("payloadsMasked").asBoolean()).isFalse();
        assertThat(operateur.at("/snapshot/jobs/0/taskPayload").asText()).isEqualTo(PAYLOAD1);
        JsonNode comparaison = obtenir(versions(chain) + "/compare?from=1&to=2", operateur(app.getCode()));
        assertThat(comparaison.at("/jobs/modified/0/changes/0/from").asText()).isEqualTo(PAYLOAD1);
        assertThat(comparaison.at("/jobs/modified/0/changes/0/to").asText()).isEqualTo(PAYLOAD2);

        // administrateur initial : profil ADMIN attribué à sa première requête
        new DroitsDeTest(contexte).cataloguer(app); // le profil ADMIN couvre les applications du catalogue
        RequestPostProcessor admin = jwt().jwt(j -> j.subject("chef-sub").claim("preferred_username", "chef-test")
                .claim("groups", List.of("ordonnanceur")));
        assertThat(obtenir(versions(chain) + "/2", admin).at("/snapshot/jobs/0/taskPayload").asText())
                .isEqualTo(PAYLOAD2);
    }

    @Test
    void uneApplicationEtrangereEstRefuseePartout() throws Exception {
        Environment app = application("VA-ETRANGER");
        Chain chain = chaineVersionnee(app);
        Environment autre = application("VA-AUTRE");

        for (RequestPostProcessor jeton : List.of(lecteur(autre.getCode()), operateur(autre.getCode()),
                sansDroit("sans-profil-" + app.getCode()))) {
            for (String url : List.of(versions(chain), versions(chain) + "/1",
                    versions(chain) + "/compare?from=1&to=2")) {
                mvc.perform(get(url).with(jeton)).andExpect(status().isForbidden());
            }
        }
    }

    @Test
    void sansJetonRefuse() throws Exception {
        Environment app = application("VA-ANONYME");
        Chain chain = chaineVersionnee(app);

        mvc.perform(get(versions(chain))).andExpect(status().isUnauthorized());
    }

    @Test
    void leRetourArriereExigeLeDroitDEcritureSurLApplication() throws Exception {
        Environment app = application("VA-RESTORE");
        Chain chain = chaineVersionnee(app);
        Environment autre = application("VA-RESTORE-AUTRE");
        String url = versions(chain) + "/1/restore";
        String corps = "{\"version\":2}";

        for (RequestPostProcessor jeton : List.of(lecteur(app.getCode()), operateur(app.getCode()), concepteur(autre.getCode()),
                lecteur(autre.getCode()))) {
            mvc.perform(post(url).with(jeton).contentType("application/json").content(corps))
                    .andExpect(status().isForbidden());
        }
        mvc.perform(post(url).contentType("application/json").content(corps)).andExpect(status().isUnauthorized());
        assertThat(chainRepository.currentVersion(chain.getId())).isEqualTo(2);
        assertThat(audits(chain, "RESTORE_CHAIN_VERSION")).isEmpty();

        // CHAINE:WRITE sans JOB:WRITE : la restauration modifie un job, le refus annule tout
        RequestPostProcessor chaineSeule = new DroitsDeTest(contexte).utilisateur("chaine-seule-" + app.getCode(),
                app.getCode() + ":CHAINE:WRITE", app.getCode() + ":MEP:EXECUTE");
        mvc.perform(post(url).with(chaineSeule).contentType("application/json").content(corps))
                .andExpect(status().isForbidden());
        assertThat(chainRepository.currentVersion(chain.getId())).isEqualTo(2);

        mvc.perform(post(url).with(concepteur(app.getCode())).contentType("application/json").content(corps))
                .andExpect(status().isOk());
        assertThat(chainRepository.currentVersion(chain.getId())).isEqualTo(3);
        assertThat(JobsDeTest.jobsDe(jobRepository, chainRepository, app.getId()).get(0).getTaskPayload())
                .isEqualTo(PAYLOAD1);
        assertThat(audits(chain, "RESTORE_CHAIN_VERSION")).hasSize(1);
    }
}
