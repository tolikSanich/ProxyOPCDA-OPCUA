package com.opcproxy.config;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Service;

/**
 * Перезагрузка приложения: штатное закрытие контекста (код 100) + выход из JVM.
 * ВАЖНО: автоперезапуск возможен только под сервис-менеджером
 * (NSSM/Windows-сервис, systemd, spring-boot:run в IDE перезапустит run-конфигурацию
 * только вручную). При «голом» java -jar процесс завершится — это документировано
 * в UI-предупреждении кнопки.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class AppRestartService {

    private final ApplicationContext context;

    public void restart() {
        log.warn("Restart requested by admin: graceful shutdown (exit code 100)");
        Thread.ofVirtual().name("app-restart").start(() -> {
            try { Thread.sleep(500); }              // дать HTTP-ответу уйти
            catch (InterruptedException ignore) { }
            int code = SpringApplication.exit(context, () -> 100);
            System.exit(code);
        });
    }
}