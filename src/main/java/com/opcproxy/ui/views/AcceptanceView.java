package com.opcproxy.ui.views;

import com.opcproxy.alarm.AlarmEventService;
import com.opcproxy.history.HistoryQueryService;
import com.opcproxy.mqtt.MqttPublisherService;
import com.opcproxy.persistence.entity.OpcDaConnection;
import com.opcproxy.persistence.entity.Tag;
import com.opcproxy.persistence.repository.OpcDaConnectionRepository;
import com.opcproxy.persistence.repository.TagRepository;
import com.opcproxy.tags.TagRegistry;
import com.opcproxy.ui.MainLayout;
import com.vaadin.flow.component.AttachEvent;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.FlexLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import jakarta.annotation.security.RolesAllowed;
import lombok.RequiredArgsConstructor;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Этап 8 «Приёмка»: автоматические проверки стенда + генерация отчёта
 * в формате ТЗ §9 «критерий → факт → артефакт».
 *
 * <p>Проверки только читают состояние: БД, реестр, конфиг, доступность порта UA.
 * Ничего не изменяют — прогон можно повторять сколько угодно раз.
 */
@PageTitle("Приёмка")
@Route(value = "acceptance", layout = MainLayout.class)
@RolesAllowed("ADMIN")
public class AcceptanceView extends VerticalLayout {

    private static final DateTimeFormatter TS =
            DateTimeFormatter.ofPattern("dd.MM.yyyy HH:mm:ss").withZone(ZoneId.systemDefault());

    private enum Status { OK, WARN, FAIL }

    private record Result(String fact, Status status, String hint) {}

    private record Check(String id, String group, String criterion,
                         String fact, Status status, String hint) {}

    private final transient TagRepository tags;
    private final transient OpcDaConnectionRepository connections;
    private final transient TagRegistry registry;
    private final transient JdbcTemplate jdbc;
    private final transient Environment env;
    private final transient MqttPublisherService mqtt;
    private final transient AlarmEventService alarms;
    private final transient HistoryQueryService history;

    private final Grid<Check> grid = new Grid<>();
    private final Span summary = new Span();
    private final Button runBtn = new Button("Запустить проверки", VaadinIcon.PLAY.create());
    private final Button reportBtn = new Button("Скачать отчёт", VaadinIcon.DOWNLOAD.create());

    private List<Check> last = List.of();
    private String lastStamp = "";

    public AcceptanceView(TagRepository tags, OpcDaConnectionRepository connections,
                          TagRegistry registry, JdbcTemplate jdbc, Environment env,
                          MqttPublisherService mqtt, AlarmEventService alarms,
                          HistoryQueryService history) {
        this.tags = tags;
        this.connections = connections;
        this.registry = registry;
        this.jdbc = jdbc;
        this.env = env;
        this.mqtt = mqtt;
        this.alarms = alarms;
        this.history = history;

        setSizeFull();
        setPadding(false);
        setSpacing(false);
        getStyle().set("background", "linear-gradient(180deg,#f7f9fc,#eef2f7)");

        // D-44: body() добавляет колонки в общий grid — вызывать РОВНО один раз.
        // Два вызова давали 12 колонок и expand() на несуществующем контейнере.
        Component content = body();
        add(header(), toolbar(), content);
        expand(content);
    }
    // ------------------------------------------------------------------

    private Component header() {
        H2 t = new H2("Приёмка стенда");
        t.getStyle().set("margin", "0").set("color", "#fff").set("font-size", "22px");
        Span s = new Span("Этап 8 · автоматические проверки · отчёт «критерий → факт → артефакт»");
        s.getStyle().set("color", "rgba(255,255,255,.85)").set("font-size", "13px");
        VerticalLayout box = new VerticalLayout(t, s);
        box.setPadding(false);
        box.setSpacing(false);
        Div d = new Div(box);
        d.setWidthFull();
        d.getStyle().set("padding", "16px 20px")
                .set("background", "linear-gradient(118deg,#0d47a1 0%,#1565c0 40%,#2e7d32 78%,#7cb342 100%)")
                .set("box-shadow", "0 10px 30px rgba(13,71,161,.26)");
        return d;
    }

    private Component toolbar() {
        runBtn.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        runBtn.addClickListener(e -> runChecks());
        reportBtn.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        reportBtn.setEnabled(false);
        reportBtn.addClickListener(e -> downloadReport());

        summary.getStyle().set("font-size", "13px").set("font-weight", "600");

        FlexLayout f = new FlexLayout(runBtn, reportBtn, summary);
        f.setAlignItems(FlexComponent.Alignment.CENTER);
        f.setFlexWrap(FlexLayout.FlexWrap.WRAP);
        f.getStyle().set("gap", "14px").set("padding", "12px 20px").set("width", "100%")
                .set("background", "rgba(255,255,255,.92)")
                .set("border-bottom", "1px solid rgba(13,71,161,.12)");
        return f;
    }

    private Component body() {
        grid.addColumn(Check::id).setHeader("ID").setWidth("90px").setFlexGrow(0);
        grid.addColumn(Check::group).setHeader("Группа").setWidth("150px").setFlexGrow(0);
        grid.addColumn(Check::criterion).setHeader("Критерий").setFlexGrow(1);
        grid.addColumn(Check::fact).setHeader("Факт").setFlexGrow(1);
        grid.addComponentColumn(c -> {
            Span chip = new Span(c.status().name());
            String bg = switch (c.status()) {
                case OK -> "#2e7d32";
                case WARN -> "#fb8c00";
                case FAIL -> "#c62828";
            };
            chip.getStyle().set("font-size", "11px").set("font-weight", "700").set("color", "#fff")
                    .set("padding", "2px 10px").set("border-radius", "999px").set("background", bg);
            return chip;
        }).setHeader("Статус").setWidth("100px").setFlexGrow(0);
        grid.addColumn(Check::hint).setHeader("Что делать").setFlexGrow(1);
        grid.setEmptyStateText("Нажмите «Запустить проверки»");
        grid.setSizeFull();

        VerticalLayout wrap = new VerticalLayout(grid);
        wrap.setPadding(true);
        wrap.setWidthFull();
        wrap.getStyle().set("min-height", "0");
        wrap.expand(grid);
        return wrap;
    }

    // ------------------------------------------------------------------
    // Прогон
    // ------------------------------------------------------------------

    private void runChecks() {
        runBtn.setEnabled(false);
        summary.setText("Выполняется…");
        UI ui = UI.getCurrent();
        Thread.ofVirtual().name("acceptance").start(() -> {
            List<Check> out = collect();
            String stamp = TS.format(Instant.now());
            ui.access(() -> {
                last = out;
                lastStamp = stamp;
                grid.setItems(out);
                long ok = out.stream().filter(c -> c.status() == Status.OK).count();
                long warn = out.stream().filter(c -> c.status() == Status.WARN).count();
                long fail = out.stream().filter(c -> c.status() == Status.FAIL).count();
                summary.setText("OK: " + ok + " · WARN: " + warn + " · FAIL: " + fail
                        + " · всего: " + out.size() + " · " + stamp);
                summary.getStyle().set("color", fail > 0 ? "#c62828" : warn > 0 ? "#ef6c00" : "#2e7d32");
                runBtn.setEnabled(true);
                reportBtn.setEnabled(true);
            });
        });
    }

    private List<Check> collect() {
        List<Check> out = new ArrayList<>();

        // ---------- Схема ----------
        add(out, "A-01", "Схема", "Flyway: все миграции применены успешно", () -> {
            Integer bad = jdbc.queryForObject(
                    "SELECT count(*) FROM flyway_schema_history WHERE success = false", Integer.class);
            Integer all = jdbc.queryForObject(
                    "SELECT count(*) FROM flyway_schema_history", Integer.class);
            return bad != null && bad == 0
                    ? new Result("применено " + all + ", ошибок 0", Status.OK, "")
                    : new Result("ошибок: " + bad, Status.FAIL, "flyway repair + исправить миграцию");
        });

        add(out, "A-02", "Схема", "ddl-auto = validate (Flyway — владелец схемы)", () -> {
            String v = env.getProperty("spring.jpa.hibernate.ddl-auto", "none");
            return "validate".equalsIgnoreCase(v)
                    ? new Result(v, Status.OK, "")
                    : new Result(v, Status.FAIL, "Поставить validate в application.yml");
        });

        add(out, "A-03", "Схема", "tag_history партиционирована, партиций ≥ 4", () -> {
            String kind = jdbc.queryForObject(
                    "SELECT relkind::text FROM pg_class WHERE oid = to_regclass('public.tag_history')",
                    String.class);
            Integer n = jdbc.queryForObject(
                    "SELECT count(*) FROM pg_inherits WHERE inhparent = to_regclass('public.tag_history')",
                    Integer.class);
            if (!"p".equals(kind)) return new Result("не партиционирована", Status.WARN,
                    "Retention работает DELETE — приемлемо, но медленнее");
            return n != null && n >= 4
                    ? new Result("партиций: " + n, Status.OK, "")
                    : new Result("партиций: " + n, Status.WARN, "HistoryPartitionManager создаст при старте");
        });

        // ---------- Подключения ----------
        List<OpcDaConnection> conns = connections.findAll();

        add(out, "B-01", "Подключения", "Есть хотя бы одно включённое подключение", () -> {
            long en = conns.stream().filter(c -> Boolean.TRUE.equals(c.getEnabled())).count();
            return en > 0 ? new Result("всего " + conns.size() + ", включено " + en, Status.OK, "")
                    : new Result("включённых нет", Status.FAIL, "Settings → Servers & Tags");
        });

        add(out, "B-02", "Подключения", "У каждого подключения задан ProgID\\{CLSID}", () -> {
            long bad = conns.stream().filter(c -> {
                String s = c.getProgIdOrClsid();
                return s == null || !s.contains("\\{");
            }).count();
            return bad == 0 ? new Result("формат И-18 у всех", Status.OK, "")
                    : new Result("без CLSID: " + bad, Status.WARN, "Добавить \\{GUID} — ускорит connect");
        });

        add(out, "B-03", "Подключения", "Legacy-креды вычищены (Этап 9)", () -> {
            boolean hasCol = !jdbc.queryForList(
                    "SELECT 1 FROM information_schema.columns "
                            + "WHERE table_name = 'opc_da_connection' AND column_name = 'username'",
                    Integer.class).isEmpty();
            if (!hasCol) {
                return new Result("колонки username/password_encrypted удалены (V3) — Этап 9 завершён",
                        Status.OK, "");
            }
            Integer n = jdbc.queryForObject(
                    "SELECT count(*) FROM opc_da_connection "
                            + "WHERE username IS NOT NULL AND username <> ''", Integer.class);
            return n == null || n == 0
                    ? new Result("legacy username: 0 — можно применять V3", Status.OK, "")
                    : new Result("legacy username: " + n, Status.WARN,
                    "Выполнить /credentials-migration, затем V3");
        });

        add(out, "B-04", "Подключения", "Каждое включённое подключение имеет привязку к учётке", () -> {
            Integer n = jdbc.queryForObject(
                    "SELECT count(*) FROM opc_da_connection c WHERE c.enabled = true "
                            + "AND NOT EXISTS (SELECT 1 FROM opc_da_connection_user_opc b "
                            + "WHERE b.opc_da_connection_id = c.id)", Integer.class);
            return n == null || n == 0
                    ? new Result("все включённые подключения с привязкой", Status.OK, "")
                    : new Result("без привязки: " + n, Status.FAIL,
                    "Users OPC → учётка + привязка, либо /credentials-migration");
        });

        // ---------- Теги ----------
        List<Tag> all = tags.findAll();

        add(out, "C-01", "Теги", "Теги загружены", () -> new Result(
                "всего " + all.size(), all.isEmpty() ? Status.FAIL : Status.OK,
                all.isEmpty() ? "Импорт CSV / автоимпорт" : ""));

        add(out, "C-02", "Теги", "DA-теги имеют подключение и ItemID", () -> {
            long bad = all.stream().filter(t -> "DA".equals(String.valueOf(t.getSourceType()))
                    && (t.getConnection() == null || t.getSourceItemId() == null
                    || t.getSourceItemId().isBlank())).count();
            return bad == 0 ? new Result("нарушений 0", Status.OK, "")
                    : new Result("нарушений: " + bad, Status.FAIL, "Заполнить connection / sourceItemId");
        });

        add(out, "C-03", "Теги", "Все включённые теги зарегистрированы в реестре", () -> {
            long missing = all.stream().filter(t -> Boolean.TRUE.equals(t.getEnabled()))
                    .filter(t -> registry.getTagValue(t.getId()).isEmpty()).count();
            return missing == 0 ? new Result("незарегистрированных 0", Status.OK, "")
                    : new Result("незарегистрированных: " + missing, Status.FAIL,
                    "Перезапуск или TagRegistry.registerTag");
        });

        add(out, "C-04", "Теги", "Подписка живая (шлюз доставляет значения)", () -> {
            long live = 0, gatewayBad = 0, sourceBad = 0, excluded = 0, unknown = 0;
            List<String> gwProblems = new ArrayList<>();
            List<String> srcProblems = new ArrayList<>();
            for (Tag t : all) {
                if (!Boolean.TRUE.equals(t.getEnabled())) continue;
                String item = t.getSourceItemId() == null ? ""
                        : t.getSourceItemId().toLowerCase(java.util.Locale.ROOT);
                boolean knownUnreadable = item.contains("read error")
                        || item.contains("write only") || item.contains("write error")
                        || item.contains("arrayof") || item.contains("uint8")
                        || item.contains(".qualities");
                var tv = registry.getTagValue(t.getId()).orElse(null);
                if (tv == null) { unknown++; continue; }
                if (knownUnreadable) { excluded++; continue; }
                String q = tv.getQuality() == null ? "" : tv.getQuality();
                if (q.startsWith("Good") || q.startsWith("Uncertain")) { live++; continue; }

                // Разделение ответственности: шлюз не доставил ИЛИ источник отдаёт Bad
                boolean gatewaySide = q.startsWith("Bad_NotConnected")
                        || q.startsWith("Bad_DataLost") || q.startsWith("Bad_NotFound")
                        || q.startsWith("Bad_CommunicationFailure")
                        || q.startsWith("Bad_DisconnectedByUser")
                        || q.startsWith("Bad_Configuration") || q.startsWith("Bad_Disabled");
                if (gatewaySide) {
                    gatewayBad++;
                    if (gwProblems.size() < 5) gwProblems.add(t.getName() + "=" + q);
                } else {
                    sourceBad++;
                    if (srcProblems.size() < 5) srcProblems.add(t.getName() + "=" + q);
                }
            }
            String f = "живых " + live + " · Bad от источника " + sourceBad
                    + " · не доставлено шлюзом " + gatewayBad
                    + " · исключено(нечитаемые) " + excluded + " · нет в реестре " + unknown;
            if (live == 0) return new Result(f, Status.FAIL, "Проверить подключения и фильтры типов");
            if (gatewayBad > 0 || unknown > 0) {
                return new Result(f + " | " + String.join("; ", gwProblems), Status.WARN,
                        "Шлюз не доставляет значения — лог ConnectionPoller / карантин item'ов");
            }
            if (sourceBad > 0) {
                return new Result(f + " | источник: " + String.join("; ", srcProblems), Status.OK,
                        "Bad выставил OPC DA-сервер (quality=0x00) — шлюз передаёт корректно");
            }
            return new Result(f, Status.OK, "");
        });

        add(out, "C-05", "Подключения", "Каждый включённый сервер отдаёт данные хотя бы по одному тегу", () -> {
            StringBuilder bad = new StringBuilder();
            for (OpcDaConnection c : conns) {
                if (!Boolean.TRUE.equals(c.getEnabled())) continue;
                List<Tag> own = all.stream()
                        .filter(t -> t.getConnection() != null
                                && c.getId().equals(t.getConnection().getId()))
                        .toList();
                long live = own.stream().filter(t -> registry.getTagValue(t.getId())
                        .map(tv -> tv.getQuality() != null
                                && (tv.getQuality().startsWith("Good")
                                || tv.getQuality().startsWith("Uncertain")))
                        .orElse(false)).count();
                if (live > 0) continue;
                String sampleQuality = own.stream()
                        .map(t -> registry.getTagValue(t.getId())
                                .map(tv -> String.valueOf(tv.getQuality()))
                                .orElse("нет в реестре"))
                        .findFirst().orElse("тегов нет");
                bad.append(c.getName())
                        .append(" [тегов ").append(own.size())
                        .append(", качество: ").append(sampleQuality).append("]; ");
            }
            return bad.isEmpty()
                    ? new Result("все серверы отдают данные", Status.OK, "")
                    : new Result("молчат: " + bad, Status.FAIL,
                    "Bad_NotConnected → сервер/сеть; Bad_DataLost → карантин item'ов; "
                            + "Bad_NotFound → неверный ItemID; Bad_Disabled → теги выключены");
        });

        add(out, "C-06", "Теги", "Нет дублей (сервер, ItemID)", () -> {
            Integer n = jdbc.queryForObject("""
                    SELECT count(*) FROM (
                      SELECT t.connection_id, t.source_item_id
                      FROM tag t
                      WHERE t.source_item_id IS NOT NULL AND t.connection_id IS NOT NULL
                      GROUP BY t.connection_id, t.source_item_id
                      HAVING count(*) > 1
                    ) d
                    """, Integer.class);
            int groups = n == null ? 0 : n;
            return groups == 0
                    ? new Result("дублей нет", Status.OK, "")
                    : new Result("групп-дублей: " + groups, Status.WARN,
                    "Один ItemID сервера используется несколькими тегами. "
                            + "Если это намеренный fan-out — норма; иначе удалите лишние "
                            + "(«По серверам» → ПКМ → «Удалить тег»)");
        });

        // ---------- Иерархия ----------
        add(out, "D-01", "Иерархия", "Есть узлы предприятия", () -> {
            Integer n = jdbc.queryForObject("SELECT count(*) FROM hierarchy_node", Integer.class);
            return n != null && n > 0 ? new Result("узлов: " + n, Status.OK, "")
                    : new Result("узлов 0", Status.WARN, "Создать Plant/Unit — иначе статистика UA пуста");
        });

        add(out, "D-02", "Иерархия", "Теги привязаны к узлам", () -> {
            Integer n = jdbc.queryForObject(
                    "SELECT count(*) FROM tag WHERE hierarchy_node_id IS NULL", Integer.class);
            return n == null || n == 0 ? new Result("все привязаны", Status.OK, "")
                    : new Result("без узла: " + n, Status.WARN, "Иерархия → массовая привязка");
        });

        add(out, "D-03", "Иерархия", "Маршруты публикации согласованы (UA/MQTT)", () -> {
            Map<String, Object> r = jdbc.queryForMap("""
                    SELECT count(*) AS total,
                           count(*) FILTER (WHERE COALESCE(c.publish_ua, true) = false) AS ua_off,
                           count(*) FILTER (WHERE COALESCE(t.publish_mqtt, true) = false
                                               OR COALESCE(c.publish_mqtt, true) = false) AS mqtt_off,
                           count(*) FILTER (WHERE COALESCE(c.publish_ua, true) = false
                                              AND (COALESCE(t.publish_mqtt, true) = false
                                                OR COALESCE(c.publish_mqtt, true) = false)) AS nowhere
                    FROM tag t LEFT JOIN opc_da_connection c ON c.id = t.connection_id
                    """);
            long total = num(r.get("total"));
            long uaOff = num(r.get("ua_off"));
            long mqttOff = num(r.get("mqtt_off"));
            long nowhere = num(r.get("nowhere"));
            String f = "тегов " + total + " · UA выкл " + uaOff
                    + " · MQTT выкл " + mqttOff + " · нигде " + nowhere;
            if (total == 0) return new Result(f, Status.WARN, "Теги не загружены");
            return nowhere == 0
                    ? new Result(f, Status.OK, "")
                    : new Result(f, Status.WARN,
                    "Теги не публикуются ни в UA, ни в MQTT. "
                            + "Число должно совпадать с фильтром «Публикация → Нигде»");
        });

        // ---------- Алармы ----------
        add(out, "E-01", "Алармы", "Есть теги с активными уставками", () -> {
            Integer n = jdbc.queryForObject(
                    "SELECT count(*) FROM tag WHERE attributes LIKE '%\"highActive\":true%' "
                            + "OR attributes LIKE '%\"lowActive\":true%'", Integer.class);
            return n != null && n > 0 ? new Result("тегов с уставками: " + n, Status.OK, "")
                    : new Result("0", Status.WARN, "Задать уставки — иначе группа E не проверяема");
        });

        add(out, "E-02", "Алармы", "Журнал событий наполняется", () -> {
            Integer n = jdbc.queryForObject("SELECT count(*) FROM alarm_event", Integer.class);
            return n != null && n > 0
                    ? new Result("событий: " + n + ", неквит.: " + alarms.unackedCount()
                    + ", активных: " + alarms.activeNow(), Status.OK, "")
                    : new Result("событий 0", Status.WARN, "Дождаться пересечения уставки");
        });

        add(out, "E-03", "Алармы", "Четырёхуровневая модель HH/H/LL/L используется", () -> {
            Integer n = jdbc.queryForObject(
                    "SELECT count(*) FROM tag "
                            + "WHERE attributes LIKE '%\"highHighActive\":true%' "
                            + "   OR attributes LIKE '%\"lowLowActive\":true%'", Integer.class);
            int k = n == null ? 0 : n;
            return k > 0
                    ? new Result("тегов с HH/LL: " + k, Status.OK, "")
                    : new Result("HH/LL не включены ни у одного тега", Status.WARN,
                    "Приоритет HH>H / LL>L нечем проверить — включите уровни "
                            + "в карточке тега → «Алармы»");
        });

        // ---------- Архив ----------
        add(out, "F-01", "Архив", "Историзация включена хотя бы у одного тега", () -> {
            Integer n = jdbc.queryForObject("SELECT count(*) FROM tag WHERE historize", Integer.class);
            return n != null && n > 0 ? new Result("тегов: " + n, Status.OK, "")
                    : new Result("0", Status.WARN, "Включить «Историзация» в карточке тега");
        });

        add(out, "F-02", "Архив", "tag_history наполняется", () -> {
            Integer n = jdbc.queryForObject("SELECT count(*) FROM tag_history", Integer.class);
            return n != null && n > 0 ? new Result("строк: " + n, Status.OK, "")
                    : new Result("строк 0", Status.WARN, "Подождать ≥ sample-ms после включения");
        });

        add(out, "F-03", "Архив", "Колонка sim присутствует (V11 / baseline)", () ->
                history.simulationFlagsAvailable()
                        ? new Result("sim есть — имитация различима на тренде", Status.OK, "")
                        : new Result("sim нет", Status.FAIL, "Применить миграцию с колонкой sim"));

        add(out, "F-04", "Архив", "M4-агрегация (first/last/min/max) выполняется", () -> {
            Tag probe = all.stream()
                    .filter(t -> Boolean.TRUE.equals(t.getHistorize()) && t.getId() != null)
                    .findFirst().orElse(null);
            if (probe == null) {
                return new Result("нет историзируемых тегов", Status.WARN,
                        "Включите «Историзация» — проверка M4 недоступна");
            }
            Instant to = Instant.now();
            Instant from = to.minusSeconds(900);
            int ivMs = 2000;
            var p = history.processed(probe.getId(), from, to, ivMs, "M4");
            if (p.errorStatus() != null) {
                return new Result("M4 отклонена: 0x" + Long.toHexString(p.errorStatus()),
                        Status.FAIL, "Проверить ветку M4 в HistoryQueryService.processed");
            }
            int points = p.values().size();
            if (points == 0) {
                return new Result("точек 0 за 15 мин (тег " + probe.getName() + ")",
                        Status.WARN, "Дождаться записи в tag_history");
            }
            // M4 отдаёт РЕАЛЬНЫЕ метки экстремумов, а не сетку бакетов.
            // Если все метки кратны интервалу — отрабатывает Average (ветка M4 не применена).
            long t0 = from.toEpochMilli();
            boolean offGrid = false;
            for (var v : p.values()) {
                var dt = v.getSourceTime() != null ? v.getSourceTime() : v.getServerTime();
                if (dt != null && (dt.getJavaTime() - t0) % ivMs != 0) { offGrid = true; break; }
            }
            String f = "тег " + probe.getName() + " · точек " + points
                    + " · метки " + (offGrid ? "реальные" : "на сетке бакетов");
            return offGrid
                    ? new Result(f, Status.OK, "")
                    : new Result(f, Status.WARN,
                    "Все метки кратны интервалу — вероятно, ветка M4 не применена "
                            + "(отрабатывает Average). Проверить HistoryQueryService");
        });

        // ---------- MQTT ----------
        add(out, "G-01", "MQTT", "Брокер доступен", () ->
                mqtt.isConnected()
                        ? new Result("подключено", Status.OK, "")
                        : new Result("нет подключения", Status.FAIL,
                        "Включить встроенный брокер или указать внешний"));

        add(out, "G-02", "MQTT", "Есть теги с publishMqtt", () -> {
            Integer n = jdbc.queryForObject(
                    "SELECT count(*) FROM tag WHERE publish_mqtt AND enabled", Integer.class);
            return n != null && n > 0 ? new Result("тегов: " + n, Status.OK, "")
                    : new Result("0", Status.WARN, "Включить публикацию — группа G не проверяема");
        });

        add(out, "G-03", "MQTT", "Публикация включена более чем у одного тега", () -> {
            Integer n = jdbc.queryForObject(
                    "SELECT count(*) FROM tag WHERE publish_mqtt AND enabled", Integer.class);
            int k = n == null ? 0 : n;
            return k > 1
                    ? new Result("публикуется тегов: " + k, Status.OK, "")
                    : new Result("публикуется тегов: " + k, Status.WARN,
                    "Для приёмки группы G включите «Publish to MQTT» у 5–10 тегов "
                            + "и проверьте топики подписчиком");
        });

        // ---------- OPC UA ----------
        add(out, "H-01", "OPC UA", "Порт сервера принимает соединения", () -> {
            int port = resolveUaPort();
            try (Socket s = new Socket()) {
                s.connect(new InetSocketAddress("127.0.0.1", port), 1500);
                return new Result("порт " + port + " открыт", Status.OK, "");
            } catch (Exception e) {
                return new Result("порт " + port + " недоступен: " + e.getMessage(),
                        Status.FAIL, "Проверить OpcUaServerManager.start()");
            }
        });

        add(out, "H-02", "OPC UA", "trustAllClients выключен для прода", () -> {
            String v = setting("opcua.trustAllClients",
                    env.getProperty("app.opcua.trust-all-clients", "true"));
            return "false".equalsIgnoreCase(v)
                    ? new Result("проверка сертификатов включена", Status.OK, "")
                    : new Result("trustAll=true (режим стенда)", Status.WARN,
                    "Для прода выключить в Settings → OPC UA");
        });

        return out;
    }

    private int resolveUaPort() {
        String v = setting("opcua.port", env.getProperty("app.opcua.port", "4840"));
        try { return Integer.parseInt(v.trim()); } catch (Exception e) { return 4840; }
    }

    private String setting(String key, String def) {
        try {
            List<String> r = jdbc.queryForList(
                    "SELECT value FROM system_setting WHERE key = ?", String.class, key);
            return r.isEmpty() ? def : r.get(0);
        } catch (Exception e) {
            return def;
        }
    }

    private static void add(List<Check> out, String id, String group, String criterion,
                            Supplier<Result> body) {
        Result r;
        try {
            r = body.get();
        } catch (Exception e) {
            r = new Result("ошибка проверки: " + e.getMessage(), Status.FAIL, "");
        }
        out.add(new Check(id, group, criterion, r.fact(), r.status(), r.hint()));
    }
    /** count(*) FILTER возвращает Long; null-safe приведение для сводок. */
    private static long num(Object o) {
        return o instanceof Number n ? n.longValue() : 0L;
    }
    // ------------------------------------------------------------------
    // Отчёт
    // ------------------------------------------------------------------

    private void downloadReport() {
        if (last.isEmpty()) { Notification.show("Сначала запустите проверки"); return; }
        long ok = last.stream().filter(c -> c.status() == Status.OK).count();
        long warn = last.stream().filter(c -> c.status() == Status.WARN).count();
        long fail = last.stream().filter(c -> c.status() == Status.FAIL).count();

        StringBuilder md = new StringBuilder();
        md.append("# Отчёт приёмки — OPC DA → UA Proxy Gateway\n\n");
        md.append("**Дата прогона:** ").append(lastStamp)
                .append(" (").append(ZoneId.systemDefault().getId()).append(")\n\n");
        md.append("**Итог:** OK ").append(ok).append(" · WARN ").append(warn)
                .append(" · FAIL ").append(fail).append(" из ").append(last.size()).append("\n\n");
        md.append("**Вердикт:** ")
                .append(fail == 0 ? (warn == 0 ? "приёмка пройдена" : "приёмка с замечаниями")
                        : "приёмка НЕ пройдена — устранить FAIL")
                .append("\n\n");
        md.append("| ID | Группа | Критерий | Факт | Статус | Что делать |\n");
        md.append("|---|---|---|---|---|---|\n");
        for (Check c : last) {
            md.append("| ").append(c.id())
                    .append(" | ").append(c.group())
                    .append(" | ").append(c.criterion())
                    .append(" | ").append(c.fact())
                    .append(" | ").append(c.status())
                    .append(" | ").append(c.hint() == null ? "" : c.hint())
                    .append(" |\n");
        }
        md.append("\n## Ручные проверки (вне автоматики)\n\n");
        md.append("- T-17: обрыв кабеля / остановка OPC DA → Bad_NotConnected ≤ 2 с от детекта\n");
        md.append("- T-26: восстановление канала → Good без перезапуска шлюза\n");
        md.append("- T-34: создание/удаление тега → изменение AddressSpace без рестарта\n");
        md.append("- T-38: default value при Bad/Uncertain; обрыв сервера НЕ маскируется\n");
        md.append("- T-40: `_status` reflects quality of parent\n");
        md.append("- HistoryRead в UaExpert: Raw / Processed / continuation\n");

        String href = "data:text/markdown;base64," + Base64.getEncoder()
                .encodeToString(md.toString().getBytes(StandardCharsets.UTF_8));
        String name = "acceptance-" + Instant.now().toString().replace(":", "").substring(0, 15) + ".md";
        UI.getCurrent().getPage().executeJs(
                "const a=document.createElement('a');a.href=$0;a.download=$1;"
                        + "document.body.appendChild(a);a.click();a.remove();", href, name);
    }

    @Override
    protected void onAttach(AttachEvent e) {
        super.onAttach(e);
        runChecks();
    }
}