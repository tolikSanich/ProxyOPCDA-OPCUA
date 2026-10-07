# Инструкция по развёртыванию и эксплуатации OPC DA → UA Proxy Gateway
(ТЗ §10 «Состав поставки», ред. 5.0)

## 1. Состав поставки
- `opc-da-ua-gateway-1.0.0-exec.jar` — исполняемый jar (classifier exec);
- `application.yml` — шаблон конфигурации (секреты — ТОЛЬКО через env);
- `docs/DEPLOYMENT.md` — этот документ;
- CSV-шаблоны (серверы/теги) — скачиваются из UI: Import/Export → Download template;
- Резервная копия БД-конфигурации — `pg_dump -Fc opc_proxy_db > config-backup.dump`.

## 2. Требования к среде
| Компонент | Требование |
|---|---|
| ОС шлюза | Windows 10/11, Server 2016+ (Linux — ограниченный режим, discovery выключен, T-18) |
| Java | 21 LTS (`java -version`) |
| БД | PostgreSQL 18 (схема — Flyway, приложения достаточно роли owner БД) |
| Сеть | TCP: 5432 (БД), 8080 (UI/REST), 4840 (OPC UA), 1883 (MQTT, опц.); к DA-хостам: 135 + динамический диапазон RPC |

## 3. База данных
1. Создать БД: `CREATE DATABASE opc_proxy_db ENCODING 'UTF8';`
2. Схема создаётся Flyway автоматически при первом старте (V1 baseline, V2 индексы...).
3. Восстановление конфигурации: `pg_restore -d opc_proxy_db config-backup.dump`.

## 4. Секреты (env — единственный канал)
| Переменная | Назначение |
|---|---|
| `JASYPT_MASTER_PASSWORD` | ОБЯЗАТЕЛЬНА. Мастер-ключ ENC-паролей подключений/учёток. Потеря = пересоздание всех паролей |
| `OPCUA_USERNAME` / `OPCUA_PASSWORD` | UA-аутентификация (если аноним отключён) |
| `MQTT_*` (`ENABLED`, `BROKER`, ...) | MQTT; `MQTT_EMBEDDED_*` — встроенный брокер |
| `APP_RESTART_MODE`* | `exit` (прод, подъём через NSSM) / `inproc` (только DEV) |

## 5. Настройка DCOM на целевом OPC DA-сервере
1. Учётка из справочника UserOpc существует на хосте (локальная/доменная), пароль без истечения.
2. `dcomcnfg` → Component Services → My Computer → Properties → COM Security:
    - Launch and Activation Permissions → добавить учётку: **Remote Launch, Remote Activation**;
    - Access Permissions → **Remote Access**.
3. `dcomcnfg` → DCOM Config → <DA-сервер> → Properties: Identity = «This user» (та же учётка); Security — те же права.
4. Файрвол: TCP 135 + диапазон динамических RPC-портов (рекомендуется ограничить диапазон в реестре и открыть только его).
5. OPC Core Components (OPCEnum) — нужен только для discovery; подключение по `ProgID\{CLSID}` (И-18) работает без SMB-чтения реестра.
6. Диагностика: UI → Test Connection — сообщение человекочитаемое (коды 0x80070005, «Class not registered» и т.п. расшифрованы).

## 6. Установка как Windows-службы (NSSM)
    nssm install OPCGateway "C:\jdk-21\bin\java.exe" "-jar C:\gateway\opc-da-ua-gateway-1.0.0-exec.jar"
    nssm set OPCGateway AppDirectory C:\gateway
    nssm set OPCGateway AppEnvironmentExtra JASYPT_MASTER_PASSWORD=<...>
    nssm set OPCGateway AppStdout C:\gateway\logs\service-out.log
    nssm set OPCGateway AppStderr C:\gateway\logs\service-err.log
    nssm set OPCGateway AppRotateFiles 1
    nssm set OPCGateway AppExit Default Restart
    nssm start OPCGateway

`AppExit=Restart` — обязателен при `APP_RESTART_MODE=exit`: Settings → Restart
завершает процесс с кодом 100, NSSM поднимает его обратно (ТЗ §5.9).
Режим `inproc` — только DEV/IDE (static-состояние j-Interop при частых рестартах).

## 7. MQTT: встроенный брокер (стенд) vs внешний (прод)
Синтаксис ключей совместим с Mosquitto — миграция без изменения семантики:

| Шлюз (yml / Settings) | mosquitto.conf |
|---|---|
| `app.mqtt.embedded.port` (по умолчанию 1883) | `port 1883` |
| встроенный bind `127.0.0.1` | `listener 1883 127.0.0.1` |
| `require-auth` false/true | `allow_anonymous false/true` |
| логин/пароль публикатора | `password_file` (формат `user:sha256(pwd)` — совпадает) |

ПРОД: встроенный брокер выключен (`MQTT_EMBEDDED_ENABLED:false`), ставится
Mosquitto как служба; шлюз указывает на него (`MQTT_BROKER`).
Встроенный брокер — без персистентности: рестарт шлюза очищает сессии/retained.

## 8. Первый запуск
1. Старт → в логе: Flyway `Successfully applied N migrations`.
2. UI: `admin/admin` → система потребует смену пароля (forcePasswordChange).
3. Сертификат OPC UA генерируется автоматически (`pki/server.der|pfx`); клиенты (UaExpert) доверяют новому сертификату один раз.
4. Settings → OPC UA: политики/порт — применяются рестартом (Settings → Restart).

## 9. Эксплуатационный чек-лист (после установки)
- [ ] `GET http://<host>:8080/actuator/health` → `{"status":"UP"}` (без кредов);
- [ ] UI: подключения CONNECTED, теги Good; ServerStatus-узлы в UaExpert честные;
- [ ] `GET /actuator/prometheus` — под BASIC ADMIN (мониторинг);
- [ ] Logs: ротация 20 МБ / 30 дней / 2 ГБ суммарно (§7.4);
- [ ] Settings → Restart: служба возвращается (NSSM) за ~20–30 с;
- [ ] После конфигурирования: `pg_dump -Fc opc_proxy_db` — бэкап приложить к документации;