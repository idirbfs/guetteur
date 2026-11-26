package com.homelab.app.scheduler.creation;

import com.homelab.app.domain.*;
import com.homelab.app.execution.BlocsIdentifiants;
import com.homelab.app.execution.shard.ShardRouter;
import org.springframework.beans.factory.annotation.Autowired;
import com.homelab.app.execution.EtatProduction;
import com.homelab.app.execution.EtatRun;
import com.homelab.app.execution.MagasinExecutions;
import com.homelab.app.execution.Topologie;
import com.homelab.app.execution.moteur.SourceConfiguration;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.ChainStepRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.repository.SautEtapePrevuRepository;
import com.homelab.app.scheduler.SchedulerMetrics;
import com.homelab.app.tempsreel.EvenementTempsReel;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.OptionalLong;

/**
 * Registre des productions en mode redis : productions et runs sont créés dans le magasin d'exécution, plus dans
 * PostgreSQL. Les productions d'avant la bascule (et l'archive) restent lues dans PostgreSQL pour l'idempotence.
 * Les étapes, les sauts prévus et les chaînes (configuration) restent dans PostgreSQL. La {@link Production} renvoyée
 * n'est jamais persistée : elle ne sert qu'à porter l'identifiant et la date à l'appelant.
 */
@Component
@ConditionalOnProperty(name = "scheduler.moteur.mode", havingValue = "redis")
public class RegistreProductionsRedis implements RegistreProductions {

    private static final Logger log = LoggerFactory.getLogger(RegistreProductionsRedis.class);

    private final MagasinExecutions magasin;
    private final BlocsIdentifiants blocs;
    private final ProductionRepository productionRepository;
    private final ChainStepRepository stepRepository;
    private final ChainRepository chainRepository;
    private final SautEtapePrevuRepository sautsPrevus;
    private final PublicateurTempsReel temps;
    private final SchedulerMetrics metrics;
    private final SourceConfiguration source;
    private final ShardRouter router;

    /** Un seul shard (comportement historique). */
    public RegistreProductionsRedis(MagasinExecutions magasin, BlocsIdentifiants blocs,
                                    ProductionRepository productionRepository, ChainStepRepository stepRepository,
                                    ChainRepository chainRepository, SautEtapePrevuRepository sautsPrevus,
                                    PublicateurTempsReel temps, SchedulerMetrics metrics, SourceConfiguration source) {
        this(magasin, blocs, productionRepository, stepRepository, chainRepository, sautsPrevus, temps, metrics, source,
                new ShardRouter(1));
    }

    @Autowired
    public RegistreProductionsRedis(MagasinExecutions magasin, BlocsIdentifiants blocs,
                                    ProductionRepository productionRepository, ChainStepRepository stepRepository,
                                    ChainRepository chainRepository, SautEtapePrevuRepository sautsPrevus,
                                    PublicateurTempsReel temps, SchedulerMetrics metrics, SourceConfiguration source,
                                    ShardRouter router) {
        this.router = router;
        this.magasin = magasin;
        this.blocs = blocs;
        this.productionRepository = productionRepository;
        this.stepRepository = stepRepository;
        this.chainRepository = chainRepository;
        this.sautsPrevus = sautsPrevus;
        this.temps = temps;
        this.metrics = metrics;
        this.source = source;
    }

    @Override
    public Optional<Production> derniere(long chaineId, LocalDate date) {
        OptionalInt occurrence = magasin.derniereOccurrence(chaineId, date);
        if (occurrence.isPresent()) {
            OptionalLong id = magasin.idProduction(chaineId, date, occurrence.getAsInt());
            Optional<EtatProduction> etat = id.isPresent() ? magasin.production(id.getAsLong()) : Optional.empty();
            if (etat.isPresent()) {
                return Optional.of(depuisEtat(chainRepository.findById(chaineId).orElse(null), etat.get()));
            }
        }
        // productions d'avant la bascule, ou archivées
        return productionRepository.findFirstByChainIdAndDateProductionOrderByOccurrenceDesc(chaineId, date);
    }

    @Override
    public Optional<Production> parId(long productionId) {
        Optional<EtatProduction> etat = magasin.production(productionId);
        if (etat.isPresent()) {
            return Optional.of(depuisEtat(chainRepository.findById(etat.get().chaineId()).orElse(null), etat.get()));
        }
        return productionRepository.findById(productionId); // productions d'avant la bascule, ou archivées
    }

    @Override
    public long nombreActives(long chaineId) {
        return magasin.nombreProductionsActives(chaineId) + productionRepository.countByChainIdAndStatusIn(chaineId,
                List.of(ProductionStatus.PENDING, ProductionStatus.RUNNING));
    }

    @Override
    public boolean existe(long chaineId, LocalDate date, int occurrence) {
        OptionalInt derniere = magasin.derniereOccurrence(chaineId, date);
        if (derniere.isPresent() && derniere.getAsInt() >= occurrence) {
            return true;
        }
        return productionRepository.findByChainIdAndDateProductionAndOccurrence(chaineId, date, occurrence).isPresent();
    }

    /** Crée la production et ses runs WAITING (un par étape active) dans le magasin ; rejeu : renvoie la production existante. */
    @Override
    public Production creer(Chain chain, LocalDate productionDate, int occurrence, Instant slot, Instant now) {
        return creer(chain, productionDate, occurrence, slot, now, null, null, null);
    }

    /** Production fille d'une étape SUB_CHAIN : occurrence 0, immédiate, avec son parent (run, production, étape). */
    @Override
    public Production creerFille(Chain chain, LocalDate date, long parentProductionId, long parentRunId, long parentEtapeId,
                                 Instant now) {
        return creer(chain, date, 0, now, now, parentRunId, parentProductionId, parentEtapeId);
    }

    private Production creer(Chain chain, LocalDate productionDate, int occurrence, Instant slot, Instant now,
                             Long parentRunId, Long parentProductionId, Long parentEtapeId) {
        boolean anticipee = slot.isAfter(now);
        long idProduction = blocs.prochaineProduction(router.shardDeChaine(chain.getId()), router.shards());
        EtatProduction etat = new EtatProduction(idProduction, chain.getId(), productionDate, occurrence,
                ProductionStatus.PENDING, chain.getVersion() == null ? 0 : chain.getVersion().intValue(),
                anticipee ? slot : null, parentRunId, parentProductionId, parentEtapeId);

        List<EtatRun> runs = new ArrayList<>();
        List<ChainStep> etapes = new ArrayList<>();
        for (ChainStep step : stepRepository.findByChainIdAndRetiredFalseOrderByOrderHintAscNameAsc(chain.getId())) {
            RunStatus statut = RunStatus.WAITING;
            Instant fin = null;
            String details = null;
            boolean saute = false;
            // un saut prévu vaut pour la date de production : il n'est consommé que par la première occurrence (rang 0)
            if (occurrence == 0 && sautsPrevus.consommer(step.getId(), productionDate) > 0) {
                statut = RunStatus.SKIPPED;
                saute = true;
                fin = now;
                details = "sauté par l'opérateur (saut prévu pour le " + productionDate + ")";
            }
            long idRun = blocs.prochainRun(router.shardDe(idProduction), router.shards());
            runs.add(new EtatRun(idRun, idProduction, step.getId(), step.getJob().getId(),
                    step.getJob().getType(), statut, 0, null, fin, null, null, null, saute, details));
            etapes.add(step);
        }

        long idCree = magasin.creerProduction(etat, runs, topologie(etat.versionChaine(), chain.getId(), etapes, runs));
        if (idCree != idProduction) {
            // création concurrente ou rejeu : la production existante fait foi, rien n'est publié ni compté
            EtatProduction existante = magasin.production(idCree).orElse(etat);
            log.debug("Production de la chaîne {} (date {}, occurrence {}) déjà créée : {}", chain.getId(),
                    productionDate, occurrence, idCree);
            return depuisEtat(chain, existante);
        }
        if (anticipee && metrics != null) {
            metrics.productionAnticipee();
        }
        log.info("Production {} créée pour la chaîne {} (date de production {}, occurrence {})",
                idProduction, chain.getId(), productionDate, occurrence);
        // un seul événement pour la production et ses runs WAITING (le client relit les runs), après le commit
        temps.publier(EvenementTempsReel.production(chain.getId(), idProduction, ProductionStatus.PENDING.name(), null));
        return depuisEtat(chain, etat);
    }

    /**
     * Place de chaque run dans le graphe : runs prérequis (mêmes liens que l'évaluation, {@link SourceConfiguration#prerequis})
     * et runs qui en dépendent. Un prérequis sans run dans cette production n'est pas listé : l'évaluation ne l'y trouve pas
     * non plus.
     */
    private Map<Long, Topologie> topologie(int version, long chaineId, List<ChainStep> etapes, List<EtatRun> runs) {
        Map<Long, Long> runDeEtape = new HashMap<>();
        for (int i = 0; i < etapes.size(); i++) {
            runDeEtape.put(etapes.get(i).getId(), runs.get(i).id());
        }
        Map<Long, List<Long>> precedents = new HashMap<>();
        Map<Long, List<Long>> suivants = new HashMap<>();
        for (int i = 0; i < etapes.size(); i++) {
            long runId = runs.get(i).id();
            List<Long> pre = new ArrayList<>();
            for (SourceConfiguration.Prerequis p : source.prerequis(chaineId, version, etapes.get(i).getId())) {
                Long prerequis = runDeEtape.get(p.etapeId());
                if (prerequis != null) {
                    pre.add(prerequis);
                    suivants.computeIfAbsent(prerequis, k -> new ArrayList<>()).add(runId);
                }
            }
            precedents.put(runId, pre);
        }
        Map<Long, Topologie> res = new HashMap<>();
        for (EtatRun r : runs) {
            res.put(r.id(), new Topologie(precedents.getOrDefault(r.id(), List.of()), suivants.getOrDefault(r.id(), List.of())));
        }
        return res;
    }

    /** Production non persistée, reflet de l'état du magasin (jamais sauvegardée par JPA). */
    private static Production depuisEtat(Chain chain, EtatProduction etat) {
        Production p = new Production();
        p.setId(etat.id());
        p.setChain(chain);
        p.setDateProduction(etat.date());
        p.setOccurrence(etat.occurrence());
        p.setStatus(etat.statut());
        p.setScheduledAt(etat.prevueLe());
        p.setParentRunId(etat.parentRunId());
        return p;
    }
}
