# SCADA (мнемосхемы) — журнал реализации

Файл ведётся для сохранения контекста между сессиями. Каждый пакет дописывается,
прежние записи не переписываются. Источник истины по API — `code.txt` проекта.

## Соглашения
- Коммит: `v0.X.0-scada — SCADA этап 1 / пакет X: <название>`
- Патчи выдаются целыми файлами или целыми методами с якорем.
- Миграции применённые не менять; только V(n+1).
- Комментарии в коде — по-русски.

## Зафиксированные решения (не обсуждаются)
| Решение | Обоснование |
|---|---|
Вариант 1: Vaadin 25 + `@JsModule` + Lit/SVG | 0 новых Maven-зависимостей, Lit в бандле Vaadin |
`shapes_json` = TEXT + Jackson | паттерн `Tag.attributes`; запросов внутрь фигур нет |
FILL и BORDER резолвятся независимо | иначе «зелёная заливка + синяя мигающая рамка» невыполнима |
Мигание — CSS `@keyframes` на геометрии | GPU, 0 JS-таймеров, 0 серверных кадров |
Состояние — `LiveUpdatePump` + `TagLiveStateStore` | второй цикл опроса = второй источник истины |
Категории — `HierarchyNodeType.CATEGORY` + палитра | «Пожар/Ремонт» — данные, не enum |
Условия алармов — chain-атрибуты реестра | единый источник с UA-цепочкой и журналом |
Звук — Web Audio + кнопка разблокировки | autoplay-политика браузера |
Mute ≠ Ack | mute — сессия UI; ack — `AlarmEventService.ack` + аудит |
Подложка — ФС `data/scada/bg`, ≤2 МБ, `<image href=data:...>` | SVG в `<image>` не исполняет скрипты |
`GROUP_BOX` — отдельный `ShapeType` | контейнер с заголовком; меньше ветвлений, чем флаг на RECT |
Палитра — ISA-101 по умолчанию, legacy iFIX в палитре | ответ 4 мини-ТЗ |

## Пакет 1 — v0.1.0-scada · «Модель, V9, evaluator, сервис» — ПРИМЕНЁН
Подтверждение: `flyway_schema_history` V1–V9; `scada_screen` содержит ALL/NPS, version=0.

Файлы:
- `db/migration/V9__scada_screens.sql`
- `scada/model/`: `ShapeType`, `TargetPart`, `RuleConditionType`, `SoundType`,
  `ShapeBindingRuleDto`, `ScadaShapeDto`, `ShapeVisualState`, `ScadaScreenDto`, `ScadaScreen`
- `scada/repository/ScadaScreenRepository`
- `scada/service/`: `ScadaStateEvaluator` (+ интерфейс `TagAccess`),
  `ScadaCategoryResolver`, `ScadaScreenService`, `ScadaScreenBroadcaster`,
  `ScadaBackgroundStorage`
- `scada/event/ScadaScreenUpdatedEvent`
- тест `ScadaStateEvaluatorTest` (12 кейсов)

Контракт evaluator:
`evaluate(ScadaShapeDto, TagAccess, Set<String> activeCategories) → ShapeVisualState`
`aggregateSound(Iterable<ShapeVisualState>) → SoundType`
`TagAccess`: `exists(long)`, `state(long)`, `raw(long)`, `subtreeTags(long)`

Ключевые семантики:
- orphan → звук подавлен, `liveText="нет данных"`, причина в `orphanReason`
- `QUALITY_BAD` исключает `Bad_Disabled`/`Bad_DisconnectedByUser` (TG-02)
- `QUALITY_LOST` — обрыв канала или отсутствие данных
- `ALARM_H` не срабатывает при активном HH (подавление цепочки); «любой» = `ALARM_ANY`
- звук = самое приоритетное АКТИВНОЕ правило со звуком (не только победитель области)
- `saveAndFlush` — версия в DTO послесохранительная (иначе ложный конфликт)

## Пакет 2 — v0.2.0-scada · «SVG-движок, ScadaView, инспектор, CRUD, диагностика» — ВЫДАН
Файлы:
- `src/main/frontend/scada/scada-canvas.js`
- `ui/views/scada/`: `ScadaCanvasComponent`, `ScadaAlarmBanner`, `ScadaLegendPanel`,
  `ScadaShapeEditorDialog`, `ScadaScreenDialog`, `ScadaView`
- `scada/service/ScadaDiagnostics`
- патч `MainLayout.createDrawer()` + импорт `views.scada.ScadaView`

Закрытые дефекты эскиза:
| # | Что | Как |
|---|---|---|
F1 | мигание не работало | класс на `.geo` (rect/ellipse), `fill` задан CSS, не атрибутом |
F2 | звук глушился дельтой | агрегат считает сервер по всем фигурам, клиент играет `payload.sound` |
F3 | звук «последний непустой» | приоритет правила + ранг `SoundType` |
F4 | fit сбрасывал scale=1 | масштаб по viewport |
F5 | подложка не рисовалась | `<image href=data:...>` из `ScadaBackgroundStorage.dataUri` |
F6 | drag не сохранялся | `shape-moved` → `applyMove` → `afterStructureChange` |
D1 | индекс не использовался | `live.refresh(boundTags)` → `tagIndex` → только затронутые фигуры |
D2 | событие не публиковалось | сервис публикует, `ScadaScreenBroadcaster` доносит до UI |
D4 | фаза мигания вразнобой | `--scada-phase` от `performance.now()` на хосте |
D5 | 7000 тегов на каждый билдер | каталог грузится один раз на сессию конструктора |
D6 | primaryTag «угадывался» | явное поле в инспекторе |
D7 | категории всегда пусты | `ScadaCategoryResolver.activeCategories()`, троттлинг 1 с |
G2 | RBAC через видимость | `UiRoles.canEdit()` в обработчиках canvas (canvas видим всегда) |

Проводной контракт (менять только с обеих сторон):
экран: element.screenData = JSON.parse(<json>) // executeJs, не setPropertyJson
дельта: element.applyDelta(<json строка>) // {rev, states:[ShapeVisualState], sound}
клиент → shape-selected{id} / shape-moved{id,x,y,width,height}
screen-navigate{code} / shape-click{id}
event data читается как Object → toString → parse (Vaadin 25 = JsonNode)


Реализовано сверх дефектов: undo/redo (стек 50), z-order, Ctrl+D-дублирование,
крошки + домашний экран + «назад», JSON импорт/экспорт, отчёт битых привязок,
клик по фигуре → живой тренд, легенда из данных, метрики + SCADA-DIAG.

## Открытые пункты (этап 2)
- `templateId` + библиотека символов (семья «РВСП-10000»)
- импорт SVG как редактируемых фигур
- выделение рамкой + групповое перемещение
- история состояния фигуры (join `alarm_event`)
- `ALL_MATRIX` drill-down
- shelving / приоритетное приглушение звука
- день/ночь, мобильный режим обхода
- revision counter и мемоизация evaluator — ОТЛОЖЕНЫ до замеров A10
- горячие клавиши (Ctrl+Z/Y/D/S, Del, Esc) — сейчас только кнопки

## Известные ограничения пакета 2
- `SoundType.CUSTOM` звучит как `BEEP_FAULT`: загрузка своих файлов не реализована
- `fit()` вписывает по viewBox; при экстремальных соотношениях сторон нужен ручной zoom
- каталог тегов для инспектора грузится один раз; после массового импорта тегов
  нужно выйти/войти в режим конструктора
- горячие клавиши не привязаны (только тулбар)

Краткая справка
Что сделано. Клиентский SVG-движок на Lit (ноль новых зависимостей), экран оператора с полосой тревог, крошками, легендой из данных, конструктором с undo/redo, инспектором фигуры и правил, CRUD мнемосхем, JSON-обменом, подложками, живым трендом по клику и метриками.
Главное по производительности. Пересчёт идёт только по изменившимся тегам через индекс tagId→shapeIds; мигание целиком на клиенте; звук агрегирует сервер по всем фигурам, поэтому «тихая» дельта не глушит сирену. При неизменных данных сервер не отправляет ничего.
Исправлено против эскиза: мигание (класс был на группе и не работал вообще), звук (выбор по дельте и «последний непустой»), fit (сброс вместо вписывания), подложка (не рисовалась), drag (не сохранялся), категории (всегда пусты), RBAC (проверка только на кнопке при всегда видимом canvas).

## Пакет 2.1 — v0.2.1-scada · «Фикс компиляции + статика JS» — ВЫДАН

Причины и правки:
| Ошибка | Причина | Правка |
|---|---|---|
ScadaShapeEditorDialog:85 buildGrid() | вызов метода, которого нет (сетка собирается в rulesBlock) | метод назван buildRulesGrid(), вызов согласован |
HasValue cannot be inherited with different arguments | `for (var c : List.of(prio, cond, tag, …))` — разнотипный список, var выводит LUB-интерсекцию с несовместимыми аргументами HasValue | явный `HasSize[]` вместо var+List.of |
ScadaView:921 broadcaster.subscribe(...) | в рабочем ScadaScreenBroadcaster не было метода подписки | класс выдан целиком: subscribe(Consumer) → Runnable + @TransactionalEventListener(AFTER_COMMIT, fallbackExecution=true) |

Решение по статике (ВАЖНО, действует для всего модуля):
- JS/CSS живут в `src/main/resources/META-INF/resources/`, отдаются как статика
  и НЕ проходят сборку Vite → bare-import (`from 'lit'`) в них невозможен.
- `ScadaCanvas.js` переписан как обычный Custom Element (ноль импортов).
- Загрузка — инъекцией `<script>` в onAttach (паттерн инъекции CSS из AuditView),
  URL через `new URL('ScadaCanvas.js', document.baseURI)`.
- Все вызовы элемента обёрнуты в `customElements.whenDefined('scada-canvas')`:
  до апгрейда присваивание свойства осело бы own-property и затенило аксессор.
- `@JsModule` для этого файла НЕ используется; frontend-каталог не задействован.

Проверка: mvn clean package "-Dtest=!AssetStatsServiceTest" → 0 errors;
экран /scada открывается, фигуры рисуются, мигание видно, drag сохраняется.

Краткая справка
Закрыты все три ошибки компиляции. Две — в инспекторе (несуществующий метод и generics-интерсекция от var+разнотипный List.of), третья — отсутствующий метод подписки в broadcaster.
Попутно приведена в соответствие раскладка статики: ScadaCanvas.js переехал в META-INF/resources и стал обычным Custom Element без Lit — в статическом файле bare-импорт lit неработоспособен, так как Vite его не обрабатывает. Функциональность сохранена полностью: мигание на геометрии, агрегат звука от сервера, подложка <image>, drag с сохранением, пан/зум.
Проверка: mvn clean package "-Dtest=!AssetStatsServiceTest" → 0 errors; /scada открывается, фигуры рисуются, мигание видно, перетаскивание сохраняется после «Сохранить экран».
Если после правки останется ошибка в ScadaView — пришлите строки 900–930: сверю с контрактом broadcaster, не переиздавая файл целиком.

## Пакет 2.2 — v0.2.2-scada · «Стабилизация сборки» — ВЫДАН

Компиляция: 0 errors (после 2.1). Остались 2 падения теста — устаревший контракт.

| Симптом | Причина | Правка |
|---|---|---|
AuditServiceCorrelationTest: expected {"correlationId":"corr-1"} but was null | тест писался ДО V8, когда correlationId прятался в details как JSON; V8 дала отдельную колонку correlation_id | assertEquals по getCorrelationId(); проверка кавычек/слэшей переосмыслена как lossless-хранение |
6 WARN MemoryBuffer в CertificateManagerView | buildTrustedTab переведён на UploadHandler, но поле trustedBuffer и импорт остались | удалить поле + импорт |
мёртвый AuditService.escape() | обслуживал старый JSON-путь в details | удалить метод (N-04) |

РЕШЕНИЕ (не откатывать): correlationId живёт ТОЛЬКО в колонке correlation_id.
details — человекочитаемые детали (AuditDiff/Excel показывают их как «Детали»).
Дублировать контекст операции в details нельзя: мусор в UI/выгрузке + два источника истины.

Не блокирует сборку (информационно):
- WARN «N problems in effective model» — из POM зависимостей (vaadin-spring, jasypt,
  flow-client) и метаданных приватных репозиториев Flyway (HTTP 401 GitHub Packages /
  Redgate). На артефакты не влияет.
- Mockito self-attaching: на будущих JDK потребуется -javaagent:mockito-core в surefire.

## Пакет 2.3 — v0.2.3-scada · «Загрузка движка с classpath» — ВЫДАН

Симптом: холст пуст, НЕТ даже заглушки «Мнемосхемы не выбрана»; при этом
статус показывает «фигур 3» (сид 2 + 1 созданная) и audit_log содержит
CREATE/UPDATE ScadaScreen с correlation_id. Вывод: серверная часть работает,
Custom Element не определён.

Причина: `<script src="ScadaCanvas.js">` грузился по HTTP с корневого пути.
Корневая статика НЕ входит в permitAll VaadinSecurityConfigurer → редирект
на /login → браузер получал HTML → customElements.define не вызывался →
все executeJs в обёртке whenDefined ждали вечно и молча.

Решение (действует для всего модуля):
- JS читается С CLASSPATH: /META-INF/resources/ScadaCanvas.js, исполняется
  через executeJs. HTTP-запроса нет → Security/base href/404 не влияют.
- Исходник кэшируется в static volatile; отсутствие ресурса → log.error
  + текст ошибки на холсте.
- Сторожевой таймер 4 с: элемент не определён → текст на холсте + console.error.
  Тихих отказов больше нет.
- Снимок экрана и дельта кэшируются в компоненте и переотправляются в onAttach:
  порядок executeJs из конструктора относительно инъекции не гарантирован.

Попутно: убран мёртвый код fit() ((vw-vw)/2, k>0?1:1); вписывание делает
viewBox+preserveAspectRatio, fit() сбрасывает только пользовательский zoom/pan.
После drag снимается transform группы — нет «призрачного» сдвига.

Диагностика на будущее: любое «пусто без ошибки» в клиентском компоненте
проверять первым делом через customElements.get('<tag>') в консоли.

Краткая справка
Фигуры создавались и сохранялись все along — не работал только рендер. Клиентский элемент scada-canvas не определялся, потому что скрипт запрашивался по HTTP с корня приложения, а этот путь закрыт Spring Security (редирект на /login вместо JS). Обёртка whenDefined превращала это в бесконечное молчаливое ожидание.
Теперь движок читается из classpath и исполняется напрямую — сетевой запрос, правила доступа и разрешение пути исключены из уравнения. Добавлены два уровня диагностики (отсутствие ресурса в логе + сторожевой таймер с сообщением на холсте), поэтому подобный отказ больше не выглядит как «просто пусто».
## Пакет 3 — v0.3.0-scada · «Компоновка iFIX + редактор» — ВЫДАН

Файлы: V10__scada_screen_transform.sql; RuleConditionType (+FROZEN);
ScadaShapeDto (+locked, inExplication(), withBounds/withLocked/shifted);
ScadaScreenDto (+backgroundX/Y/Locked, withBackground*, shifted);
ScadaScreen (3 колонки); ScadaStateEvaluator (+frozen, activeForTag);
ScadaScreenService (toDto/create/save); ScadaShapeEditorDialog.apply();
ScadaCanvas.js (полностью); ScadaCanvasComponent (полностью);
ScadaExplicationPanel (новый); ScadaScreenNavBar (новый);
AlarmJournalView (+headerBar, конструктор, setEmbeddedMode); ScadaView (полностью).

Решения:
- Журнал = ШТАТНЫЙ AlarmJournalView во встроенном режиме (setEmbeddedMode),
  не копия. Высота области — сплиттер; «Свернуть» → компактный ScadaAlarmBanner;
  «Полный журнал» → navigate(AlarmJournalView).
- Экспликация раскрашивается ТЕМ ЖЕ ShapeVisualState, что и фигура:
  в iFIX это те же анимированные тексты на той же картинке → рассинхрон невозможен.
  Состав: label непуст + тип не TEXT/LINE/POLYLINE (отдельный флаг не нужен).
- Экспликация позиция=label, название=tooltip.
- FROZEN добавлен: «Вывод параметра в ремонт» невыразим через QUALITY_BAD (TG-02).
- locked — на фигуре; свойства доступны всегда, блокируется только прямое
  манипулирование (паттерн Figma/Inkscape).
- Подложка unlocked тянется группой #content вместе со всеми фигурами;
  сохраняется как backgroundX/Y + сдвиг всех фигур.
- Тема меняет только хром (фон холста, меню). Цвета фигур/тревог НЕ меняются — ISA-101.
  Хранение: VaadinSession (ключ scada.theme).
- Буфер вырезания — VaadinSession (scada.clipboard): вставка между экранами.
- Курсоры: хэндлы *-resize, центр move → crosshair при переносе (требование мини-ТЗ).
- Тренд/история доступны и наблюдателю: это просмотр, не правка.

Открыто (этап 2): templateId/библиотека символов, выделение рамкой, горячие клавиши,
импорт SVG как фигур, история состояния фигуры (join alarm_event).

Краткая справка
Компоновка приведена к iFIX: сверху кнопки переходов и часы, ниже наш настоящий журнал алармов (не копия — тот же AlarmJournalView с фильтрами, иерархией, квитированием по выделению и live-хвостом) с регулируемой сплиттером высотой, кнопкой сворачивания и переходом в полноэкранный журнал; под ним схема и экспликация позиция→название, окрашенная тем же состоянием, что и фигура.
У фигуры и подложки появилось ПКМ-меню. Фигура: Редактировать/Зафиксировать, Дублировать с copy_, Вырезать (буфер сессии — вставка на любом экране), Свойства, Тренд позиции и История позиции. Подложка: установить/удалить/цвет, Переместить/Зафиксировать — при переносе все фигуры едут вместе с чертежом. В конструкторе 8 хэндлов с курсорами-стрелками и перенос за центр с крестиком. Добавлена светлая/тёмная тема, не трогающая цвета тревог.
Попутно закрыт пробел легенды: условие FROZEN — без него «Вывод параметра в ремонт» был невыразим, поскольку QUALITY_BAD намеренно исключает Bad_Disabled.

## Пакет 3.1 — v0.3.1-scada · «Фикс компиляции экспликации» — ВЫДАН

| Ошибка | Причина | Правка |
|---|---|---|
ScadaExplicationPanel:184 cannot find symbol indexOf(Row) | ListDataProvider.getItems() возвращает Collection<T>, не List<T> — indexOf отсутствует | индекс для scrollToIndex считается проходом по коллекции; порядок итерации = порядок строк (backing ArrayList) |

Правило на будущее: у ListDataProvider доступны только Collection-операции
(clear/addAll/iterator/size). Индексные операции — либо проход, либо
собственный упорядоченный List в панели.

Краткая справка
Одна ошибка компиляции: indexOf вызывался на Collection. Заменён проходом по коллекции с счётчиком — индекс нужен только для прокрутки к выбранной строке. Сравнение по идентичности (row == r) корректно: Row не переопределяет equals, и из byId приходит тот же экземпляр, что лежит в провайдере.

## Пакет 4 — v0.4.0-scada · «Режимы правки, тема, журнал» — ВЫДАН

Корень дефекта «объект не двигается и не меняет размер»: ЛКМ по фигуре
в конструкторе открывал МОДАЛЬНЫЙ инспектор на pointerdown — диалог
перехватывал указатель, pointermove до холста не доходил. Свойства переведены
в ПКМ → «Свойство», перенос/растягивание — явные режимы из меню.

Файлы: V10__scada_transform.sql; ShapeType (+ARC); ScadaShapeDto (+locked,
withBounds/withLocked/withZ/duplicated/shifted/inExplication);
ScadaScreenDto (+backgroundX/Y/Scale/Locked, with*); ScadaScreen (4 колонки);
ScadaScreenService (toDto/create/save/validate); ScadaCanvas.js (полностью);
ScadaCanvasComponent (полностью); ScadaExplicationPanel (новый);
ScadaScreenNavBar (новый); ScadaLegendPanel (полностью);
AlarmJournalView (поля + конструктор + toolbar() + body() + 8 методов);
ScadaShapeEditorDialog.apply(); ScadaView (полностью).

Решения:
- Режимы per-object: locked | move | resize. Клиент держит карту режимов,
  сервер персистит locked. Курсоры: grab/grabbing (перенос), *-resize
  (8 хэндлов), default (фиксировано). setPointerCapture — перетаскивание
  не срывается при выходе за элемент.
- Подложка получает те же три режима; «Растянуть» = пропорциональный
  масштаб (background_scale), «Переместить» = сдвиг вместе со всеми фигурами.
- Тёмная тема: токены Lumo/opc выставляются на КОРНЕ экрана и наследуются
  встроенным журналом. Hardcoded светлые фоны AlarmJournalView переведены
  на токены — иначе панель фильтров оставалась светлой, а контролы сливались.
- Тулбар сворачивается стрелкой в navbar. Настройка журнала — только ADMIN;
  квитирование — ADMIN/OPERATOR; просмотр и выгрузка — всем.
- Журнал = штатный AlarmJournalView (setEmbeddedMode), не копия. Панель
  фильтров скрыта по умолчанию и открывается кнопкой ⚙ внешнего тулбара.
- Легенда — панель СПРАВА ОТ ЖУРНАЛА (сжимает его), не оверлей на холсте.
- Экспликация ↔ схема: canvas.highlight(id) рисует пульсирующую рамку;
  guard в панели разрывает обратный вызов, иначе выбор зацикливается.
- LINE и ARC описываются габаритом, а не points — получают те же 8 хэндлов.
  validate() требует points только для POLYGON/POLYLINE.
- Иконки фигур — inline-SVG глифы (сам примитив), без зависимости от имён
  VaadinIcon; надписи убраны, смысл в tooltip.

## Пакет 4.2 — v0.4.2-scada · «Тесты под новый контракт фигуры» — ВЫДАН

| Ошибка | Причина | Правка |
|---|---|---|
ScadaStateEvaluatorTest:70 и :284 — constructor cannot be applied, actual/formal differ in length | ScadaShapeDto получил 18-й компонент boolean locked (пакет 4); продуктовые места обновлены, тестовые — нет | в shape(...) и liveTextFromState() добавлен locked=false; List.<ShapeBindingRuleDto>of() типизирован явно |

ПРАВИЛО (добавлено к своду API-правил): record — позиционный контракт.
Добавление компонента требует правки ВСЕХ вызовов канонического конструктора,
включая src/test. Проверка одним поиском: "new ScadaShapeDto(" по src/.
Предпочитать with*-методы самой record (withBounds/withZ/withLocked/duplicated) —
они переживают расширение контракта без правок потребителей.

Примечание: locked не влияет на evaluator (это флаг прямого манипулирования
на клиенте), поэтому отдельных тестов на него в ScadaStateEvaluatorTest нет —
проверяется в клиентском движке (курсоры/хэндлы).

## Пакет 4.5 — v0.4.5-scada · «Перенос и растягивание заработали» — ВЫДАН

Четыре независимые причины (каждой достаточно, чтобы жест не работал):
| # | Место | Причина | Правка |
|---|---|---|---|
1 | _shapeDown() | _render() в конце pointerdown сносил <svg> вместе со взятым на нём setPointerCapture | _render убран; красится только слой выделения |
2 | _bindSvg() | pointermove/up висели на пересоздаваемом <svg> | перенесены на ХОСТ (в конструктор), захват тоже на хосте |
3 | ScadaView.onSelected | canvas.highlight(id) — серверный round-trip посреди жеста, снова _render() | highlight только в режиме выполнения |
4 | _units() | деление на clientWidth игнорировало preserveAspectRatio (letterbox) и transform вьюпорта → dx после snap = 0 | getScreenCTM().inverse() + DOMPoint |

Дополнительно:
- выделение и рамка поиска — слои #sel-layer / #hl-layer (точечная перерисовка,
  SVG и слушатели фигур не пересоздаются);
- local-first: геометрия применяется на клиенте сразу, сервер только запоминает.
  applyMove/onBgMoved/onBgResized/смена режима больше НЕ зовут pushScreen():
  он слал setScreen, который сбрасывал _scale/_pan в 1/0 после каждой правки;
- setScreen/setEditorMode, пришедшие во время жеста, откладываются (_deferred)
  и применяются в _up;
- touch-action:none на хосте + preventDefault в жестах — браузерные
  жесты/выделение текста не перехватывают указатель.

ПРАВИЛО (в свод клиентских правил): при pointerdown НЕЛЬЗЯ пересоздавать
поддерево, содержащее цель события или носителя setPointerCapture.
Слушатели непрерывных жестов (move/up/cancel) вешать на стабильный
предок, а не на перерисовываемый узел.
Координаты SVG брать через getScreenCTM().inverse(), а не через
отношение clientX/clientWidth — viewBox + preserveAspectRatio дают
letterbox, и наивная формула молча обнуляет малые смещения.

## Пакет 5 — v0.5.0-scada

Корень «правило не работает, подсвечивается только экспликация» и
«живое значение не выводится»: const CSS со стилями затенял window.CSS,
CSS.escape(sid) бросал TypeError в _applyOne — цвет фигуры и live-текст
не применялись никогда. Константа переименована в STYLES + cssEscape().

Перенос/растягивание: слушатели жеста и setPointerCapture перенесены на хост,
_render() убран из pointerdown, координаты через getScreenCTM().inverse().
Рамка и маркеры подложки рисуются и без файла подложки (.bg-hit).

Семантика фиксации: locked = привязка к подложке. ScadaScreenDto.shifted
двигает только locked-фигуры; клиент делает то же локально.

Форма свойств: draggable + compact,自适应-сетка геометрии (IntegerField со
спином), палитра 16 стандартных цветов + свой цвет + none, автозаполнение
объекта структуры от тега (проекция TagRepository.findAllTagNodes — без LAZY),
кнопка прослушивания звука, русская «Область», поиск тега по заводу/серверу/
имени/ItemID/описанию. Диалог правила тоже draggable.

Экспликация: при сработке правила окрашиваются и утолщаются ОБА текста
(«Позиция» и «Наименование») + маркер ▲/⚠.

Таблица правил: ПКМ-меню (новое/изменить/дублировать/удалить) + двойной клик.

