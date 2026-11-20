package com.homelab.app.scheduler;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** Contrat du payload d'un job SUB_CHAIN (analyse pure, sans base). */
class SousChaineCibleTest {

    @Test
    void cibleParIdentifiantAvecDecalageParDefaut() {
        SousChaineCible c = SousChaineCible.analyser("{\"chainId\": 12}");
        assertThat(c.chainId()).isEqualTo(12L);
        assertThat(c.chain()).isNull();
        assertThat(c.application()).isNull();
        assertThat(c.offsetDays()).isZero();
    }

    @Test
    void cibleParNomEtApplicationAvecDecalage() {
        SousChaineCible c = SousChaineCible.analyser(
                "{\"chain\": \"chargement\", \"application\": \"DWH\", \"offsetDays\": -1}");
        assertThat(c.chainId()).isNull();
        assertThat(c.chain()).isEqualTo("chargement");
        assertThat(c.application()).isEqualTo("DWH");
        assertThat(c.offsetDays()).isEqualTo(-1);
    }

    @Test
    void cibleParNomEtEnvironnement() {
        SousChaineCible c = SousChaineCible.analyser("{\"chain\": \"chargement\", \"environment\": \"PROD\"}");
        assertThat(c.chain()).isEqualTo("chargement");
        assertThat(c.environment()).isEqualTo("PROD");
        assertThat(c.application()).isNull();
        assertRefuse("{\"chain\": \"x\", \"environment\": \"A\", \"application\": \"B\"}", "pas les deux");
        assertRefuse("{\"chainId\": 1, \"environment\": \"A\"}", "environment");
    }

    @Test
    void payloadVideOuPasUnObjetRefuse() {
        assertRefuse(null, "obligatoire");
        assertRefuse("  ", "obligatoire");
        assertRefuse("[1]", "objet JSON");
        assertRefuse("pas du json", "JSON");
    }

    @Test
    void ilFautExactementUneFormeDeCible() {
        assertRefuse("{}", "chainId");
        assertRefuse("{\"offsetDays\": 1}", "chainId");
        assertRefuse("{\"chainId\": 1, \"chain\": \"x\"}", "pas les deux");
    }

    @Test
    void champInconnuRefuse() {
        assertRefuse("{\"chainId\": 1, \"dateMode\": \"SAME\"}", "dateMode");
    }

    @Test
    void typesEtBornesDesChamps() {
        assertRefuse("{\"chainId\": \"12\"}", "chainId");
        assertRefuse("{\"chainId\": 0}", "chainId");
        assertRefuse("{\"chainId\": 1.5}", "chainId");
        assertRefuse("{\"chain\": \"\"}", "chain");
        assertRefuse("{\"chain\": 3}", "chain");
        assertRefuse("{\"chainId\": 1, \"application\": \"X\"}", "environment");
        assertRefuse("{\"chain\": \"x\", \"application\": \" \"}", "application");
        assertRefuse("{\"chain\": \"x\", \"environment\": \" \"}", "environment");
        assertRefuse("{\"chainId\": 1, \"offsetDays\": 367}", "offsetDays");
        assertRefuse("{\"chainId\": 1, \"offsetDays\": -367}", "offsetDays");
        assertRefuse("{\"chainId\": 1, \"offsetDays\": \"1\"}", "offsetDays");
        assertRefuse("{\"chainId\": 1, \"offsetDays\": 0.5}", "offsetDays");
        assertThat(SousChaineCible.analyser("{\"chainId\": 1, \"offsetDays\": 366}").offsetDays()).isEqualTo(366);
        assertThat(SousChaineCible.analyser("{\"chainId\": 1, \"offsetDays\": -366}").offsetDays()).isEqualTo(-366);
    }

    private static void assertRefuse(String payload, String fragment) {
        assertThatThrownBy(() -> SousChaineCible.analyser(payload))
                .isInstanceOf(SousChaineInvalide.class)
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining(fragment);
    }
}
