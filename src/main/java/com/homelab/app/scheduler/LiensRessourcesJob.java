package com.homelab.app.scheduler;

import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobRessource;
import com.homelab.app.domain.Ressource;
import com.homelab.app.repository.JobRessourceRepository;
import com.homelab.app.repository.RessourceRepository;
import com.homelab.app.web.JobController.RessourceJob;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * Ressources consommées par un job : lecture, validation (avant toute écriture) et remplacement par l'état voulu complet.
 * Partagé par l'écran des jobs et par la publication de conception.
 */
@Service
public class LiensRessourcesJob {

    private final JobRessourceRepository liens;
    private final RessourceRepository ressources;

    public LiensRessourcesJob(JobRessourceRepository liens, RessourceRepository ressources) {
        this.liens = liens;
        this.ressources = ressources;
    }

    /** Ressources du job, triées par id de ressource. */
    @Transactional(readOnly = true)
    public List<RessourceJob> lire(Long jobId) {
        return liens.findByJobIdOrderByRessourceId(jobId).stream()
                .map(l -> new RessourceJob(l.getRessourceId(), l.getQuantite())).toList();
    }

    /**
     * Problèmes de l'état voulu pour un job d'un environnement (liste vide = valide) : ressource inconnue ou d'un autre
     * environnement, quantité hors de 1..capacité, doublon.
     */
    @Transactional(readOnly = true)
    public List<String> problemes(Long environnementId, List<RessourceJob> voulues) {
        List<String> problemes = new ArrayList<>();
        if (voulues == null) {
            return problemes;
        }
        Set<Long> vus = new HashSet<>();
        for (RessourceJob v : voulues) {
            if (v == null || v.ressourceId() == null) {
                problemes.add("Une ressource du job n'a pas d'identifiant");
                continue;
            }
            if (!vus.add(v.ressourceId())) {
                problemes.add("La ressource " + v.ressourceId() + " est listée deux fois");
                continue;
            }
            Ressource r = ressources.findById(v.ressourceId()).orElse(null);
            if (r == null) {
                problemes.add("Ressource introuvable : " + v.ressourceId());
                continue;
            }
            if (environnementId != null && !ressources.utilisablePar(r.getId(), environnementId)) {
                problemes.add("La ressource « " + r.getName() + " » n'est pas utilisable par l'environnement de la chaîne (autre propriétaire, sans partage)");
            }
            int q = quantite(v);
            if (q < 1) {
                problemes.add("La quantité de la ressource « " + r.getName() + " » doit être d'au moins 1");
            } else if (q > r.getCapacite()) {
                problemes.add("La quantité demandée (" + q + ") dépasse la capacité (" + r.getCapacite()
                        + ") de la ressource « " + r.getName() + " » : le job ne pourrait jamais démarrer");
            }
        }
        return problemes;
    }

    /** Vrai si l'état voulu diffère de celui du job en base (pour ne pas voir une modification dans un job renvoyé tel quel). */
    @Transactional(readOnly = true)
    public boolean differe(Long jobId, List<RessourceJob> voulues) {
        return voulues != null && !normaliser(voulues).equals(normaliser(lire(jobId)));
    }

    /**
     * Remplace les ressources du job par l'état voulu complet (absent/nul : inchangé). Les ressources sont supposées validées
     * ({@link #problemes}).
     *
     * @return libellé « avant → après » si quelque chose a changé, sinon {@code null} (pour l'audit)
     */
    @Transactional
    public String remplacer(Job job, List<RessourceJob> voulues) {
        if (voulues == null) {
            return null;
        }
        Map<Long, Integer> avant = normaliser(lire(job.getId()));
        Map<Long, Integer> apres = normaliser(voulues);
        if (avant.equals(apres)) {
            return null;
        }
        List<JobRessource> existants = liens.findByJobIdOrderByRessourceId(job.getId());
        for (JobRessource e : existants) {
            Integer q = apres.get(e.getRessourceId());
            if (q == null) {
                liens.delete(e);
            } else if (!q.equals(e.getQuantite())) {
                e.setQuantite(q);
            }
        }
        for (Map.Entry<Long, Integer> n : apres.entrySet()) {
            if (!avant.containsKey(n.getKey())) {
                liens.save(new JobRessource(job.getId(), n.getKey(), n.getValue()));
            }
        }
        liens.flush();
        return libelle(avant) + " → " + libelle(apres);
    }

    /** Copie les ressources d'un job vers un autre (duplication d'un job pour une étape). */
    @Transactional
    public void copier(Long origineId, Job copie) {
        for (RessourceJob r : lire(origineId)) {
            liens.save(new JobRessource(copie.getId(), r.ressourceId(), r.quantite()));
        }
    }

    /** « A×2, B×1 » (noms de ressources, jamais de secret) ; « aucune » si vide. Pour l'audit et l'instantané. */
    @Transactional(readOnly = true)
    public String libelleDuJob(Long jobId) {
        return libelle(normaliser(lire(jobId)));
    }

    /** Ressources du job par nom (instantané de version) : {@code [{ressource, quantite}]} triées par nom. */
    @Transactional(readOnly = true)
    public List<Map<String, Object>> pourInstantane(Long jobId) {
        List<RessourceJob> lues = lire(jobId);
        Map<Long, Ressource> parId = ressources.findAllById(lues.stream().map(RessourceJob::ressourceId).toList())
                .stream().collect(Collectors.toMap(Ressource::getId, r -> r));
        List<Map<String, Object>> sortie = new ArrayList<>();
        lues.stream().filter(l -> parId.containsKey(l.ressourceId()))
                .sorted(Comparator.comparing((RessourceJob l) -> parId.get(l.ressourceId()).getName()))
                .forEach(l -> {
                    Map<String, Object> m = new java.util.LinkedHashMap<>();
                    m.put("ressource", parId.get(l.ressourceId()).getName());
                    m.put("quantite", l.quantite());
                    sortie.add(m);
                });
        return sortie;
    }

    /** Ressource par son nom (retour arrière d'une version), insensible à la casse, si l'environnement peut l'utiliser. */
    @Transactional(readOnly = true)
    public Ressource parNom(Long environnementId, String nom) {
        return environnementId == null || nom == null ? null
                : ressources.utilisablePar(nom, environnementId).orElse(null);
    }

    private static int quantite(RessourceJob v) {
        return v.quantite() == null ? 1 : v.quantite();
    }

    private static Map<Long, Integer> normaliser(List<RessourceJob> l) {
        Map<Long, Integer> m = new java.util.TreeMap<>();
        for (RessourceJob r : l) {
            if (r != null && r.ressourceId() != null) {
                m.put(r.ressourceId(), quantite(r));
            }
        }
        return m;
    }

    private String libelle(Map<Long, Integer> m) {
        if (m.isEmpty()) {
            return "aucune";
        }
        Map<Long, String> noms = new HashMap<>();
        ressources.findAllById(m.keySet()).forEach(r -> noms.put(r.getId(), r.getName()));
        return m.entrySet().stream()
                .map(e -> noms.getOrDefault(e.getKey(), "#" + e.getKey()) + "×" + e.getValue())
                .sorted().collect(Collectors.joining(", "));
    }
}
