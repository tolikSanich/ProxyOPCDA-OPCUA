package com.opcproxy.ui.views;

import com.opcproxy.csv.CsvConnectionService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.H4;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.PasswordField;
import com.vaadin.flow.component.upload.Upload;
import com.vaadin.flow.server.streams.UploadHandler;
import lombok.extern.slf4j.Slf4j;

import java.io.ByteArrayInputStream;
import java.util.HashMap;
import java.util.Map;

/**
 * Диалог CSV-импорта подключений (ТЗ 4.2 §3.4, Этап 5).
 * Фаза 1: загрузка -> validate БЕЗ паролей -> сводка + поля паролей
 * на каждую уникальную пару user+domain (T-06: один раз на пару).
 * Фаза 2: «Импортировать» -> importCsv с паролями -> отчёт.
 *
 * ФИКС Upload: НОВЫЙ режим UploadHandler — new Upload() без Receiver.
 * setAcceptedFileExtensions (серверная валидация расширений) допустим
 * ТОЛЬКО в этом режиме; с Receiver он бросает IllegalStateException
 * (checkNoReceiverSet в Upload.java). Данные — ctx.getInputStream().
 * Handler выполняется в фоновом потоке => любые обновления UI — ui.access().
 */
@Slf4j
public class ConnectionCsvImportDialog extends Dialog {

    private final CsvConnectionService csvService;
    private final Runnable onDone;

    private byte[] csvBytes;
    private final Map<String, PasswordField> passwordFields = new java.util.LinkedHashMap<>();
    private final VerticalLayout reviewPanel = new VerticalLayout();
    private final Button importButton = new Button("Импортировать");

    public ConnectionCsvImportDialog(CsvConnectionService csvService, Runnable onDone) {
        this.csvService = csvService;
        this.onDone = onDone;
        setHeaderTitle("Импорт подключений из CSV");
        setWidth("640px");
        setCloseOnOutsideClick(false);

        Upload upload = new Upload();                       // БЕЗ Receiver — режим UploadHandler
        upload.setAcceptedFileExtensions(".csv");           // серверная валидация: теперь легально
        upload.setMaxFileSize(1_048_576);
        upload.setUploadHandler((UploadHandler) ctx -> {
            try {
                csvBytes = ctx.getInputStream().readAllBytes();
                getUI().ifPresent(ui -> ui.access(this::validateAndShow));
            } catch (Exception e) {
                log.warn("CSV read failed: {}", e.getMessage());
                getUI().ifPresent(ui -> ui.access(() ->
                        Notification.show("Ошибка чтения: " + e.getMessage(),
                                4000, Notification.Position.MIDDLE)));
            }
        });

        reviewPanel.setPadding(false);
        reviewPanel.setSpacing(false);
        importButton.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        importButton.setEnabled(false);
        importButton.addClickListener(e -> doImport());

        Button closeButton = new Button("Закрыть", e -> close());
        closeButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);

        VerticalLayout layout = new VerticalLayout(upload, reviewPanel,
                new HorizontalLayout(closeButton, importButton));
        layout.setPadding(false);
        add(layout);
    }

    /** Фаза 1: валидация без паролей -> показать ошибки и/или поля паролей. */
    private void validateAndShow() {
        reviewPanel.removeAll();
        passwordFields.clear();
        importButton.setEnabled(false);
        if (csvBytes == null) return;

        try {
            var report = csvService.validate(new ByteArrayInputStream(csvBytes), Map.of());
            reviewPanel.add(new H4("Строк: " + report.total()));

            report.errors().stream().limit(10).forEach(e ->
                    reviewPanel.add(errorSpan("Строка " + e.line() + " [" + e.connectionName() + "]: "
                            + e.error())));

            if (report.needsPasswords()) {
                reviewPanel.add(new Span("Введите пароль (один раз на пользователя):"));
                report.usersRequiringPassword().forEach(key -> {
                    PasswordField pf = new PasswordField(
                            key.username() + (key.domain().isBlank() ? "" : "@" + key.domain()));
                    pf.setWidthFull();
                    passwordFields.put(key.username() + "\u0000" + key.domain(), pf);
                    reviewPanel.add(pf);
                });
            }

            boolean importable = report.errors().stream()
                    .noneMatch(e -> !e.error().startsWith("Не введён пароль"));
            importButton.setEnabled(importable);
            if (importable) {
                reviewPanel.add(new Span("Готово к импорту. Нажмите «Импортировать»."));
            }
        } catch (Exception e) {
            reviewPanel.add(errorSpan("Ошибка разбора CSV: " + e.getMessage()));
        }
    }

    /** Фаза 2: импорт с введёнными паролями. */
    private void doImport() {
        Map<CsvConnectionService.UserKey, String> passwords = new HashMap<>();
        passwordFields.forEach((k, pf) -> {
            String[] parts = k.split("\u0000", 2);
            passwords.put(new CsvConnectionService.UserKey(parts[0], parts[1]), pf.getValue());
        });
        importButton.setEnabled(false);
        importButton.setText("Импорт…");
        try {
            var report = csvService.importCsv(new ByteArrayInputStream(csvBytes), passwords);
            StringBuilder msg = new StringBuilder("Импорт: строк %d, создано %d, обновлено %d"
                    .formatted(report.total(), report.created(), report.updated()));
            if (report.hasErrors()) {
                msg.append(", ошибок: ").append(report.errors().size());
                validateAndShow();
                importButton.setText("Импортировать");
                Notification.show(msg.toString(), 5000, Notification.Position.MIDDLE);
                return;
            }
            Notification.show(msg.toString(), 3000, Notification.Position.BOTTOM_END);
            onDone.run();
            close();
        } catch (Exception e) {
            importButton.setText("Импортировать");
            importButton.setEnabled(true);
            Notification.show("Ошибка импорта: " + e.getMessage(), 5000, Notification.Position.MIDDLE);
        }
    }

    private Span errorSpan(String text) {
        Span s = new Span(text);
        s.getStyle().set("color", "var(--lumo-error-color)");
        s.getStyle().set("font-size", "var(--lumo-font-size-s)");
        return s;
    }
}