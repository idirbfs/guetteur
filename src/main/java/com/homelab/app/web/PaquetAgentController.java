package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.agent.PaquetAgentService;
import com.homelab.app.agent.PaquetAgentService.PaquetVue;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.io.IOException;
import java.util.List;

/** Paquets de l'agent : dépôt d'un jar (version lue dans son manifeste) et liste. */
@Tag(name = "Agents", description = "Agents d'exécution distants : déclaration, jeton, suspension, paquets, mises à jour")
@RestController
@RequestMapping("/api/v1/agents/paquets")
public class PaquetAgentController {

    private final PaquetAgentService service;
    private final AppAuth auth;

    public PaquetAgentController(PaquetAgentService service, AppAuth auth) {
        this.service = service;
        this.auth = auth;
    }

    @PostMapping(consumes = "multipart/form-data")
    public ResponseEntity<PaquetVue> deposer(@RequestParam("fichier") MultipartFile fichier,
                                             @RequestHeader(value = "X-Operator", required = false) String who)
            throws IOException {
        auth.assertDroitGlobal(TypeDroit.ADMINISTRATION, ActionDroit.WRITE);
        PaquetAgentService.Depot depot = service.deposerAvecStatut(fichier.getBytes(), OperatorIdentity.resolve(who));
        return ResponseEntity.status(depot.cree() ? HttpStatus.CREATED : HttpStatus.OK).body(depot.paquet());
    }

    @GetMapping
    public List<PaquetVue> lister() {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.READ);
        return service.lister();
    }
}
