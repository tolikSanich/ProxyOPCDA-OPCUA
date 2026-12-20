package com.opcproxy.mqtt.outbox;

import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.stream.Stream;

/**
 * Дисковый outbox MQTT: сообщения переживают рестарт шлюза.
 *
 * <p>Устройство: каталог сегментов {@code seg-<firstSeq>.log} + файл {@code cursor}
 * с подтверждённым seq. Запись — построчно (TAB, payload в Base64), поэтому
 * повреждённый «хвост» после аварийного завершения отсекается при старте,
 * а не ломает весь буфер.
 *
 * <p>Контракт для публикатора: {@link #peek(int)} → доставка → {@link #ack(long)}.
 * peek не двигает курсор: при обрыве в середине пачки те же записи вернутся
 * на следующем тике. Подтверждение до последнего успешно доставленного seq.
 *
 * <p>Коалесинг: при восстановлении после долгого обрыва для {@link Kind#VALUE}
 * оставляется только последнее значение на топик, {@link Kind#EVENT}
 * (алармы) сохраняются все без потерь.
 *
 * <p>Ограниченность: при превышении лимита байт удаляются старейшие сегменты,
 * факт потери неопубликованных записей логируется.
 *
 * <p>ReentrantLock вместо synchronized: вызовы идут с виртуальных потоков,
 * synchronized пиннил бы carrier (Java 21).
 */
@Slf4j
@Component
public class MqttOutboxStore {

    /** Тип записи: телеметрия коалесится, события — нет. */
    public enum Kind { VALUE, EVENT }

    /** Запись буфера. seq назначает хранилище. */
    public record Record(long seq, long tsEpochMs, String topic, int qos, boolean retained,
                         String dedupKey, Kind kind, byte[] payload) {}

    /** Сводка для логов/метрик. */
    public record Stats(long pendingEstimate, long totalBytes, int segments,
                        long appended, long ackCursor, long dropped) {}

    private static final class Seg {
        final Path path;
        final long firstSeq;
        long lastSeq;
        long bytes;
        long records;

        Seg(Path path, long firstSeq, long lastSeq, long bytes, long records) {
            this.path = path;
            this.firstSeq = firstSeq;
            this.lastSeq = lastSeq;
            this.bytes = bytes;
            this.records = records;
        }
    }

    private final boolean enabled;
    private final Path dir;
    private final long maxBytes;
    private final long maxSegmentBytes;
    private final int syncEveryRecords;
    private final boolean coalesceValues;

    private final ReentrantLock lock = new ReentrantLock();
    private final TreeMap<Long, Seg> segments = new TreeMap<>();

    private Path cursorFile;
    private FileChannel channel;
    private Seg active;
    private long seqCounter;
    private long ackCursor;
    private long totalBytes;
    private long dropped;
    private int sinceSync;
    /** Троттлинг WARN о переполнении: не чаще раза в 30 с, со счётчиком потерь. */
    private long overflowLastLogAt;
    private long overflowLostSinceLog;

    public MqttOutboxStore(
            @Value("${app.mqtt.outbox.enabled:true}") boolean enabled,
            @Value("${app.mqtt.outbox.dir:data/mqtt-outbox}") String dir,
            @Value("${app.mqtt.outbox.max-bytes:67108864}") long maxBytes,
            @Value("${app.mqtt.outbox.max-segment-bytes:4194304}") long maxSegmentBytes,
            @Value("${app.mqtt.outbox.sync-every-records:64}") int syncEveryRecords,
            @Value("${app.mqtt.outbox.coalesce-values:true}") boolean coalesceValues) {
        this.enabled = enabled;
        this.dir = Path.of(dir);
        this.maxBytes = Math.max(64 * 1024, maxBytes);
        this.maxSegmentBytes = Math.max(4 * 1024, maxSegmentBytes);
        this.syncEveryRecords = Math.max(1, syncEveryRecords);
        this.coalesceValues = coalesceValues;
        load();
    }

    // ==================================================================
    // Запись
    // ==================================================================

    /**
     * Положить сообщение в буфер. Никогда не бросает: отказ публикации
     * не должен ронять цикл публикатора.
     *
     * @return false, если буфер выключен, топик недопустим или ошибка ввода-вывода
     */
    public boolean append(String topic, int qos, boolean retained, byte[] payload,
                          Kind kind, String dedupKey) {
        if (!enabled) {
            return false;
        }
        if (topic == null || topic.isBlank() || topic.indexOf('\t') >= 0 || topic.indexOf('\n') >= 0) {
            log.warn("MQTT outbox: недопустимый топик — запись отброшена");
            return false;
        }
        byte[] body = payload == null ? new byte[0] : payload;
        lock.lock();
        try {
            long seq = ++seqCounter;
            Record r = new Record(seq, System.currentTimeMillis(), topic, qos, retained,
                    dedupKey == null ? "" : dedupKey, kind == null ? Kind.VALUE : kind, body);
            byte[] line = encode(r).getBytes(StandardCharsets.UTF_8);
            if (active == null || active.bytes >= maxSegmentBytes) {
                roll(seq);
            }
            writeFully(line);
            active.lastSeq = seq;
            active.bytes += line.length;
            active.records++;
            totalBytes += line.length;
            if (++sinceSync >= syncEveryRecords) {
                channel.force(false);
                sinceSync = 0;
            }
            enforceBounds();
            return true;
        } catch (Exception e) {
            log.warn("MQTT outbox: запись не сохранена ({}): {}", topic, e.toString());
            return false;
        } finally {
            lock.unlock();
        }
    }

    /** Сбросить ОС-буферы активного сегмента на диск. */
    public void flush() {
        if (!enabled) {
            return;
        }
        lock.lock();
        try {
            if (channel != null && channel.isOpen()) {
                channel.force(false);
                sinceSync = 0;
            }
        } catch (Exception e) {
            log.warn("MQTT outbox: flush не удался: {}", e.toString());
        } finally {
            lock.unlock();
        }
    }

    // ==================================================================
    // Чтение / подтверждение
    // ==================================================================

    /**
     * Выдать до {@code max} неподтверждённых записей, курсор не двигается.
     * При включённом коалесинге VALUE сворачивается до последнего на топик.
     */
    public List<Record> peek(int max) {
        if (!enabled || max <= 0) {
            return List.of();
        }
        lock.lock();
        try {
            int window = Math.min(4096, Math.max(max, max * 4));
            List<Record> raw = new ArrayList<>();
            for (Seg seg : segments.values()) {
                if (seg.lastSeq <= ackCursor) {
                    continue;
                }
                for (Record r : readSegment(seg.path)) {
                    if (r.seq() > ackCursor) {
                        raw.add(r);
                    }
                }
                if (raw.size() >= window) {
                    break;
                }
            }
            List<Record> prepared = coalesceValues ? coalesce(raw) : raw;
            return prepared.size() <= max ? prepared : new ArrayList<>(prepared.subList(0, max));
        } catch (Exception e) {
            log.warn("MQTT outbox: чтение не удалось: {}", e.toString());
            return List.of();
        } finally {
            lock.unlock();
        }
    }

    /** Подтвердить доставку до seq включительно; полностью покрытые сегменты удаляются. */
    public void ack(long upToSeq) {
        if (!enabled) {
            return;
        }
        lock.lock();
        try {
            if (upToSeq <= ackCursor) {
                return;
            }
            ackCursor = upToSeq;
            writeCursor();
            List<Long> gone = new ArrayList<>();
            for (Seg seg : segments.values()) {
                if (seg.lastSeq <= ackCursor) {
                    gone.add(seg.firstSeq);
                }
            }
            for (Long key : gone) {
                Seg seg = segments.remove(key);
                if (seg == active) {
                    closeChannel();
                    active = null;
                }
                totalBytes -= seg.bytes;
                Files.deleteIfExists(seg.path);
            }
        } catch (Exception e) {
            log.warn("MQTT outbox: ack({}) не завершён: {}", upToSeq, e.toString());
        } finally {
            lock.unlock();
        }
    }

    /** Сводка: pending — оценка (аппроксимация без полного сканирования). */
    public Stats stats() {
        lock.lock();
        try {
            long pending = Math.max(0, seqCounter - ackCursor - dropped);
            return new Stats(pending, totalBytes, segments.size(), seqCounter, ackCursor, dropped);
        } finally {
            lock.unlock();
        }
    }

    /** Полная очистка буфера (админка/тесты). */
    public void clear() {
        lock.lock();
        try {
            closeChannel();
            for (Seg seg : segments.values()) {
                Files.deleteIfExists(seg.path);
            }
            segments.clear();
            active = null;
            totalBytes = 0;
            dropped = 0;
            seqCounter = 0;
            ackCursor = 0;
            sinceSync = 0;
            if (cursorFile != null) {
                Files.deleteIfExists(cursorFile);
            }
            log.info("MQTT outbox: буфер очищен");
        } catch (Exception e) {
            log.warn("MQTT outbox: очистка не завершена: {}", e.toString());
        } finally {
            lock.unlock();
        }
    }

    @PreDestroy
    public void close() {
        lock.lock();
        try {
            if (channel != null && channel.isOpen()) {
                channel.force(false);
            }
            closeChannel();
        } catch (Exception e) {
            log.debug("MQTT outbox: закрытие: {}", e.toString());
        } finally {
            lock.unlock();
        }
    }

    // ==================================================================
    // Внутреннее
    // ==================================================================

    private void load() {
        if (!enabled) {
            log.info("MQTT outbox: выключен (app.mqtt.outbox.enabled=false)");
            return;
        }
        try {
            Files.createDirectories(dir);
            cursorFile = dir.resolve("cursor");
            ackCursor = readCursor();
            List<Path> files = new ArrayList<>();
            try (Stream<Path> s = Files.list(dir)) {
                s.filter(p -> {
                    String n = p.getFileName().toString();
                    return n.startsWith("seg-") && n.endsWith(".log");
                }).sorted().forEach(files::add);
            }
            for (int i = 0; i < files.size(); i++) {
                Path p = files.get(i);
                if (i == files.size() - 1) {
                    truncatePartialTail(p);
                }
                Seg seg = scan(p);
                if (seg == null) {
                    Files.deleteIfExists(p);
                    continue;
                }
                seqCounter = Math.max(seqCounter, seg.lastSeq);
                if (seg.lastSeq <= ackCursor) {
                    Files.deleteIfExists(p);
                    continue;
                }
                segments.put(seg.firstSeq, seg);
                totalBytes += seg.bytes;
            }
            // Счётчик не может отстать от курсора: иначе новые seq окажутся «подтверждёнными»
            seqCounter = Math.max(seqCounter, ackCursor);
            if (!segments.isEmpty()) {
                active = segments.lastEntry().getValue();
                openChannel(active.path);
            }
            log.info("MQTT outbox: каталог={}, сегментов={}, байт={}, pending≈{}, курсор={}",
                    dir.toAbsolutePath(), segments.size(), totalBytes,
                    Math.max(0, seqCounter - ackCursor), ackCursor);
        } catch (Exception e) {
            log.error("MQTT outbox: инициализация не удалась ({}): {} — буфер отключён",
                    dir, e.toString());
        }
    }

    private long readCursor() {
        try {
            if (Files.exists(cursorFile)) {
                String s = Files.readString(cursorFile, StandardCharsets.UTF_8).trim();
                return s.isEmpty() ? 0 : Long.parseLong(s);
            }
        } catch (Exception e) {
            log.warn("MQTT outbox: курсор не читается, начинаем с 0: {}", e.toString());
        }
        return 0;
    }

    private void writeCursor() throws IOException {
        Path tmp = dir.resolve("cursor.tmp");
        Files.writeString(tmp, Long.toString(ackCursor), StandardCharsets.UTF_8);
        try {
            Files.move(tmp, cursorFile, StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE);
        } catch (Exception atomicFailed) {
            Files.move(tmp, cursorFile, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Аварийный обрыв мог оставить половину строки — отсекаем до последней полной. */
    private void truncatePartialTail(Path p) {
        try {
            byte[] all = Files.readAllBytes(p);
            if (all.length == 0 || all[all.length - 1] == '\n') {
                return;
            }
            int cut = -1;
            for (int i = all.length - 1; i >= 0; i--) {
                if (all[i] == '\n') {
                    cut = i;
                    break;
                }
            }
            long keep = cut + 1L;
            try (FileChannel ch = FileChannel.open(p, StandardOpenOption.WRITE)) {
                ch.truncate(keep);
            }
            log.warn("MQTT outbox: {} — отсечён незавершённый хвост ({} байт)",
                    p.getFileName(), all.length - keep);
        } catch (Exception e) {
            log.warn("MQTT outbox: не удалось восстановить хвост {}: {}", p, e.toString());
        }
    }

    private Seg scan(Path p) {
        long first = -1;
        long last = -1;
        long count = 0;
        for (Record r : readSegment(p)) {
            if (first < 0) {
                first = r.seq();
            }
            last = r.seq();
            count++;
        }
        if (count == 0) {
            return null;
        }
        try {
            return new Seg(p, first, last, Files.size(p), count);
        } catch (IOException e) {
            return new Seg(p, first, last, 0, count);
        }
    }

    private List<Record> readSegment(Path p) {
        List<Record> out = new ArrayList<>();
        try (var reader = Files.newBufferedReader(p, StandardCharsets.UTF_8)) {
            String line;
            int bad = 0;
            while ((line = reader.readLine()) != null) {
                if (line.isBlank()) {
                    continue;
                }
                Record r = decode(line);
                if (r == null) {
                    bad++;
                    continue;
                }
                out.add(r);
            }
            if (bad > 0) {
                log.warn("MQTT outbox: {} — пропущено повреждённых строк: {}", p.getFileName(), bad);
            }
        } catch (Exception e) {
            log.warn("MQTT outbox: сегмент {} не читается: {}", p.getFileName(), e.toString());
        }
        return out;
    }

    private void roll(long firstSeq) throws IOException {
        closeChannel();
        Path p = dir.resolve(String.format("seg-%019d.log", firstSeq));
        Seg seg = new Seg(p, firstSeq, firstSeq, 0, 0);
        segments.put(firstSeq, seg);
        active = seg;
        openChannel(p);
    }

    private void openChannel(Path p) throws IOException {
        channel = FileChannel.open(p, StandardOpenOption.CREATE,
                StandardOpenOption.WRITE, StandardOpenOption.APPEND);
    }

    private void closeChannel() {
        if (channel != null) {
            try {
                channel.close();
            } catch (Exception ignore) {
                // канал уже закрыт
            }
            channel = null;
        }
    }

    private void writeFully(byte[] bytes) throws IOException {
        ByteBuffer buf = ByteBuffer.wrap(bytes);
        while (buf.hasRemaining()) {
            channel.write(buf);
        }
    }

    /**
     * Вытеснение старейших сегментов при превышении лимита.
     *
     * <p>WARN троттлится: раньше писался на каждый append — при устойчивом
     * переполнении это десятки строк в секунду и рост лога на гигабайты
     * (инцидент с заполнением диска хоста). Потери накапливаются и
     * выдаются одной строкой не чаще раза в 30 с.
     */
    private void enforceBounds() {
        while (totalBytes > maxBytes && segments.size() > 1) {
            Seg oldest = segments.firstEntry().getValue();
            if (oldest == active) {
                break;
            }
            long lost = Math.max(0, oldest.lastSeq - Math.max(ackCursor, oldest.firstSeq - 1));
            try {
                Files.deleteIfExists(oldest.path);
            } catch (IOException e) {
                if (overflowLogDue()) {
                    log.warn("MQTT outbox: сегмент {} не удалён ({}) — вытеснение остановлено",
                            oldest.path.getFileName(), e.toString());
                }
                break;
            }
            segments.remove(oldest.firstSeq);
            totalBytes -= oldest.bytes;
            dropped += oldest.records;
            if (lost > 0) {
                overflowLostSinceLog += lost;
                if (overflowLogDue()) {
                    log.warn("MQTT outbox: переполнение (лимит {} байт) — потеряно {} неопубликованных "
                                    + "записей с прошлого сообщения; всего вытеснено {}, байт сейчас {}",
                            maxBytes, overflowLostSinceLog, dropped, totalBytes);
                    overflowLostSinceLog = 0;
                }
            }
        }
    }

    /** Окно троттлинга: true не чаще раза в 30 с. Вызывается под lock. */
    private boolean overflowLogDue() {
        long now = System.currentTimeMillis();
        if (now - overflowLastLogAt < 30_000) {
            return false;
        }
        overflowLastLogAt = now;
        return true;
    }

    private List<Record> coalesce(List<Record> window) {
        if (window.size() < 2) {
            return window;
        }
        Set<String> seen = new HashSet<>();
        boolean[] keep = new boolean[window.size()];
        for (int i = window.size() - 1; i >= 0; i--) {
            Record r = window.get(i);
            if (r.kind() == Kind.EVENT || seen.add(r.topic())) {
                keep[i] = true;
            }
        }
        List<Record> out = new ArrayList<>();
        for (int i = 0; i < window.size(); i++) {
            if (keep[i]) {
                out.add(window.get(i));
            }
        }
        return out;
    }

    private static String encode(Record r) {
        return r.seq() + "\t" + r.tsEpochMs() + "\t" + r.kind().name() + "\t" + r.qos()
                + "\t" + (r.retained() ? 1 : 0) + "\t" + r.dedupKey() + "\t" + r.topic()
                + "\t" + Base64.getEncoder().encodeToString(r.payload()) + "\n";
    }

    private static Record decode(String line) {
        String[] p = line.split("\t", 8);
        if (p.length != 8) {
            return null;
        }
        try {
            return new Record(Long.parseLong(p[0]), Long.parseLong(p[1]), p[6],
                    Integer.parseInt(p[3]), "1".equals(p[4]), p[5],
                    Kind.valueOf(p[2]), Base64.getDecoder().decode(p[7]));
        } catch (Exception e) {
            return null;
        }
    }
}