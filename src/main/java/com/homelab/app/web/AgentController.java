package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.agent.AgentService;
import com.homelab.app.agent.AgentService.AgentCree;
import com.homelab.app.agent.EtatAgent;
import com.homelab.app.agent.MajEtat;
import com.homelab.app.agent.PaquetAgentService;
import com.homelab.app.agent.SupervisionAgents;
import com.homelab.app.domain.Agent;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.repository.RunRepository;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.data.domain.PageRequest;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Déclaration et supervision des agents d'exécution distants. Les réponses sont des vues dédiées : l'entité
 * {@link Agent} (qui porte l'empreinte du jeton) n'est jamais sérialisée, et le jeton en clair n'est rendu que par la
 * création et la régénération (réponses {@code no-store}).
 */
@Tag(name = "Agents", description = "Agents d'exécution distants : déclaration, jeton, suspension, paquets, mises à jour")
@RestController
@RequestMapping("/api/v1/agents")
public class AgentController {

    /** Runs AGENT du magasin (mode redis seulement) : ajoutés aux compteurs de la table run. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.execution.moteur.GardeAgentsRedis redis;

    private long enCoursRedis(Long id) {
        return redis == null ? 0 : redis.enCours(id);
    }

    private long enAttenteRedis(Long id) {
        return redis == null ? 0 : redis.enAttente(id);
    }

    /** Nombre de runs terminés rendus dans le détail d'un agent. */
    static final int RUNS_RECENTS = 20;
    private static final List<RunStatus> TERMINES = List.of(RunStatus.DONE_OK, RunStatus.DONE_KO, RunStatus.ABORTED);

    public record AgentRequest(@NotBlank @Size(max = 64) String nom, @Size(max = 255) String description,
                               Integer runsMax) {
    }

    /** Le nom d'un agent ne change pas ; {@code runsMax} absent = inchangé, {@code description} absente = effacée. */
    public record ModificationRequest(@Size(max = 255) String description, Integer runsMax) {
    }

    public record AgentView(Long id, String nom, String description, EtatAgent etat, boolean suspendu,
                            boolean enLigne, String version, Integer protocole, String hote, String os, String java,
                            Instant dernierContact, Instant connecteDepuis, long runsEnCours, int runsMax,
                            long runsEnAttente, boolean superviseurPresent, String superviseurVersion,
                            Boolean serviceActif, MajEtat majEtat, String majMessage, String versionCible,
                            boolean actifSouhaite, boolean desinstallationDemandee, boolean desinstalle,
                            String versionDisponible, String superviseurVersionCible, MajEtat superviseurMajEtat,
                            String superviseurMajMessage, String superviseurVersionDisponible,
                            boolean agentCapableMajSuperviseur, Instant connexionConcurrenteRefuseeLe,
                            String connexionConcurrenteRefuseeHote, boolean connexionConcurrenteRecente,
                            java.time.Instant vidangeDepuis, boolean enVidange,
                            com.homelab.app.scheduler.UtilisationsService.Resume utilisePar) {
    }

    /** Un refus de connexion concurrente est « récent » pendant 15 minutes (3 nouvelles tentatives à 5 minutes). */
    static final int REFUS_RECENT_SECONDES = 900;

    /** Projection de la liste pour qui n'a que {@code JOB:WRITE} : de quoi choisir un agent, rien de plus. */
    public record AgentChoix(Long id, String nom, EtatAgent etat, boolean suspendu) {
    }

    /** Réponse de création et de régénération : le jeton en clair ne sera plus jamais rendu. */
    public record AgentCreeView(AgentView agent, String jeton) {
        @Override
        public String toString() {
            return "AgentCreeView{agent=" + agent + ", jeton=***}";
        }
    }

    /** Run vu depuis un agent (liens vers la production) ; ni sortie, ni détails, ni variables. */
    public record RunAgentView(Long id, Long productionId, Long chaineId, String chaine, Long jobId, String job,
                               RunStatus status, Instant remisLe, Instant startedAt, Instant endedAt,
                               Integer exitCode) {
        static RunAgentView de(Run r) {
            return new RunAgentView(r.getId(), r.getProduction().getId(), r.getProduction().getChain().getId(),
                    r.getProduction().getChain().getName(), r.getJob().getId(), r.getJob().getName(), r.getStatus(),
                    r.getRemisLe(), r.getStartedAt(), r.getEndedAt(), r.getExitCode());
        }
    }

    /** Détail : la vue, les runs RUNNING puis PENDING, et les {@value #RUNS_RECENTS} derniers runs terminés. */
    public record AgentDetail(AgentView agent, List<RunAgentView> runsActifs, List<RunAgentView> runsRecents) {
    }

    private final AgentRepository repository;
    private final RunRepository runRepository;
    private final AgentService service;
    private final AppAuth auth;
    private final SupervisionAgents supervision;
    private final PaquetAgentService paquets;
    private final ClockService horloge;
    private final com.homelab.app.scheduler.UtilisationsService utilisations;

    public AgentController(AgentRepository repository, RunRepository runRepository, AgentService service,
                           AppAuth auth, SupervisionAgents supervision, PaquetAgentService paquets,
                           ClockService horloge, com.homelab.app.scheduler.UtilisationsService utilisations) {
        this.utilisations = utilisations;
        this.horloge = horloge;
        this.supervision = supervision;
        this.paquets = paquets;
        this.repository = repository;
        this.runRepository = runRepository;
        this.service = service;
        this.auth = auth;
    }

    @GetMapping
    @Transactional(readOnly = true)
    public List<?> liste() {
        if (!auth.possedeGlobal(TypeDroit.AGENT, ActionDroit.READ)) {
            // formulaire de job (JOB:WRITE seul) : nom et état uniquement, ni hôte, ni système, ni compteurs
            assertChoixAgent();
            return repository.findAll().stream()
                    .sorted(java.util.Comparator.comparing(Agent::getNom, String.CASE_INSENSITIVE_ORDER))
                    .map(a -> new AgentChoix(a.getId(), a.getNom(), service.etat(a, service.plusHauteVersion(),
                            runRepository.compterRunningDeLAgent(a.getId()) + enCoursRedis(a.getId())), a.isSuspendu()))
                    .toList();
        }
        String plusHaute = service.plusHauteVersion();
        String disponible = versionPaquetRecente();
        Map<Long, Long> enCours = compter(runRepository.compterRunningParAgent());
        Map<Long, Long> enAttente = compter(runRepository.compterPendingParAgent());
        var resumes = utilisations.resumes(com.homelab.app.scheduler.UtilisationsService.Type.AGENT, applicationsLisibles());
        return repository.findAll().stream()
                .sorted(java.util.Comparator.comparing(Agent::getNom, String.CASE_INSENSITIVE_ORDER))
                .map(a -> vue(a, plusHaute, disponible, enCours.getOrDefault(a.getId(), 0L) + enCoursRedis(a.getId()),
                        enAttente.getOrDefault(a.getId(), 0L) + enAttenteRedis(a.getId()),
                        resumes.getOrDefault(a.getId(), com.homelab.app.scheduler.UtilisationsService.Resume.VIDE)))
                .toList();
    }

    @GetMapping("/{id}")
    @Transactional(readOnly = true)
    public AgentDetail detail(@PathVariable Long id) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.READ);
        Agent a = trouver(id);
        List<RunAgentView> actifs = runRepository.actifsDeLAgent(id).stream().map(RunAgentView::de).toList();
        List<RunAgentView> recents = runRepository.terminesDeLAgent(id, TERMINES, PageRequest.of(0, RUNS_RECENTS))
                .stream().map(RunAgentView::de).toList();
        return new AgentDetail(vue(a), actifs, recents);
    }

    @PostMapping
    public ResponseEntity<AgentCreeView> creer(@Valid @RequestBody AgentRequest req,
                                               @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.WRITE);
        AgentCree cree = service.creer(req.nom(), req.description(), req.runsMax(), OperatorIdentity.resolve(who));
        return ResponseEntity.status(HttpStatus.CREATED).cacheControl(CacheControl.noStore())
                .body(new AgentCreeView(vue(cree.agent()), cree.jeton()));
    }

    @PutMapping("/{id}")
    public AgentView modifier(@PathVariable Long id, @Valid @RequestBody ModificationRequest req,
                              @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.WRITE);
        return vue(service.modifier(id, req.description(), req.runsMax(), OperatorIdentity.resolve(who)));
    }

    @PostMapping("/{id}/suspendre")
    public AgentView suspendre(@PathVariable Long id,
                               @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.WRITE);
        return vue(service.suspendre(id, OperatorIdentity.resolve(who)));
    }

    @PostMapping("/{id}/reprendre")
    public AgentView reprendre(@PathVariable Long id,
                               @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.WRITE);
        return vue(service.reprendre(id, OperatorIdentity.resolve(who)));
    }

    /** Régénère le jeton : l'ancien est refusé et la session ouverte est fermée. Le nouveau n'est rendu qu'ici. */
    @PostMapping("/{id}/jeton")
    public ResponseEntity<AgentCreeView> regenerer(@PathVariable Long id,
                                                   @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.WRITE);
        AgentCree cree = service.regenererJeton(id, OperatorIdentity.resolve(who));
        return ResponseEntity.ok().cacheControl(CacheControl.noStore())
                .body(new AgentCreeView(vue(cree.agent()), cree.jeton()));
    }

    @DeleteMapping("/{id}")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    public void supprimer(@PathVariable Long id, @RequestHeader(value = "X-Operator", required = false) String who) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.WRITE);
        service.supprimer(id, OperatorIdentity.resolve(who));
    }

    /**
     * La liste (nom, état) sert aussi au formulaire de job : lisible avec {@code GLOBAL:AGENT:READ} ou avec le
     * droit d'écrire des jobs sur au moins une application.
     */
    private void assertChoixAgent() {
        if (auth.applicationsAvec(TypeDroit.JOB, ActionDroit.WRITE).isEmpty()) {
            throw new org.springframework.security.access.AccessDeniedException("Droit manquant : GLOBAL:AGENT:READ");
        }
    }

    /** Vue d'un agent isolé : compteurs lus pour lui seul. */
    private AgentView vue(Agent a) {
        return vue(a, service.plusHauteVersion(), versionPaquetRecente(), runRepository.compterRunningDeLAgent(a.getId()) + enCoursRedis(a.getId()),
                runRepository.compterPendingDeLAgent(a.getId()) + enAttenteRedis(a.getId()),
                utilisations.resume(com.homelab.app.scheduler.UtilisationsService.Type.AGENT, a.getId(), applicationsLisibles()));
    }

    /** Qui utilise cet agent (jobs AGENT) : environnements, applications, jobs (#282). */
    @GetMapping("/{id}/utilisations")
    @Transactional(readOnly = true)
    public List<com.homelab.app.scheduler.UtilisationsService.ArbreEnv> utilisations(@PathVariable Long id) {
        auth.assertDroitGlobal(TypeDroit.AGENT, ActionDroit.READ);
        trouver(id);
        return utilisations.arbre(com.homelab.app.scheduler.UtilisationsService.Type.AGENT, id, applicationsLisibles());
    }

    /** Applications dont l'appelant peut lire la chaîne : les seuls liens comptés et détaillés. */
    private java.util.function.BiPredicate<Long, String> applicationsLisibles() {
        AppAuth.Acces chaines = auth.acces(TypeDroit.CHAINE, ActionDroit.READ);
        return (chaine, code) -> chaines.permet(chaine, code);
    }

    private String versionPaquetRecente() {
        return paquets.plusRecente().map(PaquetAgentService.PaquetVue::version).orElse(null);
    }

    private AgentView vue(Agent a, String plusHauteVersion, String paquetRecent, long runsEnCours,
                          long runsEnAttente, com.homelab.app.scheduler.UtilisationsService.Resume utilisePar) {
        String disponible = paquetRecent != null
                && (a.getVersion() == null || AgentService.comparerVersions(a.getVersion(), paquetRecent) < 0)
                ? paquetRecent : null;
        String disponibleSup = paquetRecent != null && (a.getSuperviseurVersion() == null
                || AgentService.comparerVersions(a.getSuperviseurVersion(), paquetRecent) < 0) ? paquetRecent : null;
        return new AgentView(a.getId(), a.getNom(), a.getDescription(), service.etat(a, plusHauteVersion, runsEnCours),
                a.isSuspendu(), service.enLigne(a), a.getVersion(), a.getProtocole(), a.getHote(), a.getOs(),
                a.getJava(), a.getDernierContact(), a.getConnecteDepuis(), runsEnCours, a.getRunsMax(), runsEnAttente,
                supervision.superviseurPresent(a), a.getSuperviseurVersion(), a.getSuperviseurServiceActif(),
                a.getMajEtat(), a.getMajMessage(), a.getVersionCible(), a.isActifSouhaite(),
                a.isDesinstallationDemandee(), a.isDesinstalle(), disponible, a.getSuperviseurVersionCible(),
                a.getSuperviseurMajEtat(), a.getSuperviseurMajMessage(), disponibleSup,
                a.aCapacite("MAJ_SUPERVISEUR"), a.getConnexionRefuseeLe(), a.getConnexionRefuseeHote(),
                a.getConnexionRefuseeLe() != null
                        && !a.getConnexionRefuseeLe().isBefore(horloge.now().minusSeconds(REFUS_RECENT_SECONDES)),
                a.getVidangeDepuis(), a.getVidangeDepuis() != null && runsEnCours > 0, utilisePar);
    }

    private static Map<Long, Long> compter(List<Object[]> lignes) {
        Map<Long, Long> par = new HashMap<>();
        for (Object[] l : lignes) {
            par.put((Long) l[0], (Long) l[1]);
        }
        return par;
    }

    private Agent trouver(Long id) {
        return repository.findById(id).orElseThrow(() -> new ResourceNotFoundException("Agent introuvable : " + id));
    }
}
