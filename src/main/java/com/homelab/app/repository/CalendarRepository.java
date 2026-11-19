package com.homelab.app.repository;

import com.homelab.app.domain.Calendar;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;

public interface CalendarRepository extends JpaRepository<Calendar, Long> {

    boolean existsByEnvironment_IdAndName(Long environmentId, String name);

    List<Calendar> findByEnvironment_IdOrderByName(Long environmentId);
}
