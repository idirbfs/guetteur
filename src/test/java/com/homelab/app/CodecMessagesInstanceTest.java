package com.homelab.app;

import com.homelab.app.agent.protocole.CodecMessages;
import com.homelab.app.agent.protocole.MessageAgent;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Instant;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Champ facultatif {@code instance} du BONJOUR : écriture, lecture et tolérance. */
class CodecMessagesInstanceTest {

    private static final String UUID_TEST = "3f2b8c1e-0000-4000-8000-000000000001";

    private static MessageAgent.Bonjour bonjour(String instance) {
        return new MessageAgent.Bonjour("a1", "1.0", 1, "21", "Linux", "h", Instant.parse("2026-01-01T00:00:00Z"),
                List.of(), List.of(), List.of(), instance);
    }

    @Test
    void bonjourSansInstanceNeLEcritPas() {
        assertThat(CodecMessages.ecrire(bonjour(null))).doesNotContain("instance");
    }

    @Test
    void bonjourAvecInstanceAllerRetour() {
        MessageAgent.Bonjour lu = (MessageAgent.Bonjour) CodecMessages.lire(CodecMessages.ecrire(bonjour(UUID_TEST)));
        assertThat(lu.instance()).isEqualTo(UUID_TEST);
    }

    @ParameterizedTest
    @ValueSource(strings = {"42", "[\"a\"]", "\"\"", "\"a b\"", "\"x\\u0000y\"", "{\"k\":1}", "null"})
    void instanceInvalideDevientAbsente(String valeur) {
        String json = "{\"type\":\"BONJOUR\",\"nom\":\"a1\",\"version\":\"1.0\",\"protocole\":1,\"instance\":" + valeur + "}";
        MessageAgent.Bonjour lu = (MessageAgent.Bonjour) CodecMessages.lire(json);
        assertThat(lu.nom()).isEqualTo("a1");
        assertThat(lu.version()).isEqualTo("1.0");
        assertThat(lu.instance()).isNull();
    }

    @Test
    void instanceEnormeDevientAbsente() {
        String json = "{\"type\":\"BONJOUR\",\"nom\":\"a1\",\"version\":\"1.0\",\"protocole\":1,\"instance\":\""
                + "a".repeat(10_000) + "\"}";
        assertThat(((MessageAgent.Bonjour) CodecMessages.lire(json)).instance()).isNull();
    }
}
