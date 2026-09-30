package com.opcproxy.config;

import com.opcproxy.Application;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Service;

/**
 * Перезагрузка приложения (ТЗ §5.9 «Restart»).
 *
 * БАГ-РЕВИЗИЯ (симптом «при перезагрузке сервер уходит в шатдаун»):
 * старый restart() игнорировал app.restart.mode, выполнял SpringApplication.exit()
 * и SpringApplication.run() СИНХРОННО в потоке HTTP-запроса и без keeper-потока.
 * Если новый контекст падал (порт занят и т.п.), в JVM не оставалось non-daemon
 * потоков — процесс молча завершался. restartByExitCode/restartInProcess были
 * мёртвым кодом. Теперь restart() — диспетчер по режиму, inproc идёт на
 * non-daemon keeper-потоке с fail-safe (halt(1) вместо тихой смерти JVM).
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AppRestartService {

    private final ApplicationContext context;

    /** Исходные аргументы командной строки — переживают рестарт (профили, -D). */
    private final ApplicationArguments applicationArguments;

    /** exit | inproc. Дефолт exit — безопасен для прод-поставки. */
    @Value("${app.restart.mode:exit}")
    private String mode;

    /** Для честного текста предупреждения в SettingsView. */
    public String getMode() { return mode; }

    /** ЕДИНСТВЕННАЯ точка входа: диспетчеризация по режиму (раньше игнорировалась). */
    public void restart() {
        if ("inproc".equalsIgnoreCase(mode)) {
            restartInProcess();
        } else {
            restartByExitCode();
        }
    }

    /** ПРОД: код 100 + внешний менеджер (NSSM AppExit=Restart / systemd Restart=on-failure). */
    private void restartByExitCode() {
        log.warn("Restart (mode=exit): graceful shutdown, код 100 — подъём сервис-менеджером");
        Thread.ofVirtual().name("app-restart").start(() -> {
            try { Thread.sleep(500); } catch (InterruptedException ignore) { return; }
            int code = SpringApplication.exit(context, () -> 100);
            System.exit(code);
        });
    }

    /**
     * DEV: пересоздание контекста в той же JVM. Хранитель — ОБЫЧНЫЙ non-daemon поток:
     * после закрытия Tomcat у JVM не остаётся non-daemon потоков, виртуальный поток
     * (всегда daemon) не удержал бы процесс до старта нового контекста.
     * Оговорка: у j-Interop есть static-состояние (карты сессий JISystem); единичные
     * inproc-рестарты безопасны (сессии уничтожаются в @PreDestroy), для прод — exit+NSSM.
     */
    private void restartInProcess() {
        // Порты захватываем ДО закрытия контекста (Environment ещё жив, снимок честнее)
        int webPort = property("server.port", 8080);
        int uaPort  = property("app.opcua.port", 4840);

        Thread keeper = new Thread(null,
                () -> inprocRestartCycle(webPort, uaPort),
                "app-restart-keeper", 0, false);
        keeper.setDaemon(false);                    // держит JVM между контекстами
        keeper.start();
    }

    private void inprocRestartCycle(int webPort, int uaPort) {
        try { Thread.sleep(500); }                 // дать HTTP-ответу уйти
        catch (InterruptedException ignore) { return; }

        log.warn("Restart (inproc): закрываем старый ApplicationContext…");
        try {
            SpringApplication.exit(context, () -> 0);   // graceful: DCOM/MQTT/UA @PreDestroy
        } catch (Throwable t) {
            log.warn("Ошибка при закрытии старого контекста (продолжаем): {}", t.getMessage());
        }

        log.info("Старый контекст закрыт; ждём освобождения портов {}/{}…", webPort, uaPort);
        waitForPortFree("server.port", webPort);
        waitForPortFree("app.opcua.port", uaPort);

        log.info("Подъём нового ApplicationContext (args={})…",
                String.join(" ", applicationArguments.getSourceArgs()));
        try {
            SpringApplication.run(Application.class, applicationArguments.getSourceArgs());
            log.info("Новый ApplicationContext запущен");
        } catch (Throwable t) {
            // fail-safe: старого контекста нет; без явного halt JVM с одними
            // daemon-потоками завершится молча — это и был «шатдаун без причины».
            log.error("❌ Inproc-рестарт НЕ удался: {}", t.getMessage(), t);
            log.error("Завершаем процесс с кодом 1 — подъём сервис-менеджером (NSSM/systemd)");
            Runtime.getRuntime().halt(1);
        }
    }

    private int property(String key, int def) {
        try { return context.getEnvironment().getProperty(key, Integer.class, def); }
        catch (Exception e) { return def; }
    }

    /** Ждём до 30 с, пока порт можно будет забиндить (освобождение Tomcat/OPC UA). */
    private void waitForPortFree(String label, int port) {
        long deadline = System.currentTimeMillis() + 30_000;
        while (System.currentTimeMillis() < deadline) {
            try (java.net.ServerSocket s = new java.net.ServerSocket(port)) {
                return;                            // bind удался — порт свободен
            } catch (java.io.IOException busy) {
                try { Thread.sleep(200); } catch (InterruptedException ignore) { return; }
            }
        }
        log.warn("Порт {} ({}) не освободился за 30 с — старт может упасть", port, label);
    }
}