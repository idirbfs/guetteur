package com.homelab.app.web;

import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.Run;
import com.homelab.app.scheduler.OperatorService;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.repository.ProductionRepository;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Actions opérateur sur runs / productions (journalisées dans l'audit). */
@RestController
@RequestMapping({"/api/v1", "/api"})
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

    /** L'application visée est résolue depuis la production du run. */
    private void assertOperateRun(Long runId) {
        runRepository.findById(runId).ifPresentOrElse(
                run -> auth.assertDroit(run.getProduction().getChain().getApplication(), TypeDroit.PRODUCTION, ActionDroit.EXECUTE),
                () -> { throw new ResourceNotFoundException("Run introuvable : " + runId); });
    }

    private void assertOperateProduction(Long productionId) {
        productionRepository.findById(productionId).ifPresentOrElse(
                p -> auth.assertDroit(p.getChain().getApplication(), TypeDroit.PRODUCTION, ActionDroit.EXECUTE),
                () -> { throw new ResourceNotFoundException("Production introuvable : " + productionId); });
    }

    @PostMapping("/runs/{id}/rerun")
    public Run rerunRun(@PathVariable Long id,
                        @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateRun(id);
        return operatorService.rerunRun(id, OperatorIdentity.resolve(who));
    }

    @PostMapping("/runs/{id}/hold")
    public Run holdRun(@PathVariable Long id,
                       @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateRun(id);
        return operatorService.holdRun(id, OperatorIdentity.resolve(who));
    }

    @PostMapping("/runs/{id}/release")
    public Run releaseRun(@PathVariable Long id,
                          @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateRun(id);
        return operatorService.releaseRun(id, OperatorIdentity.resolve(who));
    }

    @PostMapping("/runs/{id}/abort")
    public Run abortRun(@PathVariable Long id,
                        @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateRun(id);
        return operatorService.abortRun(id, OperatorIdentity.resolve(who));
    }

    /** Force OK un run DONE_KO / ABORTED (409 sinon). */
    @PostMapping("/runs/{id}/force-ok")
    public Run forceOkRun(@PathVariable Long id,
                          @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateRun(id);
        return operatorService.forceOk(id, OperatorIdentity.resolve(who));
    }

    @PostMapping("/productions/{id}/rerun")
    public Production rerunProduction(@PathVariable Long id,
                                      @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateProduction(id);
        return operatorService.rerunProduction(id, OperatorIdentity.resolve(who));
    }

    /** Reprise à partir des runs en échec (409 si un run tourne ou si rien n'a échoué). */
    @PostMapping("/productions/{id}/resume")
    public Production resumeProduction(@PathVariable Long id,
                                       @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateProduction(id);
        return operatorService.resumeProduction(id, OperatorIdentity.resolve(who));
    }

    @PostMapping("/productions/{id}/abort")
    public Production abortProduction(@PathVariable Long id,
                                      @RequestHeader(value = "X-Operator", required = false) String who) {
        assertOperateProduction(id);
        return operatorService.abortProduction(id, OperatorIdentity.resolve(who));
    }
}
