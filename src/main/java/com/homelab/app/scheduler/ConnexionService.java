package com.homelab.app.scheduler;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.homelab.app.domain.Connexion;
import com.homelab.app.domain.ConnexionType;
import com.homelab.app.domain.Job;
import com.homelab.app.domain.JobType;
import com.homelab.app.repository.ConnexionRepository;
import com.homelab.app.repository.JobRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;
import java.util.regex.Pattern;

/** Règles des connexions : résolution par nom, validation des options, jobs qui les référencent. */
@Service
public class ConnexionService {

    public static final Pattern NAME_PATTERN = Pattern.compile("[A-Za-z0-9_.-]{1,128}");

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final ConnexionRepository repository;
    private final JobRepository jobRepository;

    public ConnexionService(ConnexionRepository repository, JobRepository jobRepository) {
        this.repository = repository;
        this.jobRepository = jobRepository;
    }

    /** @throws IllegalArgumentException si l'application n'a pas de connexion de ce nom */
    @Transactional(readOnly = true)
    public Connexion resoudre(Long applicationId, String name) {
        return repository.findByApplicationIdAndName(applicationId, name)
                .orElseThrow(() -> new IllegalArgumentException("Connexion introuvable : " + name));
    }

    /**
     * Charge la connexion et son application dans une courte transaction, pour que le test réseau qui suit
     * ne retienne aucune connexion à la base de l'ordonnanceur.
     */
    @Transactional(readOnly = true)
    public Connexion pourTest(Long id) {
        Connexion c = repository.findById(id).orElse(null);
        if (c != null) {
            org.hibernate.Hibernate.initialize(c.getApplication());
        }
        return c;
    }

    /** Message du problème de la connexion demandée (nom, options JSON), nul si elle est valide. */
    public static String probleme(String name, ConnexionType type, String options) {
        if (name == null || !NAME_PATTERN.matcher(name).matches()) {
            return "Nom de connexion invalide (attendu : [A-Za-z0-9_.-]{1,128}) : " + name;
        }
        JsonNode opts;
        try {
            opts = options == null || options.isBlank() ? null : MAPPER.readTree(options);
        } catch (Exception e) {
            return "Options : JSON invalide";
        }
        if (opts == null || !opts.isObject()) {
            return "Options obligatoires (objet JSON) pour une connexion " + type;
        }
        if (type == ConnexionType.JDBC) {
            String url = opts.path("url").asText("");
            if (!url.startsWith("jdbc:")) {
                return "Options JDBC : le champ « url » (jdbc:…) est obligatoire";
            }
        } else if (opts.path("hostKeySha256").asText("").isBlank()) {
            return "Options SSH : le champ « hostKeySha256 » (empreinte de la clé d'hôte) est obligatoire";
        }
        return null;
    }

    /** Noms des jobs SQL_SCRIPT / SSH de l'application dont le payload JSON désigne cette connexion. */
    @Transactional(readOnly = true)
    public List<String> jobsReferencant(Connexion connexion) {
        return jobRepository.findByApplicationIdOrderByName(connexion.getApplication().getId()).stream()
                .filter(j -> j.getType() == JobType.SQL_SCRIPT || j.getType() == JobType.SSH)
                .filter(j -> reference(j, connexion.getName()))
                .map(Job::getName)
                .toList();
    }

    private static boolean reference(Job job, String nomConnexion) {
        try {
            JsonNode payload = MAPPER.readTree(job.getTaskPayload() == null ? "" : job.getTaskPayload());
            return nomConnexion.equals(payload.path("connexion").asText(null));
        } catch (Exception e) {
            return false; // payload non JSON : ne référence rien
        }
    }
}
