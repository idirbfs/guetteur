package com.homelab.app.web;

import com.homelab.app.domain.Production;
import com.homelab.app.domain.Run;
import com.homelab.app.scheduler.OperatorService;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/** Actions opérateur sur runs / productions (journalisées dans l'audit). */
@RestController
@RequestMapping("/api")
public class OperatorController {

    private final OperatorService operatorService;

    public OperatorController(OperatorService operatorService) {
        this.operatorService = operatorService;
    }

    @PostMapping("/runs/{id}/rerun")
    public Run rerunRun(@PathVariable Long id,
                        @RequestHeader(value = "X-Operator", required = false) String who) {
        return operatorService.rerunRun(id, op(who));
    }

    @PostMapping("/runs/{id}/hold")
    public Run holdRun(@PathVariable Long id,
                       @RequestHeader(value = "X-Operator", required = false) String who) {
        return operatorService.holdRun(id, op(who));
    }

    @PostMapping("/runs/{id}/release")
    public Run releaseRun(@PathVariable Long id,
                          @RequestHeader(value = "X-Operator", required = false) String who) {
        return operatorService.releaseRun(id, op(who));
    }

    @PostMapping("/runs/{id}/abort")
    public Run abortRun(@PathVariable Long id,
                        @RequestHeader(value = "X-Operator", required = false) String who) {
        return operatorService.abortRun(id, op(who));
    }

    @PostMapping("/productions/{id}/rerun")
    public Production rerunProduction(@PathVariable Long id,
                                      @RequestHeader(value = "X-Operator", required = false) String who) {
        return operatorService.rerunProduction(id, op(who));
    }

    @PostMapping("/productions/{id}/abort")
    public Production abortProduction(@PathVariable Long id,
                                      @RequestHeader(value = "X-Operator", required = false) String who) {
        return operatorService.abortProduction(id, op(who));
    }

    private static String op(String who) {
        return who == null || who.isBlank() ? "console" : who;
    }
}
