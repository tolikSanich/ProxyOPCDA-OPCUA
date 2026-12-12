package com.opcproxy.mqtt.outbox;

import com.opcproxy.mqtt.outbox.MqttOutboxStore.Kind;
import com.opcproxy.mqtt.outbox.MqttOutboxStore.Record;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class MqttOutboxStoreTest {

    @TempDir
    Path tmp;

    private MqttOutboxStore store(long maxBytes, long maxSeg, boolean coalesce) {
        return new MqttOutboxStore(true, tmp.toString(), maxBytes, maxSeg, 1, coalesce);
    }

    private static byte[] body(String s) {
        return s.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void append_peek_ack() {
        var s = store(1 << 20, 1 << 16, false);
        assertTrue(s.append("plant/a", 1, false, body("1"), Kind.VALUE, "a"));
        assertTrue(s.append("plant/b", 1, false, body("2"), Kind.VALUE, "b"));

        List<Record> got = s.peek(10);
        assertEquals(2, got.size());
        assertEquals("plant/a", got.get(0).topic());
        assertEquals("1", new String(got.get(0).payload(), StandardCharsets.UTF_8));

        // peek не двигает курсор
        assertEquals(2, s.peek(10).size());

        s.ack(got.get(1).seq());
        assertTrue(s.peek(10).isEmpty());
        s.close();
    }

    @Test
    void survives_restart() {
        var s1 = store(1 << 20, 1 << 16, false);
        s1.append("plant/a", 1, false, body("v1"), Kind.VALUE, "a");
        s1.append("plant/a", 1, false, body("v2"), Kind.VALUE, "a");
        s1.close();

        var s2 = store(1 << 20, 1 << 16, false);
        List<Record> got = s2.peek(10);
        assertEquals(2, got.size());
        assertEquals("v2", new String(got.get(1).payload(), StandardCharsets.UTF_8));
        s2.close();
    }

    @Test
    void ack_survives_restart_and_removes_segments() {
        var s1 = store(1 << 20, 64, false);
        for (int i = 0; i < 5; i++) {
            s1.append("plant/t" + i, 1, false, body("payload-" + i), Kind.VALUE, "k" + i);
        }
        long last = s1.peek(10).get(4).seq();
        s1.ack(last);
        s1.close();

        var s2 = store(1 << 20, 64, false);
        assertTrue(s2.peek(10).isEmpty(), "подтверждённое не должно вернуться после рестарта");
        s2.append("plant/new", 1, false, body("n"), Kind.VALUE, "n");
        List<Record> got = s2.peek(10);
        assertEquals(1, got.size());
        assertTrue(got.get(0).seq() > last, "seq не должен откатываться ниже курсора");
        s2.close();
    }

    @Test
    void bounds_drop_oldest() throws Exception {
        // Лимиты не ниже жёсткого минимума хранилища (maxBytes ≥ 64К, сегмент ≥ 4К).
        // Записей делаем заведомо больше лимита, чтобы гарантировать вытеснение.
        var s = store(64 * 1024, 4 * 1024, false);
        byte[] payload = body("x".repeat(200));   // ~200+ байт на запись
        for (int i = 0; i < 2000; i++) {
            s.append("plant/x", 0, false, payload, Kind.VALUE, "x");
        }
        var st = s.stats();
        assertTrue(st.dropped() > 0, "старейшие записи должны быть вытеснены");
        assertTrue(st.totalBytes() <= 64 * 1024 + 4 * 1024,
                "объём должен держаться у лимита (плюс активный сегмент)");
        try (var list = Files.list(tmp)) {
            assertTrue(list.count() > 0);
        }
        s.close();
    }

    @Test
    void coalesce_values_keeps_last_and_all_events() {
        var s = store(1 << 20, 1 << 16, true);
        s.append("plant/a", 0, false, body("old"), Kind.VALUE, "a");
        s.append("plant/ev", 1, false, body("e1"), Kind.EVENT, "e1");
        s.append("plant/a", 0, false, body("new"), Kind.VALUE, "a");
        s.append("plant/ev", 1, false, body("e2"), Kind.EVENT, "e2");

        List<Record> got = s.peek(10);
        assertEquals(3, got.size(), "VALUE свёрнут до последнего, EVENT сохранены все");
        assertEquals("plant/ev", got.get(0).topic());
        assertEquals("e1", new String(got.get(0).payload(), StandardCharsets.UTF_8));
        assertEquals("new", new String(got.get(1).payload(), StandardCharsets.UTF_8));
        assertEquals("e2", new String(got.get(2).payload(), StandardCharsets.UTF_8));
        s.close();
    }

    @Test
    void truncated_tail_is_recovered() throws Exception {
        var s1 = store(1 << 20, 1 << 16, false);
        s1.append("plant/a", 0, false, body("ok1"), Kind.VALUE, "a");
        s1.append("plant/b", 0, false, body("ok2"), Kind.VALUE, "b");
        s1.close();

        Path seg;
        try (var list = Files.list(tmp)) {
            seg = list.filter(p -> p.getFileName().toString().startsWith("seg-"))
                    .findFirst().orElseThrow();
        }
        // имитация аварийного обрыва посреди записи
        Files.writeString(seg, "999\t123\tVALUE\t0\t0\tk\tplant/c\tQUJD",
                StandardCharsets.UTF_8, StandardOpenOption.APPEND);

        var s2 = store(1 << 20, 1 << 16, false);
        List<Record> got = s2.peek(10);
        assertEquals(2, got.size(), "незавершённый хвост отсекается, целые записи сохранены");
        s2.close();
    }

    @Test
    void disabled_store_is_noop() {
        var s = new MqttOutboxStore(false, tmp.toString(), 1 << 20, 1 << 16, 1, true);
        assertFalse(s.append("plant/a", 0, false, body("x"), Kind.VALUE, "a"));
        assertTrue(s.peek(10).isEmpty());
        assertEquals(0, s.stats().segments());
        s.close();
    }

    @Test
    void bad_topic_rejected() {
        var s = store(1 << 20, 1 << 16, false);
        assertFalse(s.append("", 0, false, body("x"), Kind.VALUE, "a"));
        assertFalse(s.append("a\tb", 0, false, body("x"), Kind.VALUE, "a"));
        assertFalse(s.append("a\nb", 0, false, body("x"), Kind.VALUE, "a"));
        assertTrue(s.peek(10).isEmpty());
        s.close();
    }
}