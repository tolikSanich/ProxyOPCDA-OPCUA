package com.opcproxy.config;

import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Configuration;

/**
 * Глобальная конфигурация j-Interop/Utgard.
 *
 * <p>rpc.socketTimeout — системное свойство: Utgard Server.connect() читает его
 * через Integer.getInteger и применяет к сессии (session.setGlobalSocketTimeout).
 * Без него чтение на мёртвом сервере блокируется навсегда; с ним — отказ через
 * N мс, который штатно обрабатывается карантином и reconnect.
 */
@Slf4j
@Configuration
public class JInteropConfig {

    @Value("${app.opcda.socket-timeout-ms:15000}")
    private int socketTimeoutMs;

    @PostConstruct
    public void configure() {
        System.setProperty("rpc.socketTimeout", String.valueOf(socketTimeoutMs));
        System.setProperty("java.net.preferIPv4Stack", "true");
        log.info("j-Interop configured: rpc.socketTimeout={} ms, preferIPv4Stack=true. "
                        + "NTLM signing/sealing is applied by patched JIComServer (session security).",
                socketTimeoutMs);
    }
}