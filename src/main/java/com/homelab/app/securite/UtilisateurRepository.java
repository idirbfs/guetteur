package com.homelab.app.securite;

import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface UtilisateurRepository extends JpaRepository<Utilisateur, Long> {

    Optional<Utilisateur> findBySujet(String sujet);

    /**
     * Droits directs des profils de l'utilisateur, en colonnes (portée, type, action) : aucune entité n'est chargée,
     * donc aucun proxy d'application dans le contexte de persistance de la requête (il ferait échouer la
     * sérialisation JSON des entités qui référencent la même application).
     */
    @Query("select d.portee, d.type, d.action from Utilisateur u join u.profils p join p.droits d where u.sujet = :sujet")
    List<Object[]> droitsDirects(@Param("sujet") String sujet);

    /** Nombre d'utilisateurs qui détiennent le profil de ce code. */
    @Query("select count(u) from Utilisateur u join u.profils p where p.code = :code")
    long compterParProfil(@Param("code") String code);

    @Query("select count(u) from Utilisateur u join u.profils p where p.id = :profilId")
    long compterParProfilId(@Param("profilId") Long profilId);
}
