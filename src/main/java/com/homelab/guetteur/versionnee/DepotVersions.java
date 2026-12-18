package com.homelab.guetteur.versionnee;

import com.homelab.guetteur.suivi.Base;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.support.GeneratedKeyHolder;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.json.JsonMapper;

/**
 * Tout l'accès SQL de la configuration versionnée. Les tables sont communes à toutes les instances (pas de colonne
 * {@code replica}) : la base est le seul lieu où elles se mettent d'accord.
 */
public class DepotVersions {

    private final Base base;

    public DepotVersions(Base base) {
        this.base = base;
    }

    /** Enregistre une version d'un fichier ; la même (application, chemin, empreinte) rend toujours le même identifiant. */
    public long version(String application, String chemin, String empreinte, FichierDecoupe contenu, long instant) {
        var existante = identifiantVersion(application, chemin, empreinte);
        if (existante.isPresent()) {
            return existante.get();
        }
        try {
            var cle = new GeneratedKeyHolder();
            base.sql().sql("insert into config_fichier_version (application, chemin, empreinte, contenu, cree_le)"
                    + " values (?, ?, ?, ?, ?)")
                    .params(application, chemin, empreinte, JsonMapper.shared().writeValueAsString(contenu), instant)
                    .update(cle, "id");
            return cle.getKey().longValue();
        } catch (DuplicateKeyException e) {
            return identifiantVersion(application, chemin, empreinte).orElseThrow(() -> e);
        }
    }

    private Optional<Long> identifiantVersion(String application, String chemin, String empreinte) {
        return base.sql().sql("select id from config_fichier_version where application = ? and chemin = ?"
                + " and empreinte = ?").params(application, chemin, empreinte).query(Long.class).optional();
    }

    public FichierDecoupe contenu(long version) {
        String json = base.sql().sql("select contenu from config_fichier_version where id = ?").param(version)
                .query(String.class).single();
        return JsonMapper.shared().readValue(json, FichierDecoupe.class);
    }

    public long creerLot(String application, Origine origine, long activation, Statut statut,
            Map<String, Long> fichiers, String raison, long instant) {
        var cle = new GeneratedKeyHolder();
        base.sql().sql("insert into config_lot (application, origine, activation, statut, cree_le, raison)"
                + " values (?, ?, ?, ?, ?, ?)")
                .params(application, origine.name(), activation, statut.name(), instant, raison).update(cle, "id");
        long id = cle.getKey().longValue();
        fichiers.forEach((chemin, version) -> base.sql()
                .sql("insert into config_lot_fichier (lot, chemin, version) values (?, ?, ?)")
                .params(id, chemin, version).update());
        return id;
    }

    /** Un lot de retour arrière : les fichiers d'un ancien lot, à reprendre à la date donnée. */
    public long copierLot(long source, long activation, long instant) {
        Lot lot = lot(source).orElseThrow(() -> new IllegalArgumentException("lot inconnu : " + source));
        return creerLot(lot.application(), Origine.RETOUR, activation, Statut.PROGRAMME, lot.fichiers(), "", instant);
    }

    public Optional<Lot> lot(long id) {
        return base.sql().sql("select id, application, origine, activation, statut, cree_le, raison from config_lot"
                + " where id = ?").param(id).query((r, n) -> lire(r)).optional();
    }

    /** Les lots d'une application, le plus récent d'abord. */
    public List<Lot> lots(String application) {
        return base.sql().sql("select id, application, origine, activation, statut, cree_le, raison from config_lot"
                + " where application = ? order by id desc").param(application).query((r, n) -> lire(r)).list();
    }

    /** Les lots programmés ou actifs d'une application dont la date est passée, le plus récent d'abord. */
    public List<Lot> lotsEchus(String application, long maintenant) {
        return base.sql().sql("select id, application, origine, activation, statut, cree_le, raison from config_lot"
                + " where application = ? and statut in ('PROGRAMME', 'ACTIF') and activation <= ?"
                + " order by activation desc, id desc").params(application, maintenant).query((r, n) -> lire(r)).list();
    }

    private Lot lire(java.sql.ResultSet r) throws java.sql.SQLException {
        long id = r.getLong("id");
        var fichiers = new LinkedHashMap<String, Long>();
        base.sql().sql("select chemin, version from config_lot_fichier where lot = ? order by chemin").param(id)
                .query((f, n) -> fichiers.put(f.getString("chemin"), f.getLong("version"))).list();
        return new Lot(id, r.getString("application"), Origine.valueOf(r.getString("origine")),
                r.getLong("activation"), Statut.valueOf(r.getString("statut")), r.getLong("cree_le"),
                r.getString("raison"), Map.copyOf(fichiers));
    }

    /** Les applications qui ont au moins un lot, par ordre alphabétique. */
    public List<String> applications() {
        return base.sql().sql("select distinct application from config_lot order by application")
                .query(String.class).list();
    }

    public void statut(long lot, Statut statut, String raison) {
        base.sql().sql("update config_lot set statut = ?, raison = ? where id = ?").params(statut.name(), raison, lot)
                .update();
    }

    /** Les lots programmés de l'application, d'activation égale ou postérieure, sauf {@code sauf}, passent REMPLACE. */
    public int remplacerProgrammes(String application, long activation, long sauf) {
        return base.sql().sql("update config_lot set statut = 'REMPLACE' where application = ? and statut = 'PROGRAMME'"
                + " and activation >= ? and id <> ?").params(application, activation, sauf).update();
    }

    /** Une nouvelle annonce expire l'annonce ouverte précédente de la même application. */
    public long annoncer(String application, long activation, long instant, long expiration) {
        base.sql().sql("update config_annonce set statut = 'EXPIREE' where application = ? and statut = 'OUVERTE'")
                .param(application).update();
        var cle = new GeneratedKeyHolder();
        base.sql().sql("insert into config_annonce (application, activation, cree_le, expire_le, statut)"
                + " values (?, ?, ?, ?, 'OUVERTE')").params(application, activation, instant, expiration)
                .update(cle, "id");
        return cle.getKey().longValue();
    }

    public Optional<Annonce> annonceOuverte(String application, long maintenant) {
        return base.sql().sql("select id, application, activation, expire_le, statut, lot from config_annonce"
                + " where application = ? and statut = 'OUVERTE' and expire_le > ? order by id desc limit 1")
                .params(application, maintenant).query((r, n) -> new Annonce(r.getLong("id"),
                        r.getString("application"), r.getLong("activation"), r.getLong("expire_le"),
                        StatutAnnonce.valueOf(r.getString("statut")), (Long) r.getObject("lot")))
                .optional();
    }

    public void rattacher(long annonce, long lot) {
        base.sql().sql("update config_annonce set statut = 'RATTACHEE', lot = ? where id = ?").params(lot, annonce)
                .update();
    }

    public int expirer(long maintenant) {
        return base.sql().sql("update config_annonce set statut = 'EXPIREE' where statut = 'OUVERTE'"
                + " and expire_le <= ?").param(maintenant).update();
    }

    /** L'empreinte de l'état de l'application tel que la scrutation l'a vu en dernier sur le NAS. */
    public Optional<String> observation(String application) {
        return base.sql().sql("select empreinte from config_observation where application = ?").param(application)
                .query(String.class).optional();
    }

    public void observer(String application, String empreinteEtat, long instant) {
        int modifiees = base.sql().sql("update config_observation set empreinte = ?, vu_le = ? where application = ?")
                .params(empreinteEtat, instant, application).update();
        if (modifiees == 0) {
            base.sql().sql("insert into config_observation (application, empreinte, vu_le) values (?, ?, ?)")
                    .params(application, empreinteEtat, instant).update();
        }
    }

    /** Écrit une ligne d'ensemble actif ; son numéro suit le précédent. */
    public long nouvelEnsemble(Collection<Long> lots, long instant) {
        var cle = new GeneratedKeyHolder();
        base.sql().sql("insert into config_actif (instant, lots) values (?, ?)")
                .params(instant, JsonMapper.shared().writeValueAsString(List.copyOf(lots))).update(cle, "numero");
        return cle.getKey().longValue();
    }

    public Optional<Ensemble> ensembleActif() {
        return base.sql().sql("select numero, instant, lots from config_actif order by numero desc limit 1")
                .query((r, n) -> new Ensemble(r.getLong("numero"), r.getLong("instant"),
                        JsonMapper.shared().readValue(r.getString("lots"), new TypeReference<List<Long>>() { })))
                .optional();
    }

    /** Un lot par application, d'après la dernière ligne d'ensemble actif ; vide tant qu'aucune n'existe. */
    public Map<String, Lot> ensembleCourant() {
        var courant = new LinkedHashMap<String, Lot>();
        ensembleActif().ifPresent(e -> e.lots().forEach(id -> {
            Lot lot = lot(id).orElseThrow(() -> new IllegalStateException("lot de l'ensemble introuvable : " + id));
            courant.put(lot.application(), lot);
        }));
        return courant;
    }
}
