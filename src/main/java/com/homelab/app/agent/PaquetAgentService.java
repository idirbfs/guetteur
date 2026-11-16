package com.homelab.app.agent;

import com.homelab.app.domain.AgentPaquet;
import com.homelab.app.repository.AgentPaquetRepository;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.web.ConflictException;
import com.homelab.app.web.ResourceNotFoundException;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.jar.Attributes;
import java.util.jar.JarInputStream;
import java.util.jar.Manifest;

/** Paquets de l'agent : dépôt (version lue dans le manifeste), liste et lecture en flux du contenu. */
@Service
public class PaquetAgentService {

    static final int JAVA_MINIMUM_DEFAUT = 21;

    public record PaquetVue(String version, String sha256, long taille, int javaMinimum, String creePar,
                            Instant creeLe) {
        static PaquetVue de(AgentPaquet p) {
            return new PaquetVue(p.getVersion(), p.getSha256(), p.getTaille(), p.getJavaMinimum(), p.getCreePar(),
                    p.getCreeLe());
        }
    }

    private final AgentPaquetRepository repository;
    private final JdbcTemplate jdbc;
    private final AuditService audit;
    private final TransactionTemplate tx;

    /** Résultat d'un dépôt : {@code cree} vaut false pour un rejeu idempotent (même version, même empreinte). */
    public record Depot(PaquetVue paquet, boolean cree) {
    }

    public PaquetAgentService(AgentPaquetRepository repository, JdbcTemplate jdbc, AuditService audit,
                              TransactionTemplate tx) {
        this.tx = tx;
        this.repository = repository;
        this.jdbc = jdbc;
        this.audit = audit;
    }

    public PaquetVue deposer(byte[] jar, String who) {
        return deposerAvecStatut(jar, who).paquet();
    }

    /** Pas de transaction englobante : un conflit d'unicité d'un dépôt concurrent est rattrapé après le rollback. */
    public Depot deposerAvecStatut(byte[] jar, String who) {
        if (jar == null || jar.length < 4 || jar[0] != 'P' || jar[1] != 'K') {
            throw new IllegalArgumentException("Le fichier n'est pas un jar");
        }
        Manifest manifeste;
        try (JarInputStream in = new JarInputStream(new java.io.ByteArrayInputStream(jar))) {
            manifeste = in.getManifest();
        } catch (IOException e) {
            throw new IllegalArgumentException("Le fichier n'est pas un jar lisible");
        }
        if (manifeste == null) {
            throw new IllegalArgumentException("Manifeste absent du jar");
        }
        Attributes attrs = manifeste.getMainAttributes();
        String version = attrs.getValue("Implementation-Version");
        if (version == null || version.isBlank()) {
            throw new IllegalArgumentException("Implementation-Version absente du manifeste");
        }
        version = version.trim();
        if (version.length() > 32) {
            throw new IllegalArgumentException("Implementation-Version trop longue (32 caractères maximum)");
        }
        int javaMinimum = JAVA_MINIMUM_DEFAUT;
        String jm = attrs.getValue("Java-Minimum");
        if (jm != null && !jm.isBlank()) {
            try {
                javaMinimum = Integer.parseInt(jm.trim());
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("Java-Minimum illisible : " + jm);
            }
        }
        String sha = sha256(jar);
        String versionFinale = version;
        int javaMin = javaMinimum;
        try {
            return tx.execute(st -> creer(jar, versionFinale, sha, javaMin, who));
        } catch (DataIntegrityViolationException e) {
            return reconcilier(version, sha);
        }
    }

    /** Dépôt concurrent perdu : relit la version gagnante et répond comme le chemin séquentiel. */
    public Depot reconcilier(String version, String sha) {
        AgentPaquet existant = repository.findByVersion(version).orElseThrow(() ->
                new ConflictException("La version " + version + " est en cours de dépôt, réessayer"));
        if (existant.getSha256().equals(sha)) {
            return new Depot(PaquetVue.de(existant), false);
        }
        throw new ConflictException("La version " + version + " existe déjà avec un contenu différent");
    }

    private Depot creer(byte[] jar, String version, String sha, int javaMinimum, String who) {
        Optional<AgentPaquet> existant = repository.findByVersion(version);
        if (existant.isPresent()) {
            return reconcilier(version, sha);
        }
        AgentPaquet p = new AgentPaquet();
        p.setVersion(version);
        p.setSha256(sha);
        p.setTaille(jar.length);
        p.setJavaMinimum(javaMinimum);
        p.setCreePar(who);
        long paquetId = repository.saveAndFlush(p).getId();
        jdbc.update("INSERT INTO agent_paquet_contenu (paquet_id, contenu) VALUES (?, ?)", ps -> {
            ps.setLong(1, paquetId);
            ps.setBytes(2, jar);
        });
        audit.record("UPLOAD_AGENT_PACKAGE", "agent-paquet " + version, who,
                "version=" + version + " sha256=" + sha + " taille=" + jar.length);
        return new Depot(PaquetVue.de(p), true);
    }

    @Transactional(readOnly = true)
    public List<PaquetVue> lister() {
        return repository.findAll().stream()
                .sorted(Comparator.comparing(AgentPaquet::getVersion, AgentService::comparerVersions).reversed())
                .map(PaquetVue::de).toList();
    }

    @Transactional(readOnly = true)
    public Optional<PaquetVue> plusRecente() {
        return lister().stream().findFirst();
    }

    /** Écrit le contenu du paquet dans la sortie, en flux (jamais chargé en entier côté Java). */
    @Transactional(readOnly = true)
    public void ecrire(String version, OutputStream sortie) {
        AgentPaquet p = repository.findByVersion(version)
                .orElseThrow(() -> new ResourceNotFoundException("Paquet introuvable : " + version));
        Boolean trouve = jdbc.query("SELECT contenu FROM agent_paquet_contenu WHERE paquet_id = ?", rs -> {
            if (!rs.next()) {
                return false;
            }
            try (InputStream in = rs.getBinaryStream(1)) {
                if (in != null) {
                    in.transferTo(sortie);
                }
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return true;
        }, p.getId());
        if (!Boolean.TRUE.equals(trouve)) {
            throw new ResourceNotFoundException("Contenu du paquet introuvable : " + version);
        }
    }

    private static String sha256(byte[] data) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
