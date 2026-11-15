package com.homelab.app.securite;

import org.springframework.data.jpa.repository.Modifying;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.Repository;
import org.springframework.transaction.annotation.Transactional;

public interface VersionSecuriteRepository extends Repository<VersionSecurite, Integer> {

    @Query(value = "SELECT version FROM securite_version WHERE id = 1", nativeQuery = true)
    long lire();

    /** Verrou de ligne : sérialise les écritures du catalogue entre transactions et répliques. */
    @Query(value = "SELECT version FROM securite_version WHERE id = 1 FOR UPDATE", nativeQuery = true)
    long verrouiller();

    @Modifying
    @Transactional
    @Query(value = "UPDATE securite_version SET version = version + 1 WHERE id = 1", nativeQuery = true)
    void incrementer();
}
