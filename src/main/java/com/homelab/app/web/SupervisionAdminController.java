package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.agent.MajEtat;
import com.homelab.app.agent.SupervisionAgents;
import com.homelab.app.agent.SupervisionSuperviseur;
import com.homelab.app.domain.Agent;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;

/** Demandes de l'administrateur : mise à jour, désactivation, réactivation, désinstallation d'un agent. */
@Tag(name = "Agents", description = "Agents d'exécution distants : déclaration, jeton, suspension, paquets, mises à jour")
@RestController
@RequestMapping("/api/v1/agents")
public class SupervisionAdminController {

    public record MiseAJourRequest(@NotBlank String version) {
    }

    public record MiseAJourMultipleRequest(@NotEmpty List<Long> ids, @NotBlank String version) {
    }

    /** {@code vidange} : attendre la fin des runs en cours au lieu d'un 409 (l'agent est suspendu entre-temps). */
    public record ForcerRequest(Boolean forcer, Boolean supprimerDonnees, Boolean vidange) {
    }

    public record ResultatMiseAJour(Long id, boolean ok, String motif) {
    }

    /** État de supervision rendu : jamais de jeton ni d'empreinte. */
    public record DemandeView(Long id, String versionCible, MajEtat majEtat, long majOrdreId, boolean actifSouhaite,
                              boolean desinstallationDemandee, boolean supprimerDonnees, boolean desinstalle,
                              boolean suspendu, java.time.Instant vidangeDepuis) {
        static DemandeView de(Agent a) {
            return new DemandeView(a.getId(), a.getVersionCible(), a.getMajEtat(), a.getMajOrdreId(),
                    a.isActifSouhaite(), a.isDesinstallationDemandee(), a.isSupprimerDonnees(), a.isDesinstalle(), a.isSuspendu(),
                    a.getVidangeDepuis());
        }
    }

    /** État de la cible SUPERVISEUR rendu : jamais de jeton ni d'empreinte. */
    public record DemandeSuperviseurView(Long id, String versionCible, MajEtat majEtat, long majOrdreId,
                                         String majMessage) {
        static DemandeSuperviseurView de(Agent a) {
            return new DemandeSuperviseurView(a.getId(), a.getSuperviseurVersionCible(), a.getSuperviseurMajEtat(),
                    a.getSuperviseurMajOrdreId(), a.getSuperviseurMajMessage());
        }
    }

    private final SupervisionAgents supervision;
    private final SupervisionSuperviseur superviseur;
    private final AppAuth auth;

    public SupervisionAdminController(SupervisionAgents supervision, SupervisionSuperviseur superviseur, AppAuth auth) {
        this.supervision = supervision;
        this.superviseur = superviseur;
        this.auth = auth;
    }

    @PostMapping("/{id}/mise-a-jour")
    public DemandeView miseAJour(@PathVariable Long id, @Valid @RequestBody MiseAJourRequest req,
                                 @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.WRITE);
        return DemandeView.de(supervision.demanderMiseAJour(id, req.version(), OperatorIdentity.resolve(who)));
    }

    @PostMapping("/{id}/mise-a-jour/annuler")
    public DemandeView annuler(@PathVariable Long id,
                               @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.WRITE);
        return DemandeView.de(supervision.annulerMiseAJour(id, OperatorIdentity.resolve(who)));
    }

    /** Échappatoire d'une mise à jour commencée dont le superviseur est absent ou muet depuis plus de 15 minutes. */
    @PostMapping("/{id}/mise-a-jour/abandonner")
    public DemandeView abandonner(@PathVariable Long id,
                                  @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.WRITE);
        return DemandeView.de(supervision.abandonnerMiseAJour(id, OperatorIdentity.resolve(who)));
    }

    /** Un résultat par agent : les agents sans superviseur présent (ou en erreur) sont sautés avec un motif. */
    @PostMapping("/mise-a-jour")
    public List<ResultatMiseAJour> miseAJourMultiple(@Valid @RequestBody MiseAJourMultipleRequest req,
                                                     @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.WRITE);
        String operateur = OperatorIdentity.resolve(who);
        List<ResultatMiseAJour> resultats = new ArrayList<>();
        for (Long id : req.ids()) {
            try {
                supervision.demanderMiseAJour(id, req.version(), operateur);
                resultats.add(new ResultatMiseAJour(id, true, null));
            } catch (ConflictException | ResourceNotFoundException e) {
                resultats.add(new ResultatMiseAJour(id, false, e.getMessage()));
            }
        }
        return resultats;
    }

    // Cible SUPERVISEUR. « /superviseur/mise-a-jour » (littéral) l'emporte sur « /{id}/mise-a-jour » ; les chemins
    // « /{id}/superviseur/... » ont un segment de plus : aucune ambiguïté.
    @PostMapping("/{id}/superviseur/mise-a-jour")
    public DemandeSuperviseurView miseAJourSuperviseur(@PathVariable Long id, @Valid @RequestBody MiseAJourRequest req,
                                                       @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.WRITE);
        return DemandeSuperviseurView.de(superviseur.demanderMiseAJour(id, req.version(), OperatorIdentity.resolve(who)));
    }

    @PostMapping("/{id}/superviseur/mise-a-jour/annuler")
    public DemandeSuperviseurView annulerSuperviseur(@PathVariable Long id,
                                                     @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.WRITE);
        return DemandeSuperviseurView.de(superviseur.annuler(id, OperatorIdentity.resolve(who)));
    }

    @PostMapping("/{id}/superviseur/mise-a-jour/abandonner")
    public DemandeSuperviseurView abandonnerSuperviseur(@PathVariable Long id,
                                                        @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.WRITE);
        return DemandeSuperviseurView.de(superviseur.abandonner(id, OperatorIdentity.resolve(who)));
    }

    /** Un résultat par agent, une transaction par agent ; 404 et 409 deviennent {@code ok=false} + motif. */
    @PostMapping("/superviseur/mise-a-jour")
    public List<ResultatMiseAJour> miseAJourSuperviseurMultiple(@Valid @RequestBody MiseAJourMultipleRequest req,
                                                                @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.WRITE);
        String operateur = OperatorIdentity.resolve(who);
        List<ResultatMiseAJour> resultats = new ArrayList<>();
        for (Long id : req.ids()) {
            try {
                superviseur.demanderMiseAJour(id, req.version(), operateur);
                resultats.add(new ResultatMiseAJour(id, true, null));
            } catch (ConflictException | ResourceNotFoundException e) {
                resultats.add(new ResultatMiseAJour(id, false, e.getMessage()));
            }
        }
        return resultats;
    }

    @PostMapping("/{id}/desactiver")
    public DemandeView desactiver(@PathVariable Long id, @RequestBody(required = false) ForcerRequest req,
                                  @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.WRITE);
        return DemandeView.de(supervision.desactiver(id, forcer(req), vidange(req), OperatorIdentity.resolve(who)));
    }

    @PostMapping("/{id}/activer")
    public DemandeView activer(@PathVariable Long id,
                               @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.WRITE);
        return DemandeView.de(supervision.activer(id, OperatorIdentity.resolve(who)));
    }

    @PostMapping("/{id}/desinstaller")
    public DemandeView desinstaller(@PathVariable Long id, @RequestBody(required = false) ForcerRequest req,
                                    @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.ADMINISTRATION, ActionDroit.WRITE);
        return DemandeView.de(supervision.desinstaller(id, forcer(req), vidange(req),
                req != null && Boolean.TRUE.equals(req.supprimerDonnees()), OperatorIdentity.resolve(who)));
    }

    private static boolean vidange(ForcerRequest req) {
        return req != null && Boolean.TRUE.equals(req.vidange());
    }

    private static boolean forcer(ForcerRequest req) {
        return req != null && Boolean.TRUE.equals(req.forcer());
    }
}
