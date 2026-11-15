package com.homelab.app.repository;

import com.homelab.app.domain.Chain;

import java.util.List;

/**
 * Fragment de {@link ChainRepository} : toute chaîne enregistrée sans environnement reçoit l'environnement
 * {@code _OLD_} (créé s'il manque). Garde {@code chain.environment_id NOT NULL} (V20) sans exiger que chaque
 * appelant historique (écrans hérités, tests) le renseigne. Les implémentations remplacent celles de
 * {@code SimpleJpaRepository} pour {@code save}, {@code saveAndFlush} et {@code saveAll}.
 */
public interface ChainRepositoryParDefaut {

    <S extends Chain> S save(S chain);

    <S extends Chain> S saveAndFlush(S chain);

    <S extends Chain> List<S> saveAll(Iterable<S> chains);
}
