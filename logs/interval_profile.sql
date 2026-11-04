insert into public.interval_profile (id, created_at, description, mqtt_deadband, mqtt_publish_interval_ms, name, ua_sampling_interval_ms, updated_at)
values  (1, '2026-09-22 19:53:49.936626', 'Быстрые сигналы (аварии, токовые защиты)', null, null, 'FAST_250MS', 250, '2026-09-22 19:53:49.936626'),
        (2, '2026-09-22 19:53:50.069356', 'Обычные технологические параметры', null, null, 'NORMAL_1S', 1000, '2026-09-22 19:53:50.069356'),
        (3, '2026-09-22 19:53:50.078789', 'Медленные параметры (уровни, температуры)', null, null, 'SLOW_10S', 10000, '2026-09-22 19:53:50.078789');