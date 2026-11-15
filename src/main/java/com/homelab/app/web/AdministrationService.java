package com.homelab.app.web;

import com.homelab.app.scheduler.AuditService;
import com.homelab.app.scheduler.SchedulerProperties;
import com.homelab.app.securite.ActionDroit;
import com.homelab.app.securite.CatalogueDroits;
import com.homelab.app.securite.CodeDroit;
import com.homelab.app.securite.Droit;
import com.homelab.app.securite.InclusionAuto;
import com.homelab.app.securite.Profil;
import com.homelab.app.securite.ProfilRepository;
import com.homelab.app.securite.TypeDroit;
import com.homelab.app.securite.Utilisateur;
import com.homelab.app.securite.UtilisateurRepository;
import com.homelab.app.securite.VersionSecuriteRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Pattern;

/**
 * Administration des profils et des attributions. Toute écriture prend d'abord le verrou de la version de sécurité,
 * écrit, puis incrémente la version (invalide les droits en cache de toutes les répliques) et audite les codes de
 * droits ou de profils ajoutés et retirés.
 */
@Service
public class AdministrationService {

    private static final Pattern CODE_PROFIL = Pattern.compile("[A-Za-z0-9_-]{1,64}");
    private static final String ADMIN = "ADMIN";

    public record ProfilVue(Long id, String code, String libelle, String description, boolean systeme,
                            List<String> droits) {
    }

    public record DroitVue(String code, String type, String action, String libelle, String application) {
    }

    /**
     * Droits d'une portée. Champs facultatifs pour construire la hiérarchie sans deviner : {@code genre}
     * ({@code GLOBAL}, {@code ENVIRONNEMENT}, {@code APPLICATION} ou {@code ANCIEN} = regroupement hérité), {@code libelle}
     * (nom lisible : description de l'environnement, nom de l'application, nom de l'ancien regroupement) et
     * {@code environnement} (code de l'environnement : lui-même, ou celui de l'application ; nul pour les autres).
     */
    public record GroupeDroits(String portee, List<DroitVue> droits, String genre, String libelle, String environnement) {
        public GroupeDroits(String portee, List<DroitVue> droits) {
            this(portee, droits, null, null, null);
        }
    }

    public record UtilisateurVue(Long id, String identifiant, String nom, String email, Instant derniereConnexion,
                                 List<String> profils, boolean adminInitial) {
    }

    private final ProfilRepository profils;
    private final UtilisateurRepository utilisateurs;
    private final CatalogueDroits catalogue;
    private final VersionSecuriteRepository versions;
    private final AuditService audit;
    private final SchedulerProperties properties;
    private final AppAuth auth;
    private final com.homelab.app.repository.ChainRepository chaines;
    private final com.homelab.app.repository.EnvironmentRepository environnements;
    private final com.homelab.app.repository.ApplicationRepository anciens;

    public AdministrationService(ProfilRepository profils, UtilisateurRepository utilisateurs,
                                 CatalogueDroits catalogue, VersionSecuriteRepository versions, AuditService audit,
                                 SchedulerProperties properties, AppAuth auth,
                                 com.homelab.app.repository.ChainRepository chaines,
                                 com.homelab.app.repository.EnvironmentRepository environnements,
                                 com.homelab.app.repository.ApplicationRepository anciens) {
        this.chaines = chaines;
        this.environnements = environnements;
        this.anciens = anciens;
        this.profils = profils;
        this.utilisateurs = utilisateurs;
        this.catalogue = catalogue;
        this.versions = versions;
        this.audit = audit;
        this.properties = properties;
        this.auth = auth;
    }

    // ---- lectures ----

    /**
     * Catalogue : un groupe GLOBAL en premier, puis les environnements (par code), les applications (par environnement
     * puis nom) et enfin les anciens regroupements heritees (par code). Chaque groupe porte {@code genre}, {@code libelle}
     * et {@code environnement}.
     */
    @Transactional(readOnly = true)
    public List<GroupeDroits> catalogueDesDroits() {
        Comparator<DroitVue> ordre = Comparator.comparing(DroitVue::code);
        Map<String, List<DroitVue>> parPortee = new java.util.TreeMap<>();
        List<DroitVue> globaux = new ArrayList<>();
        for (Droit d : catalogue.catalogue()) {
            CodeDroit c = d.codeDroit();
            DroitVue vue = new DroitVue(c.code(), c.type().name(), c.action().name(), c.libelle(), c.portee());
            if (c.global()) {
                globaux.add(vue);
            } else {
                parPortee.computeIfAbsent(c.portee(), k -> new ArrayList<>()).add(vue);
            }
        }
        globaux.sort(ordre);
        List<GroupeDroits> groupes = new ArrayList<>();
        groupes.add(new GroupeDroits("GLOBAL", globaux, "GLOBAL", "Global", null));
        Map<String, String> descriptionEnv = new HashMap<>();
        environnements.findAll().forEach(e -> descriptionEnv.put(e.getCode(), e.getDescription()));
        Map<Long, com.homelab.app.domain.Chain> parId = new HashMap<>();
        chaines.findAll().forEach(c -> parId.put(c.getId(), c));
        Map<String, String> nomAncien = new HashMap<>();
        anciens.findAll().forEach(a -> nomAncien.put(a.getCode(), a.getName()));
        parPortee.forEach((portee, liste) -> {
            liste.sort(ordre);
            if (portee.startsWith(CodeDroit.PREFIXE_ENVIRONNEMENT)) {
                String code = portee.substring(CodeDroit.PREFIXE_ENVIRONNEMENT.length());
                String description = descriptionEnv.get(code);
                groupes.add(new GroupeDroits(portee, liste, "ENVIRONNEMENT",
                        description == null || description.isBlank() ? code : description, code));
            } else if (portee.startsWith(CodeDroit.PREFIXE_APPLICATION)) {
                com.homelab.app.domain.Chain chaine = parId.get(Long.valueOf(portee.substring(CodeDroit.PREFIXE_APPLICATION.length())));
                groupes.add(new GroupeDroits(portee, liste, "APPLICATION", chaine == null ? portee : chaine.getName(),
                        chaine == null ? null : chaine.getEnvironmentCode()));
            } else {
                groupes.add(new GroupeDroits(portee, liste, "ANCIEN", nomAncien.getOrDefault(portee, portee), null));
            }
        });
        return groupes;
    }

    @Transactional(readOnly = true)
    public List<ProfilVue> profils() {
        return profils.findAll().stream().sorted(Comparator.comparing(Profil::getCode)).map(AdministrationService::vue)
                .toList();
    }

    @Transactional(readOnly = true)
    public ProfilVue profil(Long id) {
        return vue(chargerProfil(id));
    }

    @Transactional(readOnly = true)
    public List<UtilisateurVue> utilisateurs() {
        return utilisateurs.findAll().stream()
                .sorted(Comparator.comparing(u -> String.valueOf(u.getIdentifiant())))
                .map(this::vue).toList();
    }

    // ---- écritures sur les profils ----

    @Transactional
    public ProfilVue creer(String code, String libelle, String description) {
        versions.verrouiller();
        Profil p = nouveau(code, libelle, description);
        profils.save(p);
        versions.incrementer();
        audit.record("PROFIL_CREATE", "profil " + p.getId(), who(), "profil " + p.getCode() + " créé");
        return vue(p);
    }

    @Transactional
    public ProfilVue modifier(Long id, String libelle, String description) {
        versions.verrouiller();
        Profil p = chargerProfil(id);
        refuserSysteme(p, "modifié");
        if (libelle == null || libelle.isBlank()) {
            throw new IllegalArgumentException("Le libellé est obligatoire");
        }
        p.setLibelle(libelle.trim());
        p.setDescription(description);
        versions.incrementer();
        audit.record("PROFIL_UPDATE", "profil " + id, who(), "libellé et description de " + p.getCode() + " modifiés");
        return vue(p);
    }

    @Transactional
    public void supprimer(Long id) {
        versions.verrouiller();
        Profil p = chargerProfil(id);
        refuserSysteme(p, "supprimé");
        long attributions = utilisateurs.compterParProfilId(id);
        profils.delete(p);
        profils.flush();
        versions.incrementer();
        audit.record("PROFIL_DELETE", "profil " + id, who(),
                "profil " + p.getCode() + " supprimé, " + attributions + " attribution(s) retirée(s)");
    }

    /** État complet voulu des droits d'un profil ; les implications sont enregistrées explicitement. */
    @Transactional
    public ProfilVue definirDroits(Long id, List<String> codes) {
        versions.verrouiller();
        Profil p = chargerProfil(id);
        refuserSysteme(p, "modifié");
        Map<String, Droit> parCode = new HashMap<>();
        catalogue.catalogue().forEach(d -> parCode.put(d.codeDroit().code(), d));

        List<DesignValidationException.Problem> problemes = new ArrayList<>();
        Set<String> voulus = new TreeSet<>();
        for (String code : codes == null ? List.<String>of() : codes) {
            try {
                CodeDroit c = CodeDroit.parse(code);
                if (!parCode.containsKey(c.code())) {
                    problemes.add(new DesignValidationException.Problem(code, "droits",
                            "Droit inconnu du catalogue : " + code));
                    continue;
                }
                voulus.add(c.code());
                if (c.action() == ActionDroit.WRITE
                        || (c.type() == TypeDroit.PRODUCTION && c.action() == ActionDroit.EXECUTE)) {
                    voulus.add(new CodeDroit(c.portee(), c.type(), ActionDroit.READ).code());
                }
            } catch (IllegalArgumentException e) {
                problemes.add(new DesignValidationException.Problem(String.valueOf(code), "droits",
                        "Code de droit invalide : " + code));
            }
        }
        if (!problemes.isEmpty()) {
            throw new DesignValidationException(problemes);
        }
        Set<String> avant = codesDe(p);
        Set<Droit> cible = new HashSet<>();
        voulus.forEach(c -> {
            Droit d = parCode.get(c);
            if (d != null) {
                cible.add(d);
            }
        });
        p.getDroits().clear();
        p.getDroits().addAll(cible);
        versions.incrementer();
        audit.record("PROFIL_DROITS", "profil " + id, who(), differences(avant, voulus));
        return vue(p);
    }

    @Transactional
    public ProfilVue dupliquer(Long id, String code, String libelle) {
        versions.verrouiller();
        Profil source = chargerProfil(id);
        Profil copie = nouveau(code, libelle, source.getDescription());
        copie.getDroits().addAll(source.getDroits());
        profils.save(copie);
        versions.incrementer();
        audit.record("PROFIL_DUPLICATE", "profil " + copie.getId(), who(),
                "dupliqué depuis " + source.getCode() + " : droits ajoutés " + new TreeSet<>(codesDe(copie)));
        return vue(copie);
    }

    // ---- attributions ----

    @Transactional
    public UtilisateurVue definirProfils(Long id, List<String> codes) {
        versions.verrouiller();
        Utilisateur u = utilisateurs.findById(id)
                .orElseThrow(() -> new ResourceNotFoundException("Utilisateur introuvable : " + id));
        Set<Profil> cible = new HashSet<>();
        List<DesignValidationException.Problem> problemes = new ArrayList<>();
        for (String code : codes == null ? List.<String>of() : codes) {
            profils.findByCode(code).ifPresentOrElse(cible::add, () -> problemes
                    .add(new DesignValidationException.Problem(code, "profils", "Profil inconnu : " + code)));
        }
        if (!problemes.isEmpty()) {
            throw new DesignValidationException(problemes);
        }
        Set<String> avant = new TreeSet<>();
        u.getProfils().forEach(p -> avant.add(p.getCode()));
        Set<String> apres = new TreeSet<>();
        cible.forEach(p -> apres.add(p.getCode()));

        if (avant.contains(ADMIN) && !apres.contains(ADMIN)) {
            garantirAdminRetirable(u);
        }
        u.getProfils().clear();
        u.getProfils().addAll(cible);
        versions.incrementer();
        audit.record("UTILISATEUR_PROFILS", "utilisateur " + id, who(), differences(avant, apres));
        return vue(u);
    }

    /**
     * ADMIN d'un administrateur initial : jamais retirable ; sinon il doit en rester au moins un autre. Le décompte
     * est sauté quand des {@code admins-initiaux} sont configurés : ils restent toujours ADMIN (rétablis à chaque
     * connexion), il reste donc forcément un administrateur.
     */
    private void garantirAdminRetirable(Utilisateur u) {
        if (estAdminInitial(u)) {
            throw new ConflictException("Le profil ADMIN d'un administrateur initial n'est pas retirable");
        }
        List<String> initiaux = properties.getSecurity().getAdminsInitiaux();
        boolean initialConfigure = initiaux != null && initiaux.stream().anyMatch(a -> a != null && !a.isBlank());
        long detenteurs = utilisateurs.compterParProfil(ADMIN); // dont u
        if (!initialConfigure && detenteurs <= 1) {
            throw new ConflictException("Impossible de retirer ADMIN au dernier administrateur");
        }
    }

    // ---- outils ----

    private Profil nouveau(String code, String libelle, String description) {
        if (code == null || !CODE_PROFIL.matcher(code).matches()) {
            throw new IllegalArgumentException(
                    "Code de profil invalide (lettres, chiffres, _ et -, 64 caractères maximum) : " + code);
        }
        if (libelle == null || libelle.isBlank()) {
            throw new IllegalArgumentException("Le libellé est obligatoire");
        }
        if (profils.findByCode(code).isPresent()) {
            throw new ConflictException("Un profil de code " + code + " existe déjà");
        }
        Profil p = new Profil();
        p.setCode(code);
        p.setLibelle(libelle.trim());
        p.setDescription(description);
        p.setSysteme(false);
        p.setInclusionAuto(InclusionAuto.AUCUNE);
        return p;
    }

    private Profil chargerProfil(Long id) {
        return profils.findById(id).orElseThrow(() -> new ResourceNotFoundException("Profil introuvable : " + id));
    }

    private static void refuserSysteme(Profil p, String verbe) {
        if (p.isSysteme()) {
            throw new ConflictException("Le profil système " + p.getCode() + " ne peut pas être " + verbe);
        }
    }

    private boolean estAdminInitial(Utilisateur u) {
        List<String> initiaux = properties.getSecurity().getAdminsInitiaux();
        return u.getIdentifiant() != null && initiaux != null && initiaux.contains(u.getIdentifiant());
    }

    private static Set<String> codesDe(Profil p) {
        Set<String> codes = new TreeSet<>();
        p.getDroits().forEach(d -> codes.add(d.codeDroit().code()));
        return codes;
    }

    private static String differences(Set<String> avant, Set<String> apres) {
        Set<String> ajoutes = new TreeSet<>(apres);
        ajoutes.removeAll(avant);
        Set<String> retires = new TreeSet<>(avant);
        retires.removeAll(apres);
        return "ajoutés " + ajoutes + ", retirés " + retires;
    }

    private static ProfilVue vue(Profil p) {
        return new ProfilVue(p.getId(), p.getCode(), p.getLibelle(), p.getDescription(), p.isSysteme(),
                new ArrayList<>(codesDe(p)));
    }

    private UtilisateurVue vue(Utilisateur u) {
        Set<String> codes = new TreeSet<>();
        u.getProfils().forEach(p -> codes.add(p.getCode()));
        return new UtilisateurVue(u.getId(), u.getIdentifiant(), u.getNom(), u.getEmail(), u.getDerniereConnexion(),
                new ArrayList<>(codes), estAdminInitial(u));
    }

    private String who() {
        return auth.operatorName();
    }
}
