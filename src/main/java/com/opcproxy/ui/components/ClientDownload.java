package com.opcproxy.ui.components;

import com.vaadin.flow.component.UI;
import lombok.extern.slf4j.Slf4j;

import java.util.Base64;

/**
 * Скачивание файла без HTTP-запроса: содержимое приходит в браузер как
 * base64, собирается в Blob и сохраняется ссылкой с атрибутом download.
 *
 * <p>Зачем: StreamResource + временно добавленный Anchor даёт гонку —
 * click() возвращается синхронно, а GET на /VAADIN/dynamic/resource/...
 * уходит позже; если к этому моменту Anchor отсоединён, регистрация ресурса
 * снята и Vaadin отвечает 403 с пустым телом. Blob не зависит ни от реестра
 * ресурсов, ни от правил Spring Security.
 */
@Slf4j
public final class ClientDownload {

    private ClientDownload() {
    }

    /** Сохранить байты как файл на машине пользователя. */
    public static void save(byte[] bytes, String fileName, String mime) {
        UI ui = UI.getCurrent();
        if (ui == null) {
            log.warn("Скачивание '{}': UI недоступен — файл не отдан", fileName);
            return;
        }
        if (bytes == null || bytes.length == 0) {
            log.warn("Скачивание '{}': пустое содержимое", fileName);
            return;
        }
        String base64 = Base64.getEncoder().encodeToString(bytes);
        ui.getPage().executeJs(
                "const bin = atob($0);"
                        + "const buf = new Uint8Array(bin.length);"
                        + "for (let i = 0; i < bin.length; i++) { buf[i] = bin.charCodeAt(i); }"
                        + "const blob = new Blob([buf], { type: $2 });"
                        + "const url = URL.createObjectURL(blob);"
                        + "const a = document.createElement('a');"
                        + "a.href = url;"
                        + "a.download = $1;"
                        + "a.style.display = 'none';"
                        + "document.body.appendChild(a);"
                        + "a.click();"
                        + "setTimeout(() => { URL.revokeObjectURL(url); a.remove(); }, 1000);",
                base64, fileName, mime);
    }

    /** CSV с корректным MIME (кодировку/BOM формирует CsvTagService). */
    public static void csv(byte[] bytes, String fileName) {
        save(bytes, fileName, "text/csv;charset=utf-8");
    }
}