package com.homelab.app;

import com.homelab.app.repository.RunRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.data.domain.PageRequest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V47 (#147) : l'index partiel {@code idx_run_duree_job} (WHERE status = 'DONE_OK' AND forced = false) ne sert que si la
 * requête porte ces conditions en LITTÉRAUX (PostgreSQL doit les prouver au plan). Ce test vérifie le SQL réellement
 * généré par Hibernate pour {@code findRecentBornes}.
 */
@SpringBootTest(properties = {"spring.jpa.show-sql=true"})
@ExtendWith(OutputCaptureExtension.class)
class SqlDureePrevueTest {

    @Autowired RunRepository runRepository;

    @Test
    void laRequeteDeDureePrevuePorteSesConditionsEnLitteraux(CapturedOutput sortie) {
        runRepository.findRecentBornes(1L, PageRequest.of(0, 10));
        String sql = sortie.getOut().lines().filter(l -> l.contains("ended_at>") || l.contains("ended_at >"))
                .reduce((a, b) -> b).orElse("");
        assertThat(sql).as("SQL de findRecentBornes : " + sql).contains("'DONE_OK'");
        assertThat(sql.replace(" ", "").toLowerCase()).containsAnyOf("forced=false", "forced=0");
    }
}
