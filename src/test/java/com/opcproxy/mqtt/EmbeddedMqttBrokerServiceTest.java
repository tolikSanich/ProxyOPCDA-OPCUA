package com.opcproxy.mqtt;

import org.eclipse.paho.client.mqttv3.MqttClient;
import org.eclipse.paho.client.mqttv3.MqttMessage;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Приёмка встроенного брокера: старт → подписка → публикация → доставка → стоп.
 * Spring-контекст не нужен: сервис собирается вручную (applier не используется
 * при прямом вызове start(), передаём null).
 */
class EmbeddedMqttBrokerServiceTest {

    private EmbeddedMqttBrokerService broker;
    private int port;

    private void setUpBroker() throws Exception {
        // Свободный порт — не конфликтуем со стендовыми 1883/8080
        try (var s = new java.net.ServerSocket(0)) {
            port = s.getLocalPort();
        }
        MqttProperties props = new MqttProperties();
        props.getEmbedded().setEnabled(true);
        props.getEmbedded().setPort(port);
        broker = new EmbeddedMqttBrokerService(props, null, null);
    }

    @AfterEach
    void tearDown() {
        if (broker != null) broker.stop();
    }

    /** Фича B: аноним — отказ, креды публикатора — успех. */
    @Test
    void authenticationRequiredRejectsAnonymousAndAcceptsCredentials() throws Exception {
        try (var s = new java.net.ServerSocket(0)) { port = s.getLocalPort(); }
        MqttProperties props = new MqttProperties();
        props.getEmbedded().setEnabled(true);
        props.getEmbedded().setPort(port);
        props.getEmbedded().setRequireAuth(true);
        props.setUsername("gateway");
        props.setPassword("secret");
        broker = new EmbeddedMqttBrokerService(props, null, null);
        broker.start();
        assertTrue(broker.isRunning());

        // 1) Аноним — CONNACK-отказ, Paho бросает MqttException
        var anon = new MqttClient("tcp://127.0.0.1:" + port, "anon-client",
                new org.eclipse.paho.client.mqttv3.persist.MemoryPersistence());
        assertThrows(org.eclipse.paho.client.mqttv3.MqttException.class, anon::connect);
        anon.close();

        // 2) Креды публикатора — успех + попадание в listClients (фича C)
        var ok = new MqttClient("tcp://127.0.0.1:" + port, "auth-client",
                new org.eclipse.paho.client.mqttv3.persist.MemoryPersistence());
        var opts = new org.eclipse.paho.client.mqttv3.MqttConnectOptions();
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
        try (var s = new java.net.ServerSocket(0)) { port = s.getLocalPort(); }
        MqttProperties props = new MqttProperties();
        props.getEmbedded().setEnabled(true);
        props.getEmbedded().setPort(port);
        props.getEmbedded().setRequireAuth(true);   // креды публикатора НЕ задаём
        broker = new EmbeddedMqttBrokerService(props, null, null);
        broker.start();
        assertFalse(broker.isRunning(), "fail-closed: без кредов брокер не стартует");
        assertTrue(broker.listClients().isEmpty());
    }
    @Test
    void startPublishSubscribeStop() throws Exception {
        setUpBroker();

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
        setUpBroker();
        broker.start();
        broker.start();               // повтор — no-op
        assertTrue(broker.isRunning());
        broker.stop();
        broker.stop();                // повтор — no-op
        assertFalse(broker.isRunning());
    }
}