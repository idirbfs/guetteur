package com.homelab.app.scheduler;

import com.fasterxml.jackson.databind.JsonNode;
import com.homelab.app.domain.Chain;
import com.homelab.app.domain.JobTrigger;
import com.homelab.app.domain.Production;
import com.homelab.app.domain.ScheduleType;
import com.homelab.app.domain.TargetType;
import com.homelab.app.repository.ChainRepository;
import com.homelab.app.repository.JobTriggerRepository;
import com.homelab.app.repository.ProductionRepository;
import com.homelab.app.scheduler.run.RunScheduler;
import com.homelab.app.scheduler.run.sorties.DeclarationDeSorties;
import com.homelab.app.scheduler.run.sorties.ExtractionJson;
import com.homelab.app.scheduler.run.sorties.SortiesShell;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.sql.Timestamp;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Déclencheurs WEBHOOK : jeton (généré, haché), authentification, limite de débit, idempotence et création de la
 * production comme {@code Engine.fire}. Spec : {@code 2026-11-16-webhook-variables-sortie-design.md}. Le jeton n'est
 * jamais journalisé, audité ni renvoyé après sa génération.
 */
@Service
public class WebhookService {

    private static final Logger log = LoggerFactory.getLogger(WebhookService.class);

    /** Taille maximale du corps JSON accepté (caractères). */
    public static final int CORPS_MAX = 64 * 1024;
    public static final int CLE_MAX = 128;

    private static final SecureRandom ALEA = new SecureRandom();
    /** Haché d'un jeton quelconque : comparé quand le déclencheur est inconnu (même durée de traitement). */
    private static final String HACHE_BIDON = hacher("inexistant");

    /** Résultat d'un appel : la production, et vrai si elle vient d'être créée (faux : clé d'idempotence rejouée). */
    public record Appel(Production production, boolean creee) {
    }

    private final JobTriggerRepository triggers;
    private final ChainRepository chains;
    private final ProductionRepository productions;
    private final com.homelab.app.scheduler.creation.RegistreProductions registre;
    private final TriggerScheduler triggerScheduler;
    private final ProductionDateResolver dateResolver;
    private final CalendarService calendarService;
    private final VariableService variables;
    private final RunScheduler runScheduler;
    private final AuditService audit;
    private final ClockService clock;
    private final SchedulerProperties properties;
    private final JdbcTemplate jdbc;
    private final MeterRegistry metrics;
    private final LimiteurDeDebit limiteur = new LimiteurDeDebit();
    private final LimiteurDeDebit limiteurEchecs = new LimiteurDeDebit();

    public WebhookService(JobTriggerRepository triggers, ChainRepository chains, ProductionRepository productions,
                          TriggerScheduler triggerScheduler, ProductionDateResolver dateResolver,
                          CalendarService calendarService, VariableService variables, RunScheduler runScheduler,
                          AuditService audit, ClockService clock, SchedulerProperties properties,
                          JdbcTemplate jdbc, MeterRegistry metrics,
                          com.homelab.app.scheduler.creation.RegistreProductions registre) {
        this.registre = registre;
        this.triggers = triggers;
        this.chains = chains;
        this.productions = productions;
        this.triggerScheduler = triggerScheduler;
        this.dateResolver = dateResolver;
        this.calendarService = calendarService;
        this.variables = variables;
        this.runScheduler = runScheduler;
        this.audit = audit;
        this.clock = clock;
        this.properties = properties;
        this.jdbc = jdbc;
        this.metrics = metrics;
    }

    // ---- jeton ----

    /** Nouveau jeton : 32 octets aléatoires en base64url (43 caractères). */
    public static String genererJeton() {
        byte[] octets = new byte[32];
        ALEA.nextBytes(octets);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(octets);
    }

    public static String hacher(String jeton) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(jeton.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    // ---- appel ----

    /**
     * @param jeton   valeur de l'en-tête {@code X-Hook-Token}
     * @param cle     valeur de {@code Idempotency-Key} (facultative)
     * @param corps   corps JSON (facultatif)
     * @param origine adresse distante (limite des échecs d'authentification)
     * @throws AppelWebhookRefuse 401 (authentification), 404, 409, 413, 422, 429 ou 400
     */
    @Transactional
    public Appel appeler(Long id, String jeton, String cle, String corps, String origine) {
        long maintenantMs = clock.now().toEpochMilli();
        int limiteEchecs = properties.getWebhook().getEchecsParMinute();
        if (limiteurEchecs.atteinte(origine, limiteEchecs, maintenantMs)) {
            compter("limite");
            throw new AppelWebhookRefuse(429, "Trop d'échecs d'authentification : réessayer plus tard");
        }
        JobTrigger trigger = id == null ? null : triggers.findById(id).orElse(null);
        String attendu = trigger != null && trigger.getScheduleType() == ScheduleType.WEBHOOK
                && Boolean.TRUE.equals(trigger.getEnabled()) && trigger.getWebhookTokenHash() != null
                ? trigger.getWebhookTokenHash() : HACHE_BIDON;
        String recu = hacher(jeton == null ? "" : jeton);
        boolean valide = MessageDigest.isEqual(attendu.getBytes(StandardCharsets.UTF_8), recu.getBytes(StandardCharsets.UTF_8))
                && attendu != HACHE_BIDON && jeton != null && !jeton.isEmpty();
        if (!valide) {
            limiteurEchecs.accepter(origine, limiteEchecs, maintenantMs);
            compter("refuse_auth");
            throw new AppelWebhookRefuse(401, "Jeton de webhook invalide");
        }
        if (!limiteur.accepter("t" + id, properties.getWebhook().getLimiteParMinute(), maintenantMs)) {
            compter("limite");
            throw new AppelWebhookRefuse(429, "Trop d'appels pour ce déclencheur : réessayer dans une minute");
        }
        if (cle != null && (cle.isBlank() || cle.length() > CLE_MAX)) {
            throw new AppelWebhookRefuse(400, "Idempotency-Key : 1 à " + CLE_MAX + " caractères");
        }
        if (corps != null && corps.length() > CORPS_MAX) {
            throw new AppelWebhookRefuse(413, "Corps trop volumineux (" + CORPS_MAX + " caractères au plus)");
        }
        if (trigger.getTargetType() != TargetType.CHAIN) {
            throw new AppelWebhookRefuse(422, "Le déclencheur ne cible pas une chaîne");
        }

        // verrou de la chaîne d'abord (ordre de verrous du moteur), puis lectures : sérialise les appels concurrents
        Chain chain = chains.lockById(trigger.getTargetId())
                .orElseThrow(() -> new AppelWebhookRefuse(404, "Chaîne du déclencheur introuvable"));
        trigger = triggers.findById(id).orElseThrow(() -> new AppelWebhookRefuse(401, "Jeton de webhook invalide"));

        if (cle != null) {
            List<Long> deja = jdbc.query("select production_id from webhook_appel where trigger_id = ? and cle = ?",
                    (rs, i) -> rs.getLong(1), id, cle);
            if (!deja.isEmpty()) {
                Production existante = productions.findById(deja.get(0)).orElse(null);
                if (existante != null) {
                    compter("rejoue");
                    return new Appel(existante, false);
                }
            }
        }

        Map<String, String> valeurs = lireVariables(trigger, corps);

        Instant now = clock.now();
        LocalDateTime local = LocalDateTime.ofInstant(now, clock.zone());
        LocalDate aujourdhui = local.toLocalDate();
        if (trigger.getWindowStartTime() != null || trigger.getWindowEndTime() != null) {
            LocalTime debut = trigger.getWindowStartTime() != null ? trigger.getWindowStartTime() : LocalTime.MIN;
            LocalTime fin = trigger.getWindowEndTime() != null ? trigger.getWindowEndTime() : LocalTime.MAX;
            if (local.toLocalTime().isBefore(debut) || local.toLocalTime().isAfter(fin)) {
                compter("refuse_regle");
                throw new AppelWebhookRefuse(422, "Appel hors de la fenêtre horaire du déclencheur (" + debut + " - " + fin + ")");
            }
        }
        if (trigger.getCalendar() != null && !calendarService.isOpen(trigger.getCalendar(), aujourdhui)) {
            compter("refuse_regle");
            throw new AppelWebhookRefuse(422, "Jour fermé au calendrier « " + trigger.getCalendar().getName() + " »");
        }
        LocalDate dateProduction = dateResolver.resolve(aujourdhui, trigger);
        Optional<Production> existante = registre.derniere(chain.getId(), dateProduction);
        if (existante.isPresent()) {
            compter("conflit");
            throw new AppelWebhookRefuse(409, "Une production existe déjà pour cette chaîne et la date de production "
                    + dateProduction + " (id " + existante.get().getId() + ")");
        }

        Production production = triggerScheduler.creerPourWebhook(chain, dateProduction, now);
        variables.enregistrerEntrees(production.getId(), valeurs);
        if (cle != null) {
            jdbc.update("insert into webhook_appel (trigger_id, cle, production_id, cree_le) values (?, ?, ?, ?)",
                    id, cle, production.getId(), Timestamp.from(now));
        }
        // jamais le jeton ni les valeurs des variables (peuvent être sensibles) : leurs noms seulement
        audit.record("WEBHOOK_FIRE", "chain " + chain.getId(), "webhook#" + id,
                "déclencheur #" + id + " : production " + production.getId() + " créée (date de production "
                        + dateProduction + ")" + (cle == null ? "" : ", clé d'idempotence « " + cle + " »")
                        + (valeurs.isEmpty() ? "" : ", variables : " + String.join(", ", valeurs.keySet())));
        runScheduler.advanceAfterCommit();
        compter("cree");
        log.info("Webhook {} : production {} créée pour la chaîne {}", id, production.getId(), chain.getId());
        return new Appel(production, true);
    }

    /** Variables du corps selon le mapping du déclencheur ; corps non JSON : 400, valeur trop longue ou non scalaire : 422. */
    private Map<String, String> lireVariables(JobTrigger trigger, String corps) {
        Map<String, String> r = new LinkedHashMap<>();
        if (corps == null || corps.isBlank()) {
            return r;
        }
        JsonNode json = ExtractionJson.lire(corps);
        if (json == null) {
            throw new AppelWebhookRefuse(400, "Corps invalide : JSON attendu");
        }
        for (Map.Entry<String, String> e : DeclarationDeSorties.analyser(trigger.getWebhookMapping()).variables().entrySet()) {
            Optional<String> valeur = ExtractionJson.extraire(json, e.getValue());
            if (valeur.isEmpty()) {
                continue; // champ absent : variable non définie
            }
            if (valeur.get().length() > SortiesShell.MAX_VALEUR) {
                throw new AppelWebhookRefuse(422, "Champ « " + e.getValue() + " » trop long (" + SortiesShell.MAX_VALEUR
                        + " caractères au plus)");
            }
            r.put(e.getKey(), valeur.get());
        }
        return r;
    }

    // ---- gestion du jeton ----

    /** Génère et enregistre un nouveau jeton (l'ancien cesse de fonctionner) ; renvoie le jeton en clair, à montrer une fois. */
    @Transactional
    public String renouvelerJeton(JobTrigger trigger) {
        String jeton = genererJeton();
        trigger.setWebhookTokenHash(hacher(jeton));
        return jeton;
    }

    private void compter(String resultat) {
        metrics.counter("scheduler_webhook_appels_total", "resultat", resultat).increment();
    }
}
