package com.opcproxy.persistence.repository;

import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.enums.DataType;
import com.opcproxy.persistence.enums.SourceType;
import org.springframework.data.jpa.repository.EntityGraph;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.Query;
import org.springframework.data.repository.query.Param;
import org.springframework.stereotype.Repository;
import java.util.List;
import java.util.Optional;

@Repository
public interface TagRepository extends JpaRepository<Tag, Long>,
        org.springframework.data.jpa.repository.JpaSpecificationExecutor<Tag> {

    @Query("select t from Tag t")
    @EntityGraph(attributePaths = {"connection", "intervalProfile"})
    List<Tag> findAll();

    // ИСПРАВЛЕНО: Добавлен EntityGraph для предотвращения LazyInitializationException при редактировании
    @EntityGraph(attributePaths = {"connection", "intervalProfile"})
    Optional<Tag> findById(Long id);

    Optional<Tag> findByName(String name);

    boolean existsByName(String name);

    @EntityGraph(attributePaths = {"connection", "intervalProfile"})
    List<Tag> findByConnectionId(Long connectionId);

    @EntityGraph(attributePaths = {"connection", "intervalProfile"})
    List<Tag> findBySourceType(SourceType sourceType);

    @EntityGraph(attributePaths = {"connection", "intervalProfile"})
    @Query("SELECT t FROM Tag t WHERE t.enabled = true")
    List<Tag> findAllEnabled();

    @EntityGraph(attributePaths = {"connection", "intervalProfile"})
    @Query("SELECT DISTINCT t FROM Tag t LEFT JOIN FETCH t.connection WHERE t.enabled = true")
    List<Tag> findAllEnabledWithConnection();

    @Query("select (count(t) > 0) from Tag t where t.intervalProfile.id = ?1")
    @EntityGraph(attributePaths = {"connection", "intervalProfile"})
    boolean existsByIntervalProfileId(Long intervalProfileId);
    /** S-1: активные DA-теги ТОЛЬКО подключения — hot-path поллера (15 запросов/с вместо full-scan). */
    @EntityGraph(attributePaths = {"connection"})
    @Query("""
            select t from Tag t
            where t.connection.id = :connId
              and t.enabled = true
              and t.sourceType = :st
              and t.sourceItemId is not null
            """)
    List<Tag> findActiveDaByConnection(@Param("connId") Long connId, @Param("st") SourceType st);
    /** S-4: активные CALC-теги — без N+1 по EAGER-connection (EntityGraph-джойн). */
    @EntityGraph(attributePaths = {"connection"})
    @Query("""
            select t from Tag t
            where t.sourceType = :st
              and t.enabled = true
              and t.expression is not null
            """)
    List<Tag> findActiveCalc(@Param("st") SourceType st);

    /**
     * S-3: проекция для MQTT-снапшота (каждые 5 с) — вместо 7000 entity с джойнами
     * отдаём только поля конфигурации публикации. Фильтр publishMqtt=true:
     * конфиг остальных тегов публикатору не нужен (conf==null => скип).
     * D-DT: dataType нужен для ISO-форматирования DATETIME в payload.
     *
     * <p>В2: второй уровень гейта — флаг подключения {@code publish_mqtt}.
     * Сервер, снятый с публикации, не отдаёт ни одного конфига, поэтому
     * MqttPublisherService не публикует его теги, не тратя цикл на фильтрацию.
     *
     * <p>JOIN именно LEFT: у CALC-тегов connection IS NULL, inner join
     * (неявный {@code t.connection.publishMqtt}) выбросил бы их из публикации.
     * {@code publishMqtt IS NULL} трактуется как «публиковать» — та же семантика,
     * что в AddressSpaceBuilder.uaPublished(), для строк до миграции.
     */
    @Query("""
    select t.id as id, t.name as name,
    coalesce(t.mqttDeadband, ip.mqttDeadband) as mqttDeadband,
    t.mqttTopicOverride as mqttTopicOverride,
    t.useDefaultValue as useDefaultValue,
    t.simulated as simulated,
    t.simulationConfig as simulationConfig,
    t.dataType as dataType
    from Tag t
    left join t.intervalProfile ip
    left join t.connection c
    where t.enabled = true
      and t.publishMqtt = true
      and (c.id is null or c.publishMqtt is null or c.publishMqtt = true)
    """)
    List<MqttConf> findMqttConfigs();

    interface MqttConf {
        Long getId();
        String getName();
        Float getMqttDeadband();
        String getMqttTopicOverride();
        Boolean getUseDefaultValue();
        Boolean getSimulated();
        String getSimulationConfig();
        DataType getDataType();
    }

    /** S-12: все id одним запросом — вместо existsById в цикле по 7000 узлов (syncAll). */
    @Query("select t.id from Tag t")
    List<Long> findAllIds();

    /** S-9-подготовка: имена одним запросом (уникальные имена при массовых операциях). */
    @Query("select t.name from Tag t")
    List<String> findAllNames();
    /** Registry-sync: id→name без загрузки entity. */
    @Query("select t.id as id, t.name as name from Tag t")
    List<IdName> findAllIdNames();

    interface IdName {
        Long getId();
        String getName();
    }
    /**
     * SCADA: tagId → hierarchyNodeId без загрузки LAZY-связи.
     *
     * <p>Tag.hierarchyNode объявлен LAZY, а spring.jpa.open-in-view=false:
     * обращение к нему из UI-потока после закрытия сессии дало бы
     * LazyInitializationException. Проекция читает внешний ключ напрямую
     * и используется для автозаполнения «Объект структуры» от выбранного тега.
     */
    @Query("select t.id as id, t.hierarchyNode.id as nodeId from Tag t "
            + "where t.hierarchyNode is not null")
    List<TagNode> findAllTagNodes();

    interface TagNode {
        Long getId();
        Long getNodeId();
    }
}