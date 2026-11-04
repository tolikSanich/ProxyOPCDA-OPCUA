package com.opcproxy.config;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Configuration;

/**
 * Глобальная конфигурация старого JInterop/Utgard OPC DA-стека.
 *
 * JInterop 2.1.8 получает часть параметров RPC/NTLM через
 * системные свойства JVM. Настройки должны быть применены
 * до первого создания OPC DA Server/JISession.
 */
@Slf4j
@Configuration
public class JInteropConfig {
    /** Таймаут сокета j-Interop, мс. */
    private static final String SOCKET_TIMEOUT_MS = "15000";

    @PostConstruct
    public void configure() {
        System.setProperty("rpc.socketTimeout", SOCKET_TIMEOUT_MS);

        // ТЗ 5.0 §4 «Java-профили»: java.net.preferIPv4Stack=true.
        // На Windows дефолт JDK практически не мешает; на Linux стек предпочитает
        // IPv6-резолв, а DCOM/RPC-эндпоинты цели — IPv4: без флага первый же
        // вызов к endpoint mapper может упасть «An internal error occurred.
        // [0x8001FFFF]» (лог Linux-прогона 08.10 00:18:40).
        System.setProperty("java.net.preferIPv4Stack", "true");

        log.info("j-Interop configured: rpc.socketTimeout={} ms, preferIPv4Stack=true. "
                        + "NTLM signing/sealing is applied by patched JIComServer (session security).",
                SOCKET_TIMEOUT_MS);
    }
}