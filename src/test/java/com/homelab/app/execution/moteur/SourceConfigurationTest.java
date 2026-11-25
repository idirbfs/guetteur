package com.homelab.app.execution.moteur;

import com.homelab.app.JobsDeTest;
import com.homelab.app.domain.*;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.repository.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** Configuration lue dans postgres pour le moteur Redis : cache par version, priorité, ressources, run non persisté. */
@SpringBootTest(properties = {"scheduler.moteur.mode=redis", "scheduler.moteur.magasin=memoire"})
class SourceConfigurationTest {

    private static final AtomicInteger N = new AtomicInteger();

    @Autowired SourceConfiguration source;
    @Autowired EnvironmentRepository environments;
    @Autowired ChainRepository chaines;
    @Autowired ChainStepRepository etapes;
    @Autowired ChainDependencyRepository dependances;
    @Autowired JobRepository jobs;
    @Autowired JobRessourceRepository jobRessources;
    @Autowired RessourceRepository ressources;
    @Autowired RunRepository runs;
    @Autowired VariableRepository variables;
    @Autowired ChainLinkRepository liens;
    @Autowired ProductionRepository productions;

    @Test
    void prerequisCachesParVersion() {
        ChainDependencyRepository depot = mock(ChainDependencyRepository.class);
        when(depot.dependancesLegeres(anyLong())).thenReturn(List.of(
                new com.homelab.app.scheduler.run.DependanceLegere(1L, 20L, 10L, DependencyCondition.ON_FAILURE, false),
                new com.homelab.app.scheduler.run.DependanceLegere(1L, 20L, 11L, DependencyCondition.ON_SUCCESS, true)));
        SourceConfigurationPostgres s = new SourceConfigurationPostgres(depot, mock(ChainRepository.class),
                mock(ChainStepRepository.class), mock(JobRepository.class), mock(JobRessourceRepository.class),
                mock(com.homelab.app.repository.RessourceRepository.class), mock(com.homelab.app.scheduler.VariableService.class), null, null,
                new com.homelab.app.scheduler.SchedulerProperties());

        assertThat(s.prerequis(1L, 3, 20L)).containsExactly(
                new SourceConfiguration.Prerequis(10L, DependencyCondition.ON_FAILURE)); // le prérequis retiré est exclu
        assertThat(s.prerequis(1L, 3, 21L)).isEmpty();
        verify(depot, times(1)).dependancesLegeres(1L);
        s.prerequis(1L, 4, 20L); // nouvelle version : relu
        verify(depot, times(2)).dependancesLegeres(1L);
    }

    private Job job(Chain c, String nom, int priorite) {
        Job j = new Job();
        j.setChainId(c.getId());
        j.setName(nom);
        j.setType(JobType.SHELL);
        j.setTaskPayload("true");
        j.setPriorite(priorite);
        return jobs.save(j);
    }

    private Chain chaine(Environment env) {
        Chain c = new Chain();
        c.setEnvironment(env);
        c.setName("chaine-" + N.incrementAndGet());
        return chaines.save(c);
    }

    private Environment environnement() {
        Environment e = new Environment();
        e.setCode("SRC-" + N.incrementAndGet());
        return environments.save(e);
    }

    @Test
    void prioriteEtRessourcesDuJob() {
        Environment env = environnement();
        Chain c = chaine(env);
        Job simple = job(c, "simple", 7);
        Job avecRessource = job(c, "ressource", -3);
        Ressource r = new Ressource();
        r.setEnvironment(env);
        r.setName("mutex");
        r.setType(RessourceType.MUTEX);
        r.setCapacite(1);
        r = ressources.save(r);
        jobRessources.save(new JobRessource(avecRessource.getId(), r.getId(), 1));

        assertThat(source.priorite(simple.getId())).isEqualTo(7);
        assertThat(source.priorite(avecRessource.getId())).isEqualTo(-3);
        assertThat(source.aDesRessources(simple.getId())).isFalse();
        assertThat(source.aDesRessources(avecRessource.getId())).isTrue();
        assertThat(source.ressources(simple.getId())).isEmpty();
        assertThat(source.ressources(avecRessource.getId())).containsExactly(
                new com.homelab.app.execution.BesoinRessource(r.getId(), "mutex", 1, 1, r.getTtlSecondes()));
        assertThat(source.contexte(c.getId())).isEqualTo(new SourceConfiguration.Contexte(env.getCode(), c.getName()));
    }

    @Test
    void runConstruitSansEtrePersiste() {
        Environment env = environnement();
        Chain c = chaine(env);
        Job j = job(c, "j", 0);
        ChainStep etape = new ChainStep();
        etape.setChain(c);
        etape.setJob(j);
        etape.setName("etape");
        etape = etapes.save(etape);
        long avant = runs.count();

        EtatProduction p = new EtatProduction(1_000_000_000_500L, c.getId(), LocalDate.of(2026, 11, 23), 0,
                ProductionStatus.PENDING, 1, null);
        EtatRun e = new EtatRun(1_000_000_000_501L, p.id(), etape.getId(), j.getId(), JobType.SHELL, RunStatus.RUNNING, 3,
                Instant.parse("2026-11-23T10:00:00Z"), null, "pod-a", null, null, false, null);
        Run run = source.construireRun(p, e);

        assertThat(runs.count()).isEqualTo(avant);
        assertThat(run.getId()).isEqualTo(e.id());
        assertThat(run.getAttempt()).isEqualTo(2);
        assertThat(run.getStatus()).isEqualTo(RunStatus.RUNNING);
        assertThat(run.getJob().getId()).isEqualTo(j.getId());
        assertThat(run.getJob().getTaskPayload()).isEqualTo("true");
        assertThat(run.getChainStep().getId()).isEqualTo(etape.getId());
        assertThat(run.getProduction().getId()).isEqualTo(p.id());
        assertThat(run.getProduction().getChain().getId()).isEqualTo(c.getId());
        assertThat(run.getProduction().getChain().getEnvironmentCode()).isEqualTo(env.getCode());
    }

    @Test
    void timeoutDuJob() {
        Chain c = chaine(environnement());
        Job sans = job(c, "sans-timeout", 0);
        Job avec = job(c, "avec-timeout", 0);
        avec.setTimeoutSeconds(900);
        jobs.save(avec);

        assertThat(source.timeoutSecondes(sans.getId())).isEqualTo(3600); // défaut de la colonne
        assertThat(source.timeoutSecondes(avec.getId())).isEqualTo(900);
        assertThat(source.timeoutSecondes(987_654_321L)).isNull();
    }

    @Test
    void finDuJob() {
        Chain c = chaine(environnement());
        Job defaut = job(c, "defaut", 0);
        Job retry = job(c, "retry", 0);
        retry.setRetryCount(2);
        retry.setRetryDelaySeconds(5);
        retry.setPropagerErreur(false);
        retry = jobs.save(retry);

        assertThat(source.fin(defaut.getId())).isEqualTo(new SourceConfiguration.Fin(0, 60, true));
        assertThat(source.fin(retry.getId())).isEqualTo(new SourceConfiguration.Fin(2, 5, false));
        assertThat(source.fin(-1)).isEqualTo(new SourceConfiguration.Fin(0, 60, true)); // job inconnu
    }

    @Test
    void payloadDUnePorte() {
        Chain c = chaine(environnement());
        Job porte = job(c, "porte", 0);
        porte.setType(JobType.GATE);
        porte.setTaskPayload("{\"operateur\":\"ET\"}");
        porte = jobs.save(porte);
        assertThat(source.payload(porte.getId())).isEqualTo("{\"operateur\":\"ET\"}");
        assertThat(source.payload(-1)).isNull();
    }

    private Variable variable(Chain c, String nom, String valeur, boolean secret) {
        Variable v = new Variable();
        v.setScope(VariableScope.CHAIN);
        v.setScopeId(c.getId());
        v.setName(nom);
        v.setValue(valeur);
        v.setSecret(secret);
        return variables.save(v);
    }

    private String message(Chain c, Job j, String payload) {
        j.setTaskPayload(payload);
        j = jobs.save(j);
        EtatProduction p = new EtatProduction(1_000_000_000_600L, c.getId(), LocalDate.of(2026, 11, 23), 0,
                ProductionStatus.PENDING, 1, null);
        EtatRun e = new EtatRun(1_000_000_000_601L, p.id(), 0, j.getId(), JobType.ERREUR_APPLICATION, RunStatus.WAITING, 0,
                null, null, null, null, null, false, null);
        return source.messageErreur(p, e);
    }

    @Test
    void messageErreurRenduEtMasque() {
        Chain c = chaine(environnement());
        variable(c, "CLIENT", "ACME", false);
        variable(c, "LONG", "A".repeat(100), false);
        variable(c, "TOKEN", "s3cr3t-valeur", true);
        Job j = job(c, "erreur", 0);
        j.setType(JobType.ERREUR_APPLICATION);

        assertThat(message(c, j, "{\"message\":\"échec chez {{CLIENT}} le {{DATE_PRODUCTION}}\"}"))
                .isEqualTo("échec chez ACME le 2026-11-23");
        assertThat(message(c, j, "{\"message\":\"jeton {{TOKEN}} refusé\"}")).isEqualTo("jeton *** refusé");
        assertThat(message(c, j, "{\"message\":\"" + "x".repeat(450) + "{{LONG}}\"}")).hasSize(500);
    }

    @Test
    void messageErreurRefusePayloadIllisibleOuVariableInconnue() {
        Chain c = chaine(environnement());
        Job j = job(c, "erreur", 0);
        j.setType(JobType.ERREUR_APPLICATION);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> message(c, j, "pas du json"))
                .isInstanceOf(IllegalArgumentException.class);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> message(c, j, "{\"message\":\"{{INCONNUE}}\"}"))
                .isInstanceOf(com.homelab.app.scheduler.run.UnknownVariableException.class);
    }

    @Test
    void liensEntrants() {
        Environment env = environnement();
        Chain a = chaine(env);
        Chain c = chaine(env);
        Chain b = chaine(env);
        liens.save(new ChainLink(a.getId(), b.getId(), DependencyCondition.ON_SUCCESS));
        liens.save(new ChainLink(c.getId(), b.getId(), DependencyCondition.ALWAYS));

        assertThat(source.liensEntrants(b.getId())).containsExactlyInAnyOrder(
                new SourceConfiguration.LienEntrant(a.getId(), DependencyCondition.ON_SUCCESS),
                new SourceConfiguration.LienEntrant(c.getId(), DependencyCondition.ALWAYS));
        assertThat(source.liensEntrants(a.getId())).isEmpty();
    }

    @Test
    void statutArchiveDernierRangInferieur() {
        Chain a = chaine(environnement());
        LocalDate jour = LocalDate.of(2026, 11, 23);
        production(a, jour, 0, ProductionStatus.DONE_OK);
        production(a, jour, 2, ProductionStatus.DONE_KO);

        assertThat(source.statutArchive(a.getId(), jour, 0)).contains(ProductionStatus.DONE_OK);
        assertThat(source.statutArchive(a.getId(), jour, 1)).contains(ProductionStatus.DONE_OK);
        assertThat(source.statutArchive(a.getId(), jour, 5)).contains(ProductionStatus.DONE_KO);
        assertThat(source.statutArchive(a.getId(), jour.plusDays(1), 0)).isEmpty();
    }

    private void production(Chain c, LocalDate date, int occurrence, ProductionStatus statut) {
        Production p = new Production();
        p.setChain(c);
        p.setDateProduction(date);
        p.setOccurrence(occurrence);
        p.setStatus(statut);
        productions.save(p);
    }
}
