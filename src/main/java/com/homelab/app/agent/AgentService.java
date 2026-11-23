package com.homelab.app.agent;

import com.homelab.app.web.RequeteInvalide;
import com.homelab.app.domain.Agent;
import com.homelab.app.repository.AgentOrdreEnAttenteRepository;
import com.homelab.app.repository.AgentRepository;
import com.homelab.app.repository.JobRepository;
import com.homelab.app.repository.RunRepository;
import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.ClockService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.tempsreel.EvenementTempsReel;
import com.homelab.app.tempsreel.PublicateurTempsReel;
import com.homelab.app.web.ConflictException;
import com.homelab.app.web.ResourceNotFoundException;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Déclaration des agents d'exécution distants : création (le jeton n'est rendu qu'une fois, seule son empreinte SHA-256
 * est stockée), régénération du jeton, suspension et reprise, modification, suppression, et calcul de l'état affiché
 * (spec §8.3). Toute action est tracée dans l'audit (cible {@code agent <nom>}) SANS jeton ni empreinte.
 *
 * <p>Ordre des verrous : la ligne {@code agent} (verrou pessimiste) avant toute autre ressource. Les événements
 * {@link AgentSuspensionChangee} et {@link AgentJetonRegenere} sont publiés dans la transaction ; leurs consommateurs
 * les reçoivent après le commit ({@code @TransactionalEventListener}).
 */
@Service
public class AgentService {
    /** Runs AGENT du magasin (mode redis seulement) : ajoutés aux comptes de la table run. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.homelab.app.execution.moteur.GardeAgentsRedis redis;


    static final int LONGUEUR_MAX_NOM = 64;
    static final int LONGUEUR_MAX_DESCRIPTION = 255;
    private static final int JOBS_CITES_MAX = 10;

    /** Agent créé ou dont le jeton vient d'être régénéré, avec le jeton EN CLAIR : à ne rendre qu'une fois. */
    public record AgentCree(Agent agent, String jeton) {
        /** Le jeton ne figure jamais dans une trace. */
        @Override
        public String toString() {
            return "AgentCree{agent=" + agent + ", jeton=***}";
        }
    }

    private final AgentRepository agents;
    private final AgentOrdreEnAttenteRepository ordres;
    private final JobRepository jobs;
    private final RunRepository runs;
    private final AuditService audit;
    private final ClockService horloge;
    private final SchedulerProperties proprietes;
    private final ApplicationEventPublisher evenements;
    /** {@code AGENT_UPDATED} : publié dans la transaction, émis seulement après son commit. */
    private final PublicateurTempsReel tempsReel;

    public AgentService(AgentRepository agents, AgentOrdreEnAttenteRepository ordres, JobRepository jobs,
                        RunRepository runs, AuditService audit, ClockService horloge, SchedulerProperties proprietes,
                        ApplicationEventPublisher evenements, PublicateurTempsReel tempsReel) {
        this.tempsReel = tempsReel;
        this.agents = agents;
        this.ordres = ordres;
        this.jobs = jobs;
        this.runs = runs;
        this.audit = audit;
        this.horloge = horloge;
        this.proprietes = proprietes;
        this.evenements = evenements;
    }

    @Transactional
    public AgentCree creer(String nom, String description, Integer runsMax, String who) {
        String nomValide = validerNom(nom);
        String descriptionValide = validerDescription(description);
        int max = runsMax == null ? proprietes.getAgents().getRunsMaxParDefaut() : validerRunsMax(runsMax);
        if (agents.findByNom(nomValide).isPresent()) {
            throw new ConflictException("Agent déjà défini : " + nomValide);
        }
        String jeton = Jetons.nouveau();
        Agent a = new Agent();
        a.setNom(nomValide);
        a.setDescription(descriptionValide);
        a.setRunsMax(max);
        a.setJetonEmpreinte(Jetons.empreinte(jeton));
        Agent enregistre;
        try {
            enregistre = agents.saveAndFlush(a);
        } catch (DataIntegrityViolationException e) { // deux créations simultanées du même nom
            throw new ConflictException("Agent déjà défini : " + nomValide);
        }
        audit.record("CREATE_AGENT", cible(enregistre), who,
                "agent « " + enregistre.getNom() + " » créé (id " + enregistre.getId() + ", runsMax " + max + ")");
        tempsReel.publier(EvenementTempsReel.agent(enregistre.getId()));
        return new AgentCree(enregistre, jeton);
    }

    /** Nouveau jeton : l'ancien est refusé dès le commit et la session en cours est fermée par son consommateur. */
    @Transactional
    public AgentCree regenererJeton(Long id, String who) {
        Agent a = verrouiller(id);
        String jeton = Jetons.nouveau();
        a.setJetonEmpreinte(Jetons.empreinte(jeton));
        agents.saveAndFlush(a);
        boolean reinstallation = a.isDesinstalle() || a.isDesinstallationDemandee();
        boolean etaitSuspendu = a.isSuspendu();
        if (reinstallation) {
            // réinstallation après désinstallation : l'état de supervision repart à neuf (même transaction verrouillée)
            agents.reinitialiserSupervision(id, horloge.now());
            a = agents.findById(id).orElseThrow();
        }
        audit.record("REGENERATE_AGENT_TOKEN", cible(a), who, "jeton de l'agent « " + a.getNom() + " » régénéré"
                + (reinstallation ? " ; état de supervision réinitialisé (réinstallation)" : ""));
        evenements.publishEvent(new AgentJetonRegenere(a.getId()));
        if (reinstallation) {
            if (etaitSuspendu) {
                evenements.publishEvent(new AgentSuspensionChangee(id, false));
            }
            tempsReel.publier(EvenementTempsReel.agent(id));
        }
        return new AgentCree(a, jeton);
    }

    /** Sans effet (ni audit, ni événement) si l'agent est déjà suspendu. */
    @Transactional
    public Agent suspendre(Long id, String who) {
        return changerSuspension(id, true, "SUSPEND_AGENT", "suspendu", who);
    }

    /** Sans effet (ni audit, ni événement) si l'agent n'est pas suspendu. */
    @Transactional
    public Agent reprendre(Long id, String who) {
        return changerSuspension(id, false, "RESUME_AGENT", "repris", who);
    }

    private Agent changerSuspension(Long id, boolean suspendu, String action, String verbe, String who) {
        Agent a = verrouiller(id);
        if (!suspendu && (!a.isActifSouhaite() || a.isDesinstallationDemandee() || a.isDesinstalle())) {
            throw new ConflictException("Agent désactivé ou désinstallation demandée : réactivez-le (activer) "
                    + "plutôt que de le reprendre");
        }
        if (a.isSuspendu() == suspendu) {
            return a;
        }
        a.setSuspendu(suspendu);
        agents.saveAndFlush(a);
        audit.record(action, cible(a), who, "agent « " + a.getNom() + " » " + verbe);
        evenements.publishEvent(new AgentSuspensionChangee(a.getId(), suspendu));
        tempsReel.publier(EvenementTempsReel.agent(a.getId()));
        return a;
    }

    /** {@code runsMax} absent = inchangé ; {@code description} remplacée telle quelle (absente = effacée). */
    @Transactional
    public Agent modifier(Long id, String description, Integer runsMax, String who) {
        String descriptionValide = validerDescription(description);
        if (runsMax != null) {
            validerRunsMax(runsMax);
        }
        Agent a = verrouiller(id);
        List<String> champs = new ArrayList<>();
        if (!Objects.equals(a.getDescription(), descriptionValide)) {
            champs.add("description");
            a.setDescription(descriptionValide);
        }
        if (runsMax != null && runsMax != a.getRunsMax()) {
            champs.add("runsMax");
            a.setRunsMax(runsMax);
        }
        if (champs.isEmpty()) {
            return a;
        }
        agents.saveAndFlush(a);
        // uniquement les NOMS des champs modifiés : pas de valeurs dans l'audit
        audit.record("UPDATE_AGENT", cible(a), who,
                "agent « " + a.getNom() + " » modifié (champs : " + String.join(", ", champs) + ")");
        tempsReel.publier(EvenementTempsReel.agent(a.getId()));
        return a;
    }

    /**
     * Refusée (409) tant qu'un job vise l'agent, ou que des runs l'ont exécuté (l'historique le cite : il reste,
     * comme pour les autres objets liés).
     */
    @Transactional
    public void supprimer(Long id, String who) {
        Agent a = verrouiller(id);
        List<String> noms = jobs.nomsDesJobsDeLAgent(id);
        if (!noms.isEmpty()) {
            String cites = String.join(", ", noms.subList(0, Math.min(noms.size(), JOBS_CITES_MAX)));
            throw new ConflictException("Agent utilisé par le(s) job(s) : " + cites
                    + (noms.size() > JOBS_CITES_MAX ? ", … (" + noms.size() + " au total)" : "")
                    + " (il ne peut pas être supprimé)");
        }
        if (runs.compterRunsDeLAgent(id) > 0 || (redis != null && redis.enCours(id) + redis.enAttente(id) > 0)) {
            throw new ConflictException("Des runs ont été exécutés par l'agent « " + a.getNom()
                    + " » : il ne peut pas être supprimé (suspendez-le)");
        }
        ordres.deleteAll(ordres.findByAgentIdOrderById(id));
        String nom = a.getNom();
        agents.delete(a);
        agents.flush();
        audit.record("DELETE_AGENT", "agent " + nom, who, "agent « " + nom + " » supprimé");
        tempsReel.publier(EvenementTempsReel.agent(id));
    }

    /** Vrai si une réplique tient la session de l'agent ET que son dernier contact date d'au plus {@code horsLigneSecondes}. */
    public boolean enLigne(Agent a) {
        Instant dernier = a.getDernierContact();
        if (a.getRepliqueConnectee() == null || dernier == null) {
            return false;
        }
        Instant limite = horloge.now().minusSeconds(proprietes.getAgents().getHorsLigneSecondes());
        return !dernier.isBefore(limite);
    }

    /**
     * État affiché (spec §8.3), première condition vraie : jamais vu (aucune version), suspendu, incompatible (protocole
     * connu différent du protocole supporté), hors ligne, à surveiller (version en retard sur {@code plusHauteVersion}
     * ou runs RUNNING au maximum), sinon en ligne.
     */
    public EtatAgent etat(Agent a, String plusHauteVersion, long runsEnCours) {
        if (a.getVersion() == null) {
            return EtatAgent.JAMAIS_VU;
        }
        if (a.isSuspendu()) {
            return EtatAgent.SUSPENDU;
        }
        if (a.getProtocole() != null && a.getProtocole() != proprietes.getAgents().getProtocole()) {
            return EtatAgent.INCOMPATIBLE;
        }
        if (!enLigne(a)) {
            return EtatAgent.HORS_LIGNE;
        }
        boolean enRetard = plusHauteVersion != null && comparerVersions(a.getVersion(), plusHauteVersion) < 0;
        if (enRetard || runsEnCours >= a.getRunsMax()) {
            return EtatAgent.A_SURVEILLER;
        }
        return EtatAgent.EN_LIGNE;
    }

    /** Plus haute version annoncée parmi les agents ({@code null} si aucun ne s'est encore connecté). */
    @Transactional(readOnly = true)
    public String plusHauteVersion() {
        String plus = null;
        for (String v : agents.versionsAnnoncees()) {
            if (plus == null || comparerVersions(v, plus) > 0) {
                plus = v;
            }
        }
        return plus;
    }

    /**
     * Comparaison numérique par segments : {@code 1.10.0 > 1.9.0}, {@code 1.2 = 1.2.0}. Un qualificatif après
     * {@code -} ou {@code +} ({@code 1.2.0-SNAPSHOT}) est ignoré ; un segment non numérique vaut 0.
     */
    public static int comparerVersions(String a, String b) {
        int[] sa = segments(a);
        int[] sb = segments(b);
        for (int i = 0; i < Math.max(sa.length, sb.length); i++) {
            int x = i < sa.length ? sa[i] : 0;
            int y = i < sb.length ? sb[i] : 0;
            if (x != y) {
                return Integer.compare(x, y);
            }
        }
        return 0;
    }

    private static int[] segments(String version) {
        String base = version.strip();
        int coupure = base.indexOf('-');
        if (coupure >= 0) {
            base = base.substring(0, coupure);
        }
        coupure = base.indexOf('+');
        if (coupure >= 0) {
            base = base.substring(0, coupure);
        }
        String[] morceaux = base.split("\\.");
        int[] valeurs = new int[morceaux.length];
        for (int i = 0; i < morceaux.length; i++) {
            valeurs[i] = entier(morceaux[i]);
        }
        return valeurs;
    }

    /** Partie numérique initiale d'un segment (0 si absente ou hors plage). */
    private static int entier(String segment) {
        int fin = 0;
        while (fin < segment.length() && Character.isDigit(segment.charAt(fin))) {
            fin++;
        }
        if (fin == 0) {
            return 0;
        }
        try {
            return Integer.parseInt(segment.substring(0, fin));
        } catch (NumberFormatException e) {
            return Integer.MAX_VALUE;
        }
    }

    Agent verrouiller(Long id) {
        return agents.lockById(id).orElseThrow(() -> new ResourceNotFoundException("Agent introuvable : " + id));
    }

    private static String cible(Agent a) {
        return "agent " + a.getNom();
    }

    private static String validerNom(String nom) {
        String n = nom == null ? "" : nom.strip();
        if (n.isEmpty()) {
            throw new RequeteInvalide("Le nom de l'agent est obligatoire");
        }
        if (n.length() > LONGUEUR_MAX_NOM) {
            throw new RequeteInvalide("Le nom de l'agent est limité à " + LONGUEUR_MAX_NOM + " caractères");
        }
        if (n.chars().anyMatch(Character::isISOControl)) {
            throw new RequeteInvalide("Le nom de l'agent ne peut pas contenir de caractère de contrôle");
        }
        return n;
    }

    private static String validerDescription(String description) {
        if (description == null || description.isBlank()) {
            return null;
        }
        if (description.length() > LONGUEUR_MAX_DESCRIPTION) {
            throw new RequeteInvalide(
                    "La description est limitée à " + LONGUEUR_MAX_DESCRIPTION + " caractères");
        }
        return description;
    }

    private static int validerRunsMax(int runsMax) {
        if (runsMax < 1) {
            throw new RequeteInvalide("runsMax doit être supérieur ou égal à 1");
        }
        return runsMax;
    }
}
