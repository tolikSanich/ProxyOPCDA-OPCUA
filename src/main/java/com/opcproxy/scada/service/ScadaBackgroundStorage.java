package com.opcproxy.scada.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.Locale;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

/**
 * Подложки мнемосхем (генплан, дороги) на файловой системе.
 *
 * <p>Каталог data/scada/bg — рядом с data/mqtt-outbox, а не в pki: это не
 * ключевой материал. Лимит 2 МБ, whitelist расширений, имя генерируется
 * сервером (UUID) — обход каталога невозможен ни через имя файла, ни через «..».
 *
 * <p>Отдача в клиент — data-URI в {@code <image href>}. SVG внутри <img>
 * НЕ исполняет скрипты (в отличие от inline-SVG), поэтому подложка от
 * пользователя не даёт XSS.
 */
@Slf4j
@Service
public class ScadaBackgroundStorage {

    /** Только имя файла, без слэшей и точек-обхода. */
    private static final Pattern SAFE_NAME =
            Pattern.compile("[A-Za-z0-9._\\-]{1,120}\\.(svg|png|jpg|jpeg)");

    private static final Set<String> ALLOWED_EXT = Set.of(".svg", ".png", ".jpg", ".jpeg");
    private static final long MAX_BYTES = 2L * 1024 * 1024;

    private final Path dir;

    public ScadaBackgroundStorage(@Value("${app.scada.background-dir:data/scada/bg}") String path) {
        this.dir = Path.of(path).toAbsolutePath().normalize();
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            log.error("SCADA: каталог подложек {} не создан: {}", dir, e.getMessage());
        }
    }

    public Path directory() {
        return dir;
    }

    /** Сохранить подложку; возвращает сгенерированное имя файла. */
    public String store(String originalName, InputStream in) throws IOException {
        String ext = extensionOf(originalName);
        if (!ALLOWED_EXT.contains(ext)) {
            throw new IllegalArgumentException("Допустимы SVG, PNG, JPG/JPEG; получено: " + originalName);
        }
        byte[] bytes = in.readAllBytes();
        if (bytes.length == 0) {
            throw new IllegalArgumentException("Файл подложки пуст");
        }
        if (bytes.length > MAX_BYTES) {
            throw new IllegalArgumentException("Подложка больше 2 МБ (" + bytes.length + " байт)");
        }
        String name = UUID.randomUUID() + ext;
        Path target = dir.resolve(name);
        Path tmp = dir.resolve(name + ".tmp");
        Files.write(tmp, bytes);
        Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        log.info("SCADA: подложка сохранена {} ({} байт)", target, bytes.length);
        return name;
    }

    /** Удалить подложку; отсутствие файла не ошибка (идемпотентно). */
    public void delete(String name) {
        Path p = resolve(name);
        if (p == null) {
            return;
        }
        try {
            Files.deleteIfExists(p);
        } catch (IOException e) {
            log.warn("SCADA: подложка {} не удалена: {}", name, e.getMessage());
        }
    }

    /** data-URI для {@code <image href>}; пусто — файла нет. */
    public Optional<String> dataUri(String name) {
        Path p = resolve(name);
        if (p == null || !Files.isRegularFile(p)) {
            return Optional.empty();
        }
        try {
            byte[] bytes = Files.readAllBytes(p);
            if (bytes.length == 0 || bytes.length > MAX_BYTES) {
                return Optional.empty();
            }
            String mime = mimeOf(name);
            return Optional.of("data:" + mime + ";base64,"
                    + Base64.getEncoder().encodeToString(bytes));
        } catch (IOException e) {
            log.warn("SCADA: подложка {} не читается: {}", name, e.getMessage());
            return Optional.empty();
        }
    }

    /** Безопасный путь: null при недопустимом имени или выходе за каталог. */
    private Path resolve(String name) {
        if (name == null || !SAFE_NAME.matcher(name).matches()) {
            return null;
        }
        Path p = dir.resolve(name).normalize();
        return p.startsWith(dir) ? p : null;
    }

    private static String extensionOf(String name) {
        if (name == null) {
            return "";
        }
        int dot = name.lastIndexOf('.');
        return dot < 0 ? "" : name.substring(dot).toLowerCase(Locale.ROOT);
    }

    private static String mimeOf(String name) {
        return switch (extensionOf(name)) {
            case ".svg" -> "image/svg+xml";
            case ".png" -> "image/png";
            default -> "image/jpeg";
        };
    }
}