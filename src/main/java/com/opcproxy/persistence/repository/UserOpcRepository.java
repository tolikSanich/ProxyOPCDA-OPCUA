package com.opcproxy.persistence.repository;

import com.opcproxy.persistence.entity.UserOpc;
import com.opcproxy.persistence.enums.ServerType;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.util.List;
import java.util.Optional;

@Repository
public interface UserOpcRepository extends JpaRepository<UserOpc, Long> {

    Optional<UserOpc> findByUsernameAndDomainAndServerType(
            String username, String domain, ServerType type);

    boolean existsByUsernameAndDomainAndServerType(
            String username, String domain, ServerType type);

    /** Только enabled=true — для ComboBox в ConnectionsDialog (Этап 2). */
    List<UserOpc> findAllByServerTypeAndEnabled(ServerType type, Boolean enabled);
}