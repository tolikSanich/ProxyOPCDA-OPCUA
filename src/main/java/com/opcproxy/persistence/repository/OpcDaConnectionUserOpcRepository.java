package com.opcproxy.persistence.repository;

import com.opcproxy.persistence.entity.OpcDaConnectionUserOpc;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface OpcDaConnectionUserOpcRepository
        extends JpaRepository<OpcDaConnectionUserOpc, Long> {

    /** join fetch userOpc — защита от LazyInitializationException (E-10, ТЗ 4.2 §2.2). */
    @Query("""
            select b from OpcDaConnectionUserOpc b
            join fetch b.userOpc
            where b.connection.id = :connectionId
            """)
    Optional<OpcDaConnectionUserOpc> findByConnectionId(@Param("connectionId") Long connectionId);

    boolean existsByConnectionId(Long connectionId);

    @Query("""
            select b from OpcDaConnectionUserOpc b
            join fetch b.userOpc u
            where u.id = :userOpcId
            """)
    List<OpcDaConnectionUserOpc> findAllByUserOpcId(@Param("userOpcId") Long userOpcId);
}