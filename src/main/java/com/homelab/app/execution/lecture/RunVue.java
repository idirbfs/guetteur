package com.homelab.app.execution.lecture;

import com.homelab.app.domain.JobType;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.execution.ProductionLue;

import java.time.Instant;
import java.util.Map;

/**
 * Run du magasin vu par les écrans (champs bruts convertis). Un champ absent du hash vaut {@code null} (ou {@code false} /
 * {@code 0}) : les lots qui ajoutent des champs ({@code force}, {@code agent}, {@code finEnregistree}…) n'imposent rien ici.
 * Jamais de secret ni de payload.
 */
public record RunVue(long id, long productionId, long etapeId, long jobId, JobType type, RunStatus statut, int tentative,
                     Instant debut, Instant fin, Instant prochainEssai, Integer code, String instance, String motif,
                     Long retardMs, Long agentId, boolean force, boolean sauteParOperateur, String details, String sortie,
                     String lancementId, Instant remisLe, Instant recuLe, Instant finEnregistree, Instant programmeLe) {

    static RunVue de(long productionId, ProductionLue.RunLu lu) {
        Map<String, String> h = lu.champs();
        return new RunVue(lu.id(), productionId, Champs.longue(h, "etape", 0), Champs.longue(h, "job", 0),
                JobType.valueOf(h.get("type")), RunStatus.valueOf(h.get("statut")), (int) Champs.longue(h, "tentative", 0),
                Champs.instant(h.get("debut")), Champs.instant(h.get("fin")), Champs.instant(h.get("prochainEssai")),
                Champs.entier(h.get("code")), Champs.texte(h.get("instance")), Champs.texte(h.get("motif")),
                Champs.longueOuNull(h.get("retardMs")), Champs.longueOuNull(h.get("agent")),
                Champs.booleen(h.get("force")), Champs.booleen(h.containsKey("saute") ? h.get("saute") : h.get("sauteParOperateur")),
                Champs.texte(h.get("details")), Champs.texte(h.get("sortie")), Champs.texte(h.get("lancementId")),
                Champs.instant(h.get("remisLe")), Champs.instant(h.get("recuLe")), Champs.instant(h.get("finEnregistree")),
                Champs.instant(h.get("programmeLe")));
    }

    /** Durée en millisecondes (nulle sans début ou sans fin), comme {@code ended_at - started_at} côté SQL. */
    public Long dureeMs() {
        return debut != null && fin != null ? java.time.Duration.between(debut, fin).toMillis() : null;
    }

    RunVue avecType(JobType t) {
        return new RunVue(id, productionId, etapeId, jobId, t, statut, tentative, debut, fin, prochainEssai, code, instance, motif,
                retardMs, agentId, force, sauteParOperateur, details, sortie, lancementId, remisLe, recuLe, finEnregistree, programmeLe);
    }
}
