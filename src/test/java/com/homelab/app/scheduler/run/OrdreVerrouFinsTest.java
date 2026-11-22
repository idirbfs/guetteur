package com.homelab.app.scheduler.run;

import com.homelab.app.domain.Run;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** #165 : les fins d'un lot sont écrites par id de run croissant, comme tous les autres lots du moteur. */
class OrdreVerrouFinsTest {

    private static RunStateService.FinDeRun fin(long id) {
        Run r = new Run();
        org.springframework.test.util.ReflectionTestUtils.setField(r, "id", id);
        return new RunStateService.FinDeRun(r, 0, null, null, 0);
    }

    @Test
    void lesFinsSontTrieesParIdCroissant() {
        List<RunStateService.FinDeRun> tries = RunStateService.finsEnOrdreDeVerrou(List.of(fin(30), fin(10), fin(20)));
        assertThat(tries).extracting(f -> f.run().getId()).containsExactly(10L, 20L, 30L);
    }
}
