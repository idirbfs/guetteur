package com.homelab.app.scheduler.run.sql;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** Découpage des scripts SQL et liens nommés :NOM (jamais de substitution de texte). */
class SqlScriptParserTest {

    @Test
    void deuxInstructions() {
        List<SqlStatement> r = SqlScriptParser.analyser("SELECT 1;\nSELECT 2;");
        assertThat(r).extracting(SqlStatement::sql).containsExactly("SELECT 1", "SELECT 2");
    }

    @Test
    void pointVirguleDansUnLitteralNeSepare() {
        List<SqlStatement> r = SqlScriptParser.analyser("SELECT 'a;\nb';");
        assertThat(r).hasSize(1);
        assertThat(r.get(0).sql()).isEqualTo("SELECT 'a;\nb'");
    }

    @Test
    void pointVirguleMilieuDeLigneNeSepare() {
        assertThat(SqlScriptParser.analyser("SELECT 1; SELECT 2")).hasSize(1);
    }

    @Test
    void lienRemplaceParPointInterrogation() {
        SqlStatement s = SqlScriptParser.analyser("SELECT * FROM t WHERE d = :DATE_PRODUCTION").get(0);
        assertThat(s.sql()).isEqualTo("SELECT * FROM t WHERE d = ?");
        assertThat(s.params()).containsExactly("DATE_PRODUCTION");
    }

    @Test
    void lienRepeteDansLOrdre() {
        SqlStatement s = SqlScriptParser.analyser("SELECT :A, :B, :A").get(0);
        assertThat(s.sql()).isEqualTo("SELECT ?, ?, ?");
        assertThat(s.params()).containsExactly("A", "B", "A");
    }

    @Test
    void deuxPointsDansUnLitteral() {
        SqlStatement s = SqlScriptParser.analyser("SELECT '12:30'").get(0);
        assertThat(s.sql()).isEqualTo("SELECT '12:30'");
        assertThat(s.params()).isEmpty();
    }

    @Test
    void deuxPointsDansUnCommentaire() {
        SqlStatement s = SqlScriptParser.analyser("-- :X\nSELECT 1 /* :Y */").get(0);
        assertThat(s.sql()).isEqualTo("-- :X\nSELECT 1 /* :Y */");
        assertThat(s.params()).isEmpty();
    }

    @Test
    void castPostgres() {
        SqlStatement s = SqlScriptParser.analyser("SELECT x::int, :A::text").get(0);
        assertThat(s.sql()).isEqualTo("SELECT x::int, ?::text");
        assertThat(s.params()).containsExactly("A");
    }

    @Test
    void apostropheDoublee() {
        List<SqlStatement> r = SqlScriptParser.analyser("SELECT 'l''a;\nb';");
        assertThat(r).hasSize(1);
        assertThat(r.get(0).sql()).isEqualTo("SELECT 'l''a;\nb'");
    }

    @Test
    void identifiantEntreGuillemets() {
        SqlStatement s = SqlScriptParser.analyser("SELECT \"a:B\" FROM t").get(0);
        assertThat(s.params()).isEmpty();
    }

    @Test
    void scriptVideOuBlanc() {
        assertThat(SqlScriptParser.analyser("")).isEmpty();
        assertThat(SqlScriptParser.analyser("  \n ; \n")).isEmpty();
        assertThat(SqlScriptParser.analyser(null)).isEmpty();
    }
}
