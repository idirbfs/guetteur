package com.homelab.app;

import com.homelab.app.domain.CatchUpPolicy;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.ChainDependency;
import com.homelab.app.domain.ChainStep;
import com.homelab.app.domain.DependencyCondition;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.JobType;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.domain.TargetType;
import com.homelab.app.repository.ChainDependencyRepository;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.Engine;
import com.homelab.app.scheduler.run.RunScheduler;
import org.aopalliance.intercept.MethodInterceptor;
import org.junit.jupiter.api.Test;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Transactions par run (#159) : compte les transactions NOUVELLES ouvertes par le moteur pour une production SIMULE
 * lancée par {@code Engine.fire} et menée à son terme, et les range par nom (méthode {@code @Transactional}, ou appelant
 * d'un {@code TransactionTemplate}). Le relevé est imprimé ; l'assertion borne le total pour empêcher une régression.
 */
@SpringBootTest
@org.springframework.test.context.TestPropertySource(properties = "scheduler.fins-regroupement-ms=10")
class TransactionsParRunTest {

    /** Compteur branché sur le gestionnaire de transactions. */
    static final class Compteur {
        final AtomicBoolean actif = new AtomicBoolean();
        final Map<String, AtomicLong> parNom = new ConcurrentHashMap<>();

        void noter(TransactionDefinition d) {
            if (!actif.get()) {
                return;
            }
            String nom = d != null && d.getName() != null ? d.getName() : appelant();
            parNom.computeIfAbsent(nom, k -> new AtomicLong()).incrementAndGet();
        }

        long total() {
            return parNom.values().stream().mapToLong(AtomicLong::get).sum();
        }

        private static String appelant() {
            for (StackTraceElement e : Thread.currentThread().getStackTrace()) {
                String c = e.getClassName();
                if (c.startsWith("com.homelab.app.") && !c.contains("TransactionsParRunTest") && !c.contains("$$")) {
                    return c.substring(c.lastIndexOf('.') + 1) + "." + e.getMethodName() + " (template)";
                }
            }
            return "(inconnu)";
        }
    }

    static final Compteur COMPTEUR = new Compteur();

    @TestConfiguration
    static class Branchement {
        @Bean
        static BeanPostProcessor compteurDeTransactions() {
            return new BeanPostProcessor() {
                @Override
                public Object postProcessAfterInitialization(Object bean, String name) {
                    if (!(bean instanceof PlatformTransactionManager)) {
                        return bean;
                    }
                    ProxyFactory f = new ProxyFactory(bean);
                    f.setProxyTargetClass(false); // getTransaction est final : proxy par interfaces
                    f.addAdvice((MethodInterceptor) inv -> {
                        Object r = inv.proceed();
                        if ("getTransaction".equals(inv.getMethod().getName()) && r instanceof TransactionStatus s
                                && s.isNewTransaction()) {
                            COMPTEUR.noter((TransactionDefinition) inv.getArguments()[0]);
                        }
                        return r;
                    });
                    return f.getProxy();
                }
            };
        }
    }

    private static final AtomicInteger SEQ = new AtomicInteger();

    @Autowired Engine engine;
    @Autowired RunScheduler runScheduler;
    @Autowired EnvironmentRepository environmentRepository;
    @Autowired ChainRepository chainRepository;
    @Autowired ChainStepRepository chainStepRepository;
    @Autowired ChainDependencyRepository dependencyRepository;
    @Autowired JobRepository jobRepository;
    @Autowired JobTriggerRepository triggerRepository;
    @Autowired ProductionRepository productionRepository;
    @Autowired RunRepository runRepository;

    @Test
    void transactionsParRunDUneProductionSimulee() throws InterruptedException {
        int couches = 3;
        int largeur = 8;
        Chain chain = chaine(couches, largeur);
        JobTrigger t = new JobTrigger();
        t.setTargetType(TargetType.CHAIN);
        t.setTargetId(chain.getId());
        t.setScheduleType(ScheduleType.MANUAL);
        t.setCatchUpPolicy(CatchUpPolicy.NONE);
        t.setEnabled(true);
        t = triggerRepository.save(t);

        COMPTEUR.parNom.clear();
        COMPTEUR.actif.set(true);
        Production p;
        try {
            p = engine.fire(t.getId());
            for (int i = 0; i < 200 && statut(p) != ProductionStatus.DONE_OK && statut(p) != ProductionStatus.DONE_KO; i++) {
                runScheduler.advance();
                Thread.sleep(20); // fins écrites par lot (#159) : laisser passer la fenêtre de regroupement
            }
        } finally {
            COMPTEUR.actif.set(false);
        }

        assertThat(statut(p)).isEqualTo(ProductionStatus.DONE_OK);
        int runs = couches * largeur;
        long total = COMPTEUR.total();
        StringBuilder releve = new StringBuilder("\n=== Transactions pour une production de " + runs + " runs SIMULE : "
                + total + " (" + String.format("%.1f", (double) total / runs) + " par run)\n");
        new TreeMap<>(COMPTEUR.parNom).entrySet().stream()
                .sorted((a, b) -> Long.compare(b.getValue().get(), a.getValue().get()))
                .forEach(e -> releve.append(String.format("%6d  %s%n", e.getValue().get(), e.getKey())));
        System.out.println(releve);
        assertThat((double) total / runs).as(releve.toString()).isLessThan(20);
    }

    /** Lecture du test lui-même : hors comptage. */
    private ProductionStatus statut(Production p) {
        boolean avant = COMPTEUR.actif.getAndSet(false);
        try {
            return productionRepository.findById(p.getId()).orElseThrow().getStatus();
        } finally {
            COMPTEUR.actif.set(avant);
        }
    }

    /** Chaîne de {@code couches} couches de {@code largeur} jobs SIMULE ; chaque étape dépend d'une étape de la couche précédente. */
    private Chain chaine(int couches, int largeur) {
        String code = "TXRUN" + SEQ.incrementAndGet() + "-" + System.nanoTime();
        Environment env = new Environment();
        env.setCode(code);
        env = environmentRepository.save(env);
        Chain chain = new Chain();
        chain.setEnvironment(env);
        chain.setName("chaine-" + code);
        chain = chainRepository.save(chain);
        List<ChainStep> precedente = new ArrayList<>();
        for (int c = 0; c < couches; c++) {
            List<ChainStep> courante = new ArrayList<>();
            for (int l = 0; l < largeur; l++) {
                Job j = new Job();
                j.setChainId(chain.getId());
                j.setName("sim-" + c + "-" + l);
                j.setType(JobType.SIMULE);
                j.setTaskPayload("{\"dureeMs\":0}");
                j = jobRepository.save(j);
                ChainStep s = new ChainStep();
                s.setChain(chain);
                s.setJob(j);
                s.setName("E" + c + "-" + l);
                s = chainStepRepository.save(s);
                if (!precedente.isEmpty()) {
                    ChainDependency d = new ChainDependency();
                    d.setStep(s);
                    d.setDependsOnStep(precedente.get(l));
                    d.setCondition(DependencyCondition.ON_SUCCESS);
                    dependencyRepository.save(d);
                }
                courante.add(s);
            }
            precedente = courante;
        }
        return chain;
    }
}
