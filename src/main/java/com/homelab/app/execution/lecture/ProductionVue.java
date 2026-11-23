package com.homelab.app.execution.lecture;

import com.homelab.app.domain.ProductionStatus;
import com.homelab.app.execution.ProductionLue;

import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

/**
 * Production du magasin vue par les écrans, avec la chaîne et l'environnement lus dans la configuration
 * ({@code chaine}, {@code environnementCode} et {@code environnementId} valent {@code null} si la chaîne n'existe plus).
 */
public record ProductionVue(long id, long chaineId, String chaine, Long environnementId, String environnementCode,
                            LocalDate date, int occurrence, ProductionStatus statut, Instant debut, Instant fin,
                            boolean enErreur, String messageErreur, Long parentRunId, Instant prevueLe,
                            List<RunVue> runs) {

    static ProductionVue de(ProductionLue lue, NomsDeConfiguration.InfoChaine chaine) {
        Map<String, String> h = lue.champs();
        return new ProductionVue(lue.id(), Long.parseLong(h.get("chaine")), chaine == null ? null : chaine.nom(),
                chaine == null ? null : chaine.environnementId(), chaine == null ? null : chaine.environnementCode(),
                LocalDate.parse(h.get("date")), (int) Champs.longue(h, "occurrence", 0), ProductionStatus.valueOf(h.get("statut")),
                Champs.instant(h.get("debut")), Champs.instant(h.get("fin")), Champs.booleen(h.get("enErreur")),
                Champs.texte(h.get("messageErreur")), Champs.longueOuNull(h.get("parentRun")),
                Champs.instant(h.get("prevueLe")), lue.runs().stream().map(r -> RunVue.de(lue.id(), r)).toList());
    }

    /** Copie dont les runs portent le type courant de leur job (un job disparu garde le type figé). */
    ProductionVue avecTypes(Map<Long, String> types) {
        List<RunVue> r = runs.stream().map(x -> types.containsKey(x.jobId()) ? x.avecType(com.homelab.app.domain.JobType.valueOf(types.get(x.jobId()))) : x).toList();
        return new ProductionVue(id, chaineId, chaine, environnementId, environnementCode, date, occurrence, statut, debut, fin,
                enErreur, messageErreur, parentRunId, prevueLe, r);
    }
}
