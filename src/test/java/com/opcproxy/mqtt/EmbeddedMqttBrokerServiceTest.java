package com.opcproxy.mqtt;

import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttConnectOptions;
import org.eclipse.paho.client.mqttv3.MqttException;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Приёмка встроенного брокера: старт → подписка → публикация → доставка → стоп.
 * Spring-контекст не нужен: сервис собирается вручную (applier не используется
 * при прямом вызове start(), передаём null).
 *
 * <p>Изоляция хранилища: каждый тест получает свой каталог как data_path.
 * Без этого Moquette писал H2 в общий "data/moquette_store.h2" — при запущенном
 * шлюзе файл залочен, и тесты падали на assertTrue(isRunning()).
 *
 * <p>CleanupMode.NEVER: Moquette после stopServer() не отпускает
 * checkpoint.properties (handle H2/segmented-queue). Windows не удаляет
 * открытые файлы, и штатная уборка @TempDir роняла тест УЖЕ после успешных
 * ассертов ("Failed to close extension context"). Убираем сами, best-effort:
 * что освободилось — удалится, что залипло — останется в %TEMP% (чистит ОС).
 */
class EmbeddedMqttBrokerServiceTest {

    @TempDir(cleanup = CleanupMode.NEVER)
    Path storeDir;

    private EmbeddedMqttBrokerService broker;
    private int port;

    /** Свободный порт + собственный каталог H2 — не пересекаемся ни с чем. */
    private MqttProperties props() throws IOException {
        try (ServerSocket s = new ServerSocket(0)) {
            port = s.getLocalPort();
        }
        MqttProperties props = new MqttProperties();
        props.getEmbedded().setEnabled(true);
        props.getEmbedded().setPort(port);
        props.getEmbedded().setDataPath(storeDir.toString());
        return props;
    }

    @AfterEach
    void tearDown() {
        if (broker != null) {
            broker.stop();
        }
        deleteQuietly(storeDir);
    }

    /** Уборка без падения теста: занятые файлы пропускаем молча. */
    private static void deleteQuietly(Path root) {
        if (root == null) {
            return;
        }
        try (Stream<Path> walk = Files.walk(root)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignore) {
                    // Moquette держит checkpoint.properties — не наша ошибка
                }
            });
        } catch (IOException ignore) {
            // каталог уже удалён или недоступен — на результат теста не влияет
        }
    }

    /** Фича B: аноним — отказ, креды публикатора — успех. */
    @Test
    void authenticationRequiredRejectsAnonymousAndAcceptsCredentials() throws Exception {
        MqttProperties p = props();
        p.getEmbedded().setRequireAuth(true);
        p.setUsername("gateway");
        p.setPassword("secret");
        broker = new EmbeddedMqttBrokerService(p, null, null);
        broker.start();
        assertTrue(broker.isRunning());

        // 1) Аноним — CONNACK-отказ, Paho бросает MqttException
        MqttClient anon = new MqttClient("tcp://127.0.0.1:" + port, "anon-client",
                new MemoryPersistence());
        assertThrows(MqttException.class, anon::connect);
        anon.close();

        // 2) Креды публикатора — успех + попадание в listClients (фича C)
        MqttClient ok = new MqttClient("tcp://127.0.0.1:" + port, "auth-client",
                new MemoryPersistence());
        MqttConnectOptions opts = new MqttConnectOptions();
        opts.setUserName("gateway");
        opts.setPassword("secret".toCharArray());
        ok.connect(opts);
        assertTrue(ok.isConnected());
        assertEquals(1, broker.listClients().size());
        ok.disconnect();
        ok.close();
    }

    /** Фича B: requireAuth без кредов — fail-closed, брокер не стартует. */
    @Test
    void requireAuthWithoutCredentialsFailsClosed() throws Exception {
        MqttProperties p = props();
        p.getEmbedded().setRequireAuth(true);   // креды публикатора НЕ задаём
        broker = new EmbeddedMqttBrokerService(p, null, null);
        broker.start();
        assertFalse(broker.isRunning(), "fail-closed: без кредов брокер не стартует");
        assertTrue(broker.listClients().isEmpty());
    }

    @Test
    void startPublishSubscribeStop() throws Exception {
        broker = new EmbeddedMqttBrokerService(props(), null, null);
        broker.start();
        assertTrue(broker.isRunning(), "брокер должен подняться");

        MqttClient client = new MqttClient("tcp://127.0.0.1:" + port, "test-client");
        client.connect();
        assertTrue(broker.getClientCount() >= 1, "клиент должен быть в listConnectedClients");

        AtomicInteger received = new AtomicInteger();
        client.subscribe("gateway/#", (t, m) -> received.incrementAndGet());
        client.publish("gateway/test/t1", new MqttMessage("hello".getBytes()));

        // Poll-await без awaitility: до 5 с на доставку
        for (int i = 0; i < 50 && received.get() == 0; i++) {
            Thread.sleep(100);
        }
        assertEquals(1, received.get(), "подписчик должен получить сообщение");
        assertTrue(broker.getPublishedCount() >= 1, "счётчик перехватчика должен расти");

        client.disconnect();
        client.close();

        broker.stop();
        assertFalse(broker.isRunning(), "брокер должен остановиться");
    }

    @Test
    void doubleStartAndStopAreIdempotent() throws Exception {
        broker = new EmbeddedMqttBrokerService(props(), null, null);
        broker.start();
        broker.start();               // повтор — no-op
        assertTrue(broker.isRunning());
        broker.stop();
        broker.stop();                // повтор — no-op
        assertFalse(broker.isRunning());
    }
}