package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.Run;
import com.homelab.app.scheduler.OperatorService;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.repository.ProductionRepository;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Actions opérateur sur runs / productions (journalisées dans l'audit). */
@Tag(name = "Opérations", description = "Actions opérateur sur les runs et productions : relance, reprise, arrêt, forcer OK, sauts")
@RestController
@RequestMapping("/api/v1")
public class OperatorController {

    private final OperatorService operatorService;
    private final AppAuth auth;
    private final RunRepository runRepository;
    private final ProductionRepository productionRepository;

    public OperatorController(OperatorService operatorService, AppAuth auth, RunRepository runRepository,
                              ProductionRepository productionRepository) {
        this.operatorService = operatorService;
        this.auth = auth;
        this.runRepository = runRepository;
        this.productionRepository = productionRepository;
    }

    /**
     * Corps facultatif d'un geste d'exploitation : motif (≤ 500 caractères, écrit dans l'audit) et statut attendu (le geste
     * n'a d'effet que si le run, ou la production pour une reprise, est encore dans ce statut ; sinon 409 ETAT_CHANGE).
     */
    public record GesteDemande(String motif, String statutAttendu) {
    }

    static final int MOTIF_MAX = 500;

    /** Valide le corps ; {@code motifObligatoire} : 400 MOTIF_OBLIGATOIRE sans motif. */
    private static com.homelab.app.scheduler.Geste geste(GesteDemande d, String who, String nomGeste, boolean motifObligatoire,
                                                         Class<? extends Enum<?>> statuts) {
        String motif = d == null || d.motif() == null || d.motif().isBlank() ? null : d.motif().strip();
        if (motif == null && motifObligatoire) {
            throw RequeteInvalide.motifObligatoire(nomGeste);
        }
        if (motif != null && motif.length() > MOTIF_MAX) {
            throw new RequeteInvalide("Motif trop long (" + MOTIF_MAX + " caractères au plus)");
        }
        String attendu = d == null || d.statutAttendu() == null || d.statutAttendu().isBlank() ? null : d.statutAttendu();
        if (attendu != null && java.util.Arrays.stream(statuts.getEnumConstants()).noneMatch(e -> e.name().equals(attendu))) {
            throw new RequeteInvalide("Statut attendu inconnu : " + attendu);
        }
        return new com.homelab.app.scheduler.Geste(OperatorIdentity.resolve(who), motif, attendu);
    }

    /** Un refus 409 d'un geste porte sur l'état du run ou de la production : code ETAT_CHANGE (le front relit). */
    private static <T> T etat(java.util.function.Supplier<T> action) {
        try {
            return action.get();
        } catch (ConflictException e) {
            throw e.getCode() != null ? e : ConflictException.etatChange(e.getMessage());
        }
    }

    private static com.homelab.app.scheduler.Geste gesteRun(GesteDemande d, String who, String nom, boolean motifObligatoire) {
        return geste(d, who, nom, motifObligatoire, com.homelab.app.domain.RunStatus.class);
    }

    /** L'application visée est résolue depuis la production du run (magasin d'exécution ou base). */
    private void assertOperateRun(Long runId) {
        auth.assertDroit(operatorService.chaineDuRun(runId), TypeDroit.PRODUCTION, ActionDroit.EXECUTE);
    }

    private void assertOperateProduction(Long productionId) {
        auth.assertDroit(operatorService.chaineDeLaProduction(productionId), TypeDroit.PRODUCTION, ActionDroit.EXECUTE);
    }

    @PostMapping("/runs/{id}/rerun")
    public Run rerunRun(@PathVariable Long id, @RequestBody(required = false) GesteDemande demande,
                        @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateRun(id);
        var geste = gesteRun(demande, who, "la relance", false);
        return etat(() -> operatorService.rerunRun(id, geste));
    }

    @PostMapping("/runs/{id}/hold")
    public Run holdRun(@PathVariable Long id, @RequestBody(required = false) GesteDemande demande,
                       @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateRun(id);
        var geste = gesteRun(demande, who, "le maintien", false);
        return etat(() -> operatorService.holdRun(id, geste));
    }

    @PostMapping("/runs/{id}/release")
    public Run releaseRun(@PathVariable Long id, @RequestBody(required = false) GesteDemande demande,
                          @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateRun(id);
        var geste = gesteRun(demande, who, "la libération", false);
        return etat(() -> operatorService.releaseRun(id, geste));
    }

    @PostMapping("/runs/{id}/abort")
    public Run abortRun(@PathVariable Long id, @RequestBody(required = false) GesteDemande demande,
                        @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateRun(id);
        var geste = gesteRun(demande, who, "l'arrêt", false);
        return etat(() -> operatorService.abortRun(id, geste));
    }

    /** Lance un run WAITING sans attendre ses prérequis (#265) ; motif obligatoire. */
    @PostMapping("/runs/{id}/start-now")
    public Run lancerMaintenant(@PathVariable Long id, @RequestBody(required = false) GesteDemande demande,
                                @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateRun(id);
        var geste = gesteRun(demande, who, "lancer sans attendre", true);
        return etat(() -> operatorService.lancerMaintenant(id, geste));
    }

    /** Force OK un run DONE_KO / ABORTED (409 sinon). */
    @PostMapping("/runs/{id}/force-ok")
    public Run forceOkRun(@PathVariable Long id, @RequestBody(required = false) GesteDemande demande,
                          @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateRun(id);
        var geste = gesteRun(demande, who, "forcer à OK", true);
        return etat(() -> operatorService.forceOk(id, geste));
    }

    public record StatutDemande(String statut) {}

    /** Modifie directement le statut d'un run (DONE_OK, DONE_KO, RUNNING, WAITING ; 400 sinon). */
    @PostMapping("/runs/{id}/statut")
    public Run definirStatut(@PathVariable Long id, @RequestBody(required = false) StatutDemande demande,
                             @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateRun(id);
        com.homelab.app.domain.RunStatus cible;
        try {
            cible = demande == null || demande.statut() == null
                    ? null : com.homelab.app.domain.RunStatus.valueOf(demande.statut());
        } catch (IllegalArgumentException e) {
            cible = null;
        }
        if (cible == null) {
            throw new RequeteInvalide("statut obligatoire : DONE_OK, DONE_KO, RUNNING ou WAITING");
        }
        return operatorService.definirStatut(id, cible, OperatorIdentity.resolve(who));
    }

    /** Saute un run WAITING / PENDING / HELD (409 sinon) : compté comme terminé pour la suite. */
    @PostMapping("/runs/{id}/skip")
    public Run skipRun(@PathVariable Long id, @RequestBody(required = false) GesteDemande demande,
                       @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateRun(id);
        var geste = gesteRun(demande, who, "sauter", true);
        return etat(() -> operatorService.skipRun(id, geste));
    }

    public record SautPrevuDemande(java.time.LocalDate dateProduction) {}

    private void assertOperateEtape(Long stepId) {
        auth.assertDroit(operatorService.findStep(stepId).getChain(), TypeDroit.PRODUCTION, ActionDroit.EXECUTE);
    }

    /** Prévoit le saut d'une étape pour une date de production à venir. */
    @PostMapping("/chain-steps/{stepId}/planned-skips")
    public com.homelab.app.domain.SautEtapePrevu prevoirSaut(@PathVariable Long stepId,
            @RequestBody SautPrevuDemande demande,
            @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateEtape(stepId);
        if (demande == null || demande.dateProduction() == null) {
            throw new RequeteInvalide("dateProduction obligatoire");
        }
        return operatorService.prevoirSaut(stepId, demande.dateProduction(), OperatorIdentity.resolve(who));
    }

    @GetMapping("/chain-steps/{stepId}/planned-skips")
    public java.util.List<com.homelab.app.domain.SautEtapePrevu> sautsPrevus(@PathVariable Long stepId) {
        assertOperateEtape(stepId);
        return operatorService.sautsPrevus(stepId);
    }

    @DeleteMapping("/chain-steps/{stepId}/planned-skips/{date}")
    public org.springframework.http.ResponseEntity<Void> annulerSautPrevu(@PathVariable Long stepId,
            @PathVariable @org.springframework.format.annotation.DateTimeFormat(iso = org.springframework.format.annotation.DateTimeFormat.ISO.DATE) java.time.LocalDate date,
            @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateEtape(stepId);
        operatorService.annulerSautPrevu(stepId, date, OperatorIdentity.resolve(who));
        return org.springframework.http.ResponseEntity.noContent().build();
    }

    @PostMapping("/productions/{id}/rerun")
    public Production rerunProduction(@PathVariable Long id,
                                      @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateProduction(id);
        return operatorService.rerunProduction(id, OperatorIdentity.resolve(who));
    }

    /** Reprise à partir des runs en échec (409 si un run tourne ou si rien n'a échoué). */
    @PostMapping("/productions/{id}/resume")
    public Production resumeProduction(@PathVariable Long id, @RequestBody(required = false) GesteDemande demande,
                                       @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateProduction(id);
        var geste = geste(demande, who, "la reprise", false, com.homelab.app.domain.ProductionStatus.class);
        return etat(() -> operatorService.resumeProduction(id, geste));
    }

    @PostMapping("/productions/{id}/abort")
    public Production abortProduction(@PathVariable Long id,
                                      @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateProduction(id);
        return operatorService.abortProduction(id, OperatorIdentity.resolve(who));
    }
}
