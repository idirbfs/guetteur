package com.homelab.app.tempsreel;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Complète un événement (chaîne, production, code d'environnement) par de petites lectures SQL, toujours depuis le
 * thread de diffusion : l'appelant d'une transition d'état ne lit rien. Le code d'application d'une chaîne est
 * mis en cache quelques secondes (il ne change que si la chaîne est déplacée) ; un {@code CHAIN_UPDATED} local
 * invalide l'entrée.
 */
@Component
class ResolveurContexte {

    private static final int TAILLE_MAX_CACHE = 10_000;

    private record Entree(String environnement, long expireNanos) {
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
        return completer(evenement, null);
    }

    /**
     * Contexte (production, chaîne, agent) des runs des événements {@code RUN_UPDATED} d'un lot, en une requête par paquet de
     * 500 (#147 : une requête par événement, soit 3 par run, à 200 000 jobs). Run absent de la table = supprimé.
     */
    Map<Long, long[]> contextesDesRuns(List<EvenementTempsReel> lot) {
        List<Long> ids = new java.util.ArrayList<>();
        for (EvenementTempsReel e : lot) {
            if (e.type() == EvenementTempsReel.Type.RUN_UPDATED && e.runId() != null) {
                ids.add(e.runId());
            }
        }
        Map<Long, long[]> contextes = new java.util.HashMap<>();
        List<Long> distincts = ids.stream().distinct().toList();
        for (int i = 0; i < distincts.size(); i += 500) {
            List<Long> paquet = distincts.subList(i, Math.min(distincts.size(), i + 500));
            String marques = String.join(",", java.util.Collections.nCopies(paquet.size(), "?"));
            jdbc.query("SELECT r.id, r.production_id, p.chain_id, r.agent_id FROM run r JOIN production p ON p.id = r.production_id"
                            + " WHERE r.id IN (" + marques + ")",
                    rs -> {
                        contextes.put(rs.getLong(1), new long[]{rs.getLong(2), rs.getLong(3), rs.getLong(4),
                                rs.getObject(4) == null ? 0 : 1});
                    }, paquet.toArray());
        }
        return contextes;
    }

    /** @param contextes contextes des runs préchargés pour le lot ({@code null} = lecture unitaire) */
    EvenementTempsReel completer(EvenementTempsReel evenement, Map<Long, long[]> contextes) {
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
                List<long[]> lignes;
                if (contextes != null) {
                    long[] l = contextes.get(evenement.runId());
                    lignes = l == null ? List.of() : List.<long[]>of(l);
                } else {
                    lignes = jdbc.query(
                            "SELECT r.production_id, p.chain_id, r.agent_id FROM run r JOIN production p ON p.id = r.production_id"
                                    + " WHERE r.id = ?",
                            (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getObject(3) == null ? 0 : 1},
                            evenement.runId());
                }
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
            case CHAIN_UPDATED, INCIDENT_UPDATED -> { }
        }
        // un CHAIN_UPDATED (conception, déplacement d'environnement ou d'application) invalide l'entrée du cache
        if (evenement.type() == EvenementTempsReel.Type.CHAIN_UPDATED) {
            codes.remove(chaine);
        }
        String environnement = evenement.codeEnvironnement();
        if (environnement == null) {
            environnement = contexteDeLaChaine(chaine);
        }
        return evenement.avecContexte(chaine, production, environnement);
    }

    /** Code d'environnement de la chaîne, en cache quelques secondes ({@code null} si elle n'existe plus). */
    private String contexteDeLaChaine(Long chainId) {
        long maintenant = System.nanoTime();
        Entree entree = codes.get(chainId);
        if (entree != null && maintenant < entree.expireNanos()) {
            return entree.environnement();
        }
        List<String> lignes = jdbc.query("SELECT e.code FROM chain c JOIN environment e ON e.id = c.environment_id"
                + " WHERE c.id = ?", (rs, i) -> rs.getString(1), chainId);
        if (lignes.isEmpty()) {
            codes.remove(chainId);
            return null;
        }
        if (codes.size() >= TAILLE_MAX_CACHE) {
            codes.clear();
        }
        codes.put(chainId, new Entree(lignes.get(0), maintenant + proprietes.getChainCacheTtlMs() * 1_000_000L));
        return lignes.get(0);
    }
}
