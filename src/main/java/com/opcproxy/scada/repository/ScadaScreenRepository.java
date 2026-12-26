package com.opcproxy.scada.repository;

import com.opcproxy.scada.model.ScadaScreen;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface ScadaScreenRepository extends JpaRepository<ScadaScreen, Long> {

    Optional<ScadaScreen> findByCode(String code);

    boolean existsByCode(String code);

    List<ScadaScreen> findAllByOrderBySortOrderAscCodeAsc();
}