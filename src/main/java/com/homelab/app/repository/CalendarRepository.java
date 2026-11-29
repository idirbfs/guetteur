package com.homelab.app.repository;

import com.homelab.app.domain.Calendar;
import org.springframework.data.jpa.repository.JpaRepository;

import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;

import java.util.List;
import java.util.Optional;

public interface CalendarRepository extends JpaRepository<Calendar, Long> {

    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = "partages")
    List<Calendar> findAllByOrderByName();

    Optional<Calendar> findByName(String name);

    boolean existsByName(String name);

    /** Calendriers utilisables par l'environnement : propriétaire, partagés avec lui, ou globaux (#281). */
    @org.springframework.data.jpa.repository.EntityGraph(attributePaths = "partages")
    @Query("select c from Calendar c where (c.environment.id = :env or exists (select 1 from c.partages p where p.id = :env) or (c.environment is null and not exists (select 1 from c.partages q))) order by c.name")
    List<Calendar> utilisablesPar(@Param("env") Long environmentId);
}
