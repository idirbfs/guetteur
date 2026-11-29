package com.homelab.app.web;

import com.homelab.app.domain.Chain;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.EcheancesService;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import io.swagger.v3.oas.annotations.tags.Tag;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.time.LocalDate;
import java.util.List;

/** Échéances des applications (#268) : définition par application, état du jour pour l'écran Exploitation. */
@Tag(name = "Échéances", description = "Échéances des applications : heure limite de fin ou durée maximale d'une occurrence, état du jour")
@RestController
@RequestMapping("/api/v1")
public class EcheancesController {

    private final EcheancesService service;
    private final ChainRepository chaines;
    private final AppAuth auth;
    private final ClockService clock;

    public EcheancesController(EcheancesService service, ChainRepository chaines, AppAuth auth, ClockService clock) {
        this.service = service;
        this.chaines = chaines;
        this.auth = auth;
        this.clock = clock;
    }

    private Chain chaine(long id) {
        return chaines.findById(id).orElseThrow(() -> new ResourceNotFoundException("Application introuvable : " + id));
    }

    /** Échéances définies sur l'application ; droit CHAINE:READ. */
    @GetMapping("/chains/{chainId}/echeances")
    public List<EcheancesService.Definition> definitions(@PathVariable long chainId) {
        auth.assertDroit(chaine(chainId), TypeDroit.CHAINE, ActionDroit.READ);
        return service.definitions(chainId);
    }

    /** Remplace les échéances de l'application (liste complète voulue) ; droit CHAINE:WRITE, audit UPDATE_ECHEANCES. */
    @PutMapping("/chains/{chainId}/echeances")
    public List<EcheancesService.Definition> remplacer(@PathVariable long chainId,
                                                       @RequestBody List<EcheancesService.Definition> echeances,
                                                       @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroit(chaine(chainId), TypeDroit.CHAINE, ActionDroit.WRITE);
        return service.remplacer(chainId, echeances, auth.identite(who));
    }

    /** État des échéances du jour (date du jour par défaut), menacées d'abord ; droit PRODUCTION:READ par application. */
    @GetMapping("/exploitation/echeances")
    public EcheancesService.Reponse etats(
            @RequestParam(name = "date", required = false) @DateTimeFormat(iso = DateTimeFormat.ISO.DATE) LocalDate date,
            @RequestParam(required = false) Long environmentId) {
        AppAuth.Acces lecture = auth.acces(TypeDroit.PRODUCTION, ActionDroit.READ);
        return service.etats(date != null ? date : clock.today(), environmentId, lecture::permet);
    }
}
