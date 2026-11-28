package com.homelab.app.web;

import io.swagger.v3.oas.annotations.tags.Tag;
import com.homelab.app.domain.Environment;
import com.homelab.app.domain.JobRessource;
import com.homelab.app.domain.Ressource;
import com.homelab.app.domain.RessourceJeton;
import com.homelab.app.domain.RessourceType;
import com.homelab.app.domain.Run;
import com.homelab.app.domain.RunStatus;
import com.homelab.app.repository.EnvironmentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.JobRessourceRepository;
import com.homelab.app.repository.RessourceJetonRepository;
import com.homelab.app.repository.RessourceRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.MetriquesRessources;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.TypeDroit;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;

/**
 * Ressources partagées (mutex / quotas) d'un environnement, avec leur occupation courante. Les jetons ne s'écrivent
 * jamais ici : seul le moteur les acquiert et les libère. Aucune valeur sensible : l'audit porte noms et nombres.
 */
@Tag(name = "Ressources", description = "Ressources MUTEX et QUOTA")
@RestController
@RequestMapping("/api/v1/ressources")
public class RessourceController {

    private static final int NOM_MAX = 128;

    public record RessourceRequest(@NotNull Long environmentId, @NotBlank String name, @NotNull RessourceType type,
                                   Integer capacite, Integer ttlSecondes) {
    }

    public record RessourceView(Long id, Long environmentId, String environmentCode, String name, RessourceType type,
                                int capacite, int ttlSecondes, long utilise, long enAttente, List<Detenteur> detenteurs,
                                List<Attente> attentes) {
    }

    /** Run qui détient des jetons. */
    public record Detenteur(Long runId, Long productionId, String chaine, String job, RunStatus statut, int quantite,
                            Instant acquisLe) {
    }

    /** Run PENDING qui attend cette ressource. */
    public record Attente(Long runId, Long productionId, String chaine, String job, String motif) {
    }

    /** Ressource consommée par un job, avec son nom (lecture par l'éditeur). */
    public record RessourceDeJob(Long ressourceId, String name, RessourceType type, int quantite) {
    }

    private final RessourceRepository repository;
    private final EnvironmentRepository environments;
    private final JobRessourceRepository liens;
    private final RessourceJetonRepository jetons;
    private final RunRepository runs;
    private final JobRepository jobs;
    private final AppAuth auth;
    private final AuditService audit;
    private final MetriquesRessources metriques;

    public RessourceController(RessourceRepository repository, EnvironmentRepository environments,
                               JobRessourceRepository liens, RessourceJetonRepository jetons, RunRepository runs,
                               JobRepository jobs, AppAuth auth, AuditService audit, MetriquesRessources metriques) {
        this.repository = repository;
        this.environments = environments;
        this.liens = liens;
        this.jetons = jetons;
        this.runs = runs;
        this.jobs = jobs;
        this.auth = auth;
        this.audit = audit;
        this.metriques = metriques;
    }

    /** Ressources d'un environnement (lisibles par l'utilisateur), avec occupation et nombre de runs en attente. */
    @GetMapping
    @Transactional(readOnly = true)
    public List<RessourceView> list(@RequestParam Long environmentId) {
        Environment env = environment(environmentId);
        AppAuth.Acces lisibles = auth.acces(TypeDroit.RESSOURCE, ActionDroit.READ);
        if (!lisibles.permet(env)) {
            auth.assertDroit(env, TypeDroit.RESSOURCE, ActionDroit.READ);
        }
        List<Ressource> liste = repository.findByEnvironment_IdOrderByName(environmentId);
        Map<Long, Long> utilisations = new HashMap<>();
        for (Object[] l : jetons.utilisations()) {
            utilisations.put((Long) l[0], ((Number) l[1]).longValue());
        }
        List<String> motifs = runs.motifsEnAttente();
        metriques.synchroniser();
        return liste.stream().map(r -> new RessourceView(r.getId(), environmentId, env.getCode(), r.getName(), r.getType(),
                r.getCapacite(), r.getTtlSecondes(), utilisations.getOrDefault(r.getId(), 0L),
                motifs.stream().filter(m -> m.startsWith(prefixeMotif(r))).count(), null, null)).toList();
    }

    @GetMapping("/{id}")
    @Transactional(readOnly = true)
    public RessourceView get(@PathVariable Long id) {
        Ressource r = find(id);
        auth.assertDroit(r.getEnvironment(), TypeDroit.RESSOURCE, ActionDroit.READ);
        return vueDetaillee(r);
    }

    /** Ressources consommées par des jobs (une requête pour tous les jobs d'une chaîne) : {@code jobId -> [ressource, quantité]}. */
    @GetMapping("/par-jobs")
    @Transactional(readOnly = true)
    public Map<Long, List<RessourceDeJob>> parJobs(@RequestParam List<Long> ids) {
        Map<Long, Ressource> parId = new HashMap<>();
        Map<Long, List<RessourceDeJob>> sortie = new HashMap<>();
        for (JobRessource l : liens.findByJobIdInOrderByJobIdAscRessourceIdAsc(ids)) {
            Ressource r = parId.computeIfAbsent(l.getRessourceId(), k -> repository.findById(k).orElse(null));
            if (r != null) {
                sortie.computeIfAbsent(l.getJobId(), k -> new ArrayList<>())
                        .add(new RessourceDeJob(r.getId(), r.getName(), r.getType(), l.getQuantite()));
            }
        }
        return sortie;
    }

    @PostMapping
    @Transactional
    public RessourceView create(@Valid @RequestBody RessourceRequest req,
                                @RequestHeader(value = "X-Operator", required = false) String who) {
        Environment env = environment(req.environmentId());
        auth.assertDroit(env, TypeDroit.RESSOURCE, ActionDroit.WRITE);
        Parametres p = verifier(req);
        if (repository.existsByEnvironment_IdAndNameIgnoreCase(env.getId(), req.name().trim())) {
            throw new ConflictException("Ressource déjà définie dans l'environnement : " + req.name().trim());
        }
        Ressource r = new Ressource();
        r.setEnvironment(env);
        appliquer(r, req, p);
        Ressource saved;
        try {
            saved = repository.saveAndFlush(r);
        } catch (DataIntegrityViolationException e) { // deux créations simultanées du même nom
            throw new ConflictException("Ressource déjà définie dans l'environnement : " + req.name().trim());
        }
        metriques.enregistrer(saved);
        audit.record("CREATE_RESSOURCE", cible(saved.getId()), OperatorIdentity.resolve(who),
                "ressource « " + saved.getName() + " » créée (" + saved.getType() + ", capacité " + saved.getCapacite()
                        + ", environnement " + env.getCode() + ", id " + saved.getId() + ")");
        return vueDetaillee(saved);
    }

    @PutMapping("/{id}")
    @Transactional
    public RessourceView update(@PathVariable Long id, @Valid @RequestBody RessourceRequest req,
                                @RequestHeader(value = "X-Operator", required = false) String who) {
        // verrou de ligne : sérialise les modifications et les acquisitions de jetons (même verrou)
        Ressource r = repository.lockById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Ressource introuvable : " + id));
        auth.assertDroit(r.getEnvironment(), TypeDroit.RESSOURCE, ActionDroit.WRITE);
        if (!r.getEnvironment().getId().equals(req.environmentId())) {
            throw new RequeteInvalide("L'environnement d'une ressource ne peut pas être modifié");
        }
        Parametres p = verifier(req);
        String nom = req.name().trim();
        if (!r.getName().equalsIgnoreCase(nom)
                && repository.existsByEnvironment_IdAndNameIgnoreCase(r.getEnvironment().getId(), nom)) {
            throw new ConflictException("Ressource déjà définie dans l'environnement : " + nom);
        }
        // un job qui demande plus que la nouvelle capacité ne pourrait plus jamais démarrer
        for (JobRessource l : liens.findByRessourceId(id)) {
            if (l.getQuantite() > p.capacite) {
                String job = jobs.findById(l.getJobId()).map(j -> j.getName()).orElse("job " + l.getJobId());
                throw new ConflictException("Capacité " + p.capacite + " insuffisante : le job « " + job + " » consomme "
                        + l.getQuantite() + " jeton(s) de cette ressource");
            }
        }
        String ancienNom = r.getName();
        List<String> champs = new ArrayList<>();
        marquer(champs, "name", r.getName(), nom);
        marquer(champs, "type", r.getType(), req.type());
        marquer(champs, "capacite", r.getCapacite(), p.capacite);
        marquer(champs, "ttlSecondes", r.getTtlSecondes(), p.ttl);
        if (!ancienNom.equals(nom)) {
            metriques.retirer(r); // la jauge porte le nom : ré-enregistrée sous le nouveau
        }
        appliquer(r, req, p);
        Ressource saved = repository.saveAndFlush(r);
        metriques.enregistrer(saved);
        audit.record("UPDATE_RESSOURCE", cible(id), OperatorIdentity.resolve(who),
                "ressource « " + saved.getName() + " » modifiée (champs : "
                        + (champs.isEmpty() ? "aucun" : String.join(", ", champs)) + ")");
        return vueDetaillee(saved);
    }

    @DeleteMapping("/{id}")
    @Transactional
    public void delete(@PathVariable Long id, @RequestHeader(value = "X-Operator", required = false) String who) {
        Ressource r = repository.lockById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Ressource introuvable : " + id));
        auth.assertDroit(r.getEnvironment(), TypeDroit.RESSOURCE, ActionDroit.WRITE);
        List<String> utilisateurs = liens.findByRessourceId(id).stream()
                .map(l -> jobs.findById(l.getJobId()).map(j -> j.getName()).orElse("job " + l.getJobId()))
                .distinct().sorted().toList();
        if (!utilisateurs.isEmpty()) {
            throw new ConflictException("Ressource utilisée par le(s) job(s) : " + String.join(", ", utilisateurs)
                    + " (elle ne peut pas être supprimée)");
        }
        if (jetons.existsByRessourceId(id)) {
            throw new ConflictException("Des jetons de cette ressource sont encore détenus par des runs : réessayer à leur fin");
        }
        String nom = r.getName();
        metriques.retirer(r);
        repository.delete(r);
        audit.record("DELETE_RESSOURCE", cible(id), OperatorIdentity.resolve(who), "ressource « " + nom + " » supprimée");
    }

    // ---- aides ----

    private record Parametres(int capacite, int ttl) {
    }

    /** Capacité du mutex = 1 ; quota : capacité >= 1 obligatoire ; TTL >= 1 s (défaut 3600). */
    private static Parametres verifier(RessourceRequest req) {
        String nom = req.name().trim();
        if (nom.isEmpty() || nom.length() > NOM_MAX) {
            throw new RequeteInvalide("Le nom de la ressource est obligatoire (" + NOM_MAX + " caractères au plus)");
        }
        int capacite;
        if (req.type() == RessourceType.MUTEX) {
            if (req.capacite() != null && req.capacite() != 1) {
                throw new RequeteInvalide("La capacité d'un mutex est 1");
            }
            capacite = 1;
        } else {
            if (req.capacite() == null || req.capacite() < 1) {
                throw new RequeteInvalide("La capacité d'un quota doit être d'au moins 1");
            }
            capacite = req.capacite();
        }
        if (req.ttlSecondes() != null && req.ttlSecondes() < 1) {
            throw new RequeteInvalide("Le TTL d'un jeton doit être d'au moins 1 seconde");
        }
        return new Parametres(capacite, req.ttlSecondes() == null ? 3600 : req.ttlSecondes());
    }

    private static void appliquer(Ressource r, RessourceRequest req, Parametres p) {
        r.setName(req.name().trim());
        r.setType(req.type());
        r.setCapacite(p.capacite);
        r.setTtlSecondes(p.ttl);
    }

    private static void marquer(List<String> champs, String champ, Object avant, Object apres) {
        if (!Objects.equals(avant, apres)) {
            champs.add(champ);
        }
    }

    /** Début du motif posé par le moteur pour cette ressource (voir {@code RessourceService}). */
    static String prefixeMotif(Ressource r) {
        return "en attente de la ressource " + r.getName() + " (";
    }

    private RessourceView vueDetaillee(Ressource r) {
        List<RessourceJeton> pris = jetons.findByRessourceId(r.getId());
        Map<Long, Run> parRun = runs.findAllById(pris.stream().map(RessourceJeton::getRunId).toList()).stream()
                .collect(Collectors.toMap(Run::getId, x -> x));
        List<Detenteur> detenteurs = pris.stream().map(j -> {
            Run run = parRun.get(j.getRunId());
            return new Detenteur(j.getRunId(), run == null ? null : run.getProduction().getId(),
                    run == null ? null : run.getProduction().getChain().getName(),
                    run == null ? null : run.getJob().getName(), run == null ? null : run.getStatus(),
                    j.getQuantite(), j.getAcquisLe());
        }).sorted(java.util.Comparator.comparing(Detenteur::acquisLe)).toList();
        List<Attente> attentes = runs.enAttenteDeRessource(prefixeMotif(r) + "%").stream()
                // LIKE traite « _ » et « % » comme des jokers : le préfixe exact est revérifié ici
                .filter(run -> run.getMotifAttente().startsWith(prefixeMotif(r)))
                .map(run -> new Attente(run.getId(), run.getProduction().getId(), run.getProduction().getChain().getName(),
                        run.getJob().getName(), run.getMotifAttente())).toList();
        long utilise = pris.stream().mapToLong(RessourceJeton::getQuantite).sum();
        return new RessourceView(r.getId(), r.getEnvironment().getId(), r.getEnvironment().getCode(), r.getName(),
                r.getType(), r.getCapacite(), r.getTtlSecondes(), utilise, attentes.size(), detenteurs, attentes);
    }

    private static String cible(Long id) {
        return "ressource " + id;
    }

    private Ressource find(Long id) {
        return repository.findById(id).orElseThrow(() -> new ResourceNotFoundException("Ressource introuvable : " + id));
    }

    private Environment environment(Long id) {
        return environments.findById(id).orElseThrow(() -> new ResourceNotFoundException("Environnement introuvable : " + id));
    }
}
