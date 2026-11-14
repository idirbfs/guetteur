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

    private record Entree(String code, long expireNanos) {
    }

    private final JdbcTemplate jdbc;
    private final TempsReelProperties proprietes;
    private final Map<Long, Entree> codes = new ConcurrentHashMap<>();

    ResolveurContexte(JdbcTemplate jdbc, TempsReelProperties proprietes) {
        this.jdbc = jdbc;
        this.proprietes = proprietes;
    }

    /**
     * @return l'événement complété, ou {@code null} si la chaîne, la production ou le run n'existe plus
     * (rien à annoncer). Lève une exception si la base est indisponible.
     */
    EvenementTempsReel completer(EvenementTempsReel evenement) {
        if (evenement.type() == EvenementTempsReel.Type.AGENT_UPDATED) {
            return evenement; // ni chaîne, ni production, ni application : rien à lire
        }
        Long chaine = evenement.chainId();
        Long production = evenement.productionId();
        switch (evenement.type()) {
            case RUN_UPDATED -> {
                if (chaine == null || production == null) {
                    List<long[]> lignes = jdbc.query(
                            "SELECT r.production_id, p.chain_id FROM run r JOIN production p ON p.id = r.production_id"
                                    + " WHERE r.id = ?",
                            (rs, i) -> new long[]{rs.getLong(1), rs.getLong(2)}, evenement.runId());
                    if (lignes.isEmpty()) {
                        return null;
                    }
                    production = lignes.get(0)[0];
                    chaine = lignes.get(0)[1];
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
            case AGENT_UPDATED -> throw new IllegalStateException("traité plus haut");
            case CHAIN_UPDATED -> {
                if (evenement.codeApplication() == null) {
                    codes.remove(chaine); // la chaîne a peut-être changé d'application
                }
            }
        }
        String code = evenement.codeApplication() != null ? evenement.codeApplication() : codeDeLaChaine(chaine);
        if (evenement.type() == EvenementTempsReel.Type.CHAIN_UPDATED && code == null) {
            // chaîne supprimée et code non fourni : annoncé tout de même aux sessions sans restriction
            return evenement.avecContexte(chaine, production, null);
        }
        return evenement.avecContexte(chaine, production, code);
    }

    /** Code d'application de la chaîne ({@code null} si elle n'existe plus). */
    String codeDeLaChaine(Long chainId) {
        long maintenant = System.nanoTime();
        Entree entree = codes.get(chainId);
        if (entree != null && maintenant < entree.expireNanos()) {
            return entree.code();
        }
        List<String> lignes = jdbc.query("SELECT a.code FROM chain c JOIN application a ON a.id = c.application_id"
                + " WHERE c.id = ?", (rs, i) -> rs.getString(1), chainId);
        if (lignes.isEmpty()) {
            codes.remove(chainId);
            return null;
        }
        if (codes.size() >= TAILLE_MAX_CACHE) {
            codes.clear();
        }
        codes.put(chainId, new Entree(lignes.get(0),
                maintenant + proprietes.getChainCacheTtlMs() * 1_000_000L));
        return lignes.get(0);
    }
}
