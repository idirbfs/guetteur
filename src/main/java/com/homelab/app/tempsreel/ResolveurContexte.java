package com.homelab.app.tempsreel;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Complète un événement (chaîne, production, code d'application) par de petites lectures SQL, toujours depuis le
 * thread de diffusion : l'appelant d'une transition d'état ne lit rien. Le code d'application d'une chaîne est
 * mis en cache quelques secondes (il ne change que si la chaîne est déplacée) ; un {@code CHAIN_UPDATED} local
 * invalide l'entrée.
 */
@Component
class ResolveurContexte {

    private static final int TAILLE_MAX_CACHE = 10_000;

    private record Entree(String code, String environnement, long expireNanos) {
    }

    private final JdbcTemplate jdbc;
    private final TempsReelProperties proprietes;
    private final Map<Long, Entree> codes = new ConcurrentHashMap<>();
    /** Annonce, avec limitation de débit, du changement d'un run d'agent (absent dans les tests unitaires). */
    private volatile AnnonceRunsAgent annonceRunsAgent;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    void setAnnonceRunsAgent(AnnonceRunsAgent annonceRunsAgent) {
        this.annonceRunsAgent = annonceRunsAgent;
    }

    ResolveurContexte(JdbcTemplate jdbc, TempsReelProperties proprietes) {
        this.jdbc = jdbc;
        this.proprietes = proprietes;
    }

    /**
     * @return l'événement complété, ou {@code null} si la chaîne, la production ou le run n'existe plus
     * (rien à annoncer). Lève une exception si la base est indisponible.
     */
    EvenementTempsReel completer(EvenementTempsReel evenement) {
        if (evenement.type() == EvenementTempsReel.Type.AGENT_UPDATED
                || evenement.type() == EvenementTempsReel.Type.INSTANCE_UPDATED
                || evenement.type() == EvenementTempsReel.Type.RUNS_UPDATED) {
            return evenement; // ni chaîne, ni production, ni application : rien à lire
        }
        Long chaine = evenement.chainId();
        Long production = evenement.productionId();
        switch (evenement.type()) {
            case RUN_UPDATED -> {
                // une seule lecture : contexte manquant et agent du run (compteur runsEnCours de l'écran Agents)
                List<long[]> lignes = jdbc.query(
                        "SELECT r.production_id, p.chain_id, r.agent_id FROM run r JOIN production p ON p.id = r.production_id"
                                + " WHERE r.id = ?",
                        (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getObject(3) == null ? 0 : 1},
                        evenement.runId());
                if (lignes.isEmpty()) {
                    if (chaine == null || production == null) {
                        return null;
                    }
                } else {
                    if (chaine == null || production == null) {
                        production = lignes.get(0)[0];
                        chaine = lignes.get(0)[1];
                    }
                    AnnonceRunsAgent annonce = annonceRunsAgent;
                    if (annonce != null && lignes.get(0)[3] == 1) {
                        annonce.signaler(lignes.get(0)[2]);
                    }
                }
            }
            case PRODUCTION_UPDATED -> {
                if (chaine == null) {
                    List<Long> lignes = jdbc.query("SELECT chain_id FROM production WHERE id = ?",
                            (rs, i) -> rs.getLong(1), production);
                    if (lignes.isEmpty()) {
                        return null;
                    }
                    chaine = lignes.get(0);
                }
            }
            case AGENT_UPDATED, INSTANCE_UPDATED, RUNS_UPDATED -> throw new IllegalStateException("traité plus haut");
            case CHAIN_UPDATED -> { }
        }
        // un CHAIN_UPDATED (conception, déplacement d'environnement ou d'application) invalide l'entrée du cache
        if (evenement.type() == EvenementTempsReel.Type.CHAIN_UPDATED) {
            codes.remove(chaine);
        }
        String code = evenement.codeApplication();
        String environnement = evenement.codeEnvironnement();
        if (code == null || environnement == null) {
            Entree entree = contexteDeLaChaine(chaine);
            if (code == null) {
                code = entree == null ? null : entree.code();
            }
            if (environnement == null) {
                environnement = entree == null ? null : entree.environnement();
            }
        }
        if (evenement.type() == EvenementTempsReel.Type.CHAIN_UPDATED && code == null) {
            // chaîne supprimée et code non fourni : annoncé tout de même aux sessions sans restriction
            return evenement.avecContexte(chaine, production, null, null);
        }
        return evenement.avecContexte(chaine, production, code, environnement);
    }

    /** Code d'application de la chaîne ({@code null} si elle n'existe plus). */
    String codeDeLaChaine(Long chainId) {
        Entree entree = contexteDeLaChaine(chainId);
        return entree == null ? null : entree.code();
    }

    /** Codes d'application et d'environnement de la chaîne, en cache quelques secondes ({@code null} si elle n'existe plus). */
    private Entree contexteDeLaChaine(Long chainId) {
        long maintenant = System.nanoTime();
        Entree entree = codes.get(chainId);
        if (entree != null && maintenant < entree.expireNanos()) {
            return entree;
        }
        List<String[]> lignes = jdbc.query("SELECT a.code, e.code FROM chain c JOIN application a ON a.id = c.application_id"
                + " JOIN environment e ON e.id = c.environment_id WHERE c.id = ?",
                (rs, i) -> new String[]{rs.getString(1), rs.getString(2)}, chainId);
        if (lignes.isEmpty()) {
            codes.remove(chainId);
            return null;
        }
        if (codes.size() >= TAILLE_MAX_CACHE) {
            codes.clear();
        }
        Entree nouvelle = new Entree(lignes.get(0)[0], lignes.get(0)[1],
                maintenant + proprietes.getChainCacheTtlMs() * 1_000_000L);
        codes.put(chainId, nouvelle);
        return nouvelle;
    }
}
