package com.homelab.app;

import com.homelab.app.domain.Application;
import com.homelab.app.domain.Calendar;
import com.homelab.app.domain.CalendarDay;
import com.homelab.app.domain.CalendarDayStatus;
import com.homelab.app.domain.CalendarKind;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.domain.TargetType;
import com.homelab.app.repository.ApplicationRepository;
import com.homelab.app.repository.CalendarDayRepository;
import com.homelab.app.repository.CalendarRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.scheduler.PlanningService;
import com.homelab.app.scheduler.PlanningService.Difference;
import com.homelab.app.scheduler.PlanningService.TypeDifference;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** Simulation « et si férié / ouvert » du planning : lecture seule, différentiel supprimées / ajoutées / décalées. */
@SpringBootTest
@AutoConfigureMockMvc
class PlanningSimulationTest {

    @org.springframework.beans.factory.annotation.Autowired
    private com.homelab.app.repository.EnvironmentRepository envRepoD;

    /** Environnement par défaut des chaînes de test ({@code _OLD_}) : celui où se résolvent connexions et calendriers. */
    private com.homelab.app.domain.Environment environnementD() {
        return envRepoD.findByCode("_OLD_").orElseThrow();
    }

    @Autowired PlanningService planning;
    @Autowired MockMvc mvc;
    @Autowired ApplicationRepository applicationRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired CalendarRepository calendarRepository;
    @Autowired CalendarDayRepository dayRepository;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired com.homelab.app.scheduler.SchedulerProperties properties;

    private LocalDate aujourdhui() {
        return LocalDate.now(ZoneId.of(properties.getTimezone()));
    }

    private record Cadre(Chain chain, Calendar calendar) {}

    private Cadre cadre(String code, int offset, LocalDate jourFermeReel) {
        Application app = new Application();
        app.setCode(code);
        app.setName(code);
        app = applicationRepository.save(app);
        Chain chain = new Chain();
        chain.setApplication(app);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        Calendar cal = new Calendar();
        cal.setEnvironment(environnementD());
        cal.setName("cal-" + code);
        cal.setKind(CalendarKind.STANDARD);
        cal = calendarRepository.save(cal);
        if (jourFermeReel != null) {
            CalendarDay d = new CalendarDay();
            d.setCalendar(cal);
            d.setDayDate(jourFermeReel);
            d.setStatus(CalendarDayStatus.CLOSED);
            dayRepository.save(d);
        }
        JobTrigger t = new JobTrigger();
        t.setTargetType(TargetType.CHAIN);
        t.setTargetId(chain.getId());
        t.setCalendar(cal);
        t.setScheduleType(ScheduleType.CRON);
        t.setCronExpression("0 0 6 * * *");
        t.setProductionDateOffset(offset);
        t.setEnabled(true);
        triggerRepository.save(t);
        return new Cadre(chain, cal);
    }

    private List<Difference> pour(PlanningService.Simulation s, Chain chain) {
        return s.differences().stream().filter(d -> d.chainId().equals(chain.getId())).toList();
    }

    @Test
    void jourFermeSimuleSupprimeLeDeclenchementEtDecaleLeSuivant() {
        Cadre c = cadre("SIM-FERIE", -1, null);
        LocalDate ferie = aujourdhui().plusDays(3);

        var simulation = planning.simuler(14, new PlanningService.Hypothese(Set.of(ferie), Set.of(), Set.of()));

        List<Difference> diff = pour(simulation, c.chain());
        assertThat(diff).extracting(Difference::type, Difference::date)
                .containsExactlyInAnyOrder(
                        org.assertj.core.groups.Tuple.tuple(TypeDifference.SUPPRIMEE, ferie.toString()),
                        // J+4 a pour date de production J+3 (offset -1) : fermée, recalée sur J+2
                        org.assertj.core.groups.Tuple.tuple(TypeDifference.DECALEE, ferie.plusDays(1).toString()));
        Difference decalee = diff.stream().filter(d -> d.type() == TypeDifference.DECALEE).findFirst().orElseThrow();
        assertThat(decalee.productionDateAvant()).isEqualTo(ferie.toString());
        assertThat(decalee.productionDateApres()).isEqualTo(ferie.minusDays(1).toString());
    }

    @Test
    void jourOuvertSimuleAjouteLeDeclenchement() {
        LocalDate ferieReel = aujourdhui().plusDays(4);
        Cadre c = cadre("SIM-OUVERT", 0, ferieReel);

        var simulation = planning.simuler(14, new PlanningService.Hypothese(Set.of(), Set.of(ferieReel), Set.of()));

        assertThat(pour(simulation, c.chain())).extracting(Difference::type, Difference::date)
                .containsExactly(org.assertj.core.groups.Tuple.tuple(TypeDifference.AJOUTEE, ferieReel.toString()));
    }

    @Test
    void simulationLimiteAuxCalendriersDemandes() {
        Cadre c = cadre("SIM-CAL", 0, null);
        LocalDate ferie = aujourdhui().plusDays(2);

        var autreCalendrier = planning.simuler(14,
                new PlanningService.Hypothese(Set.of(ferie), Set.of(), Set.of(c.calendar().getId() + 9999)));
        var bonCalendrier = planning.simuler(14,
                new PlanningService.Hypothese(Set.of(ferie), Set.of(), Set.of(c.calendar().getId())));

        assertThat(pour(autreCalendrier, c.chain())).isEmpty();
        assertThat(pour(bonCalendrier, c.chain())).hasSize(1);
    }

    @Test
    void simulationNEcritRienDansLesCalendriers() {
        Cadre c = cadre("SIM-LECTURE", 0, null);
        LocalDate ferie = aujourdhui().plusDays(2);
        long avant = dayRepository.count();

        planning.simuler(14, new PlanningService.Hypothese(Set.of(ferie), Set.of(), Set.of()));

        assertThat(dayRepository.count()).isEqualTo(avant);
        assertThat(planning.plan(14).stream().filter(p -> p.chainId().equals(c.chain().getId())).findFirst()
                .orElseThrow().days().get(2).closed()).as("le planning réel est inchangé").isFalse();
    }

    @Test
    void endpointSimulationDoubleMapping() throws Exception {
        Cadre c = cadre("SIM-HTTP", 0, null);
        String ferie = aujourdhui().plusDays(2).toString();
        for (String base : List.of("/api/v1/planning/simulation", "/api/planning/simulation")) {
            mvc.perform(get(base).param("jours", "14").param("ferie", ferie).param("ferie", aujourdhui().plusDays(5).toString()))
                    .andExpect(status().isOk())
                    .andExpect(jsonPath("$.planning").isArray())
                    .andExpect(jsonPath("$.differences[?(@.chainId==" + c.chain().getId() + " && @.type=='SUPPRIMEE')]").isNotEmpty());
        }
    }
}
