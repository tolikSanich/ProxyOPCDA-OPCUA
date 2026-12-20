package com.opcproxy.ui.views;

import com.opcproxy.csv.CsvConnectionService;
import com.opcproxy.csv.CsvTagService;
import com.opcproxy.ui.MainLayout;
import com.opcproxy.ui.services.TagService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.radiobutton.RadioButtonGroup;
import com.vaadin.flow.component.upload.Upload;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.server.streams.UploadHandler;
import com.vaadin.flow.theme.lumo.LumoUtility;
import jakarta.annotation.security.RolesAllowed;
import lombok.extern.slf4j.Slf4j;

import java.util.Base64;

/**
 * Импорт/экспорт CSV тегов и подключений.
 *
 * <p>Выгрузка идёт Blob'ом на клиенте: StreamResource/Anchor помечены
 * for removal в Vaadin 25, а временный Anchor ещё и давал 403 —
 * он отсоединялся раньше, чем браузер отправлял GET за ресурсом.
 */
@Slf4j
@PageTitle("Импорт и экспорт")
@Route(value = "importexport", layout = MainLayout.class)
@RolesAllowed({"ADMIN", "OPERATOR"})
public class ImportExportView extends VerticalLayout {

    private final CsvTagService csvTagService;
    private final TagService tagService;
    private final CsvConnectionService csvConnectionService;

    private final RadioButtonGroup<String> mode = new RadioButtonGroup<>();
    private String modeValue = "merge";

    public ImportExportView(CsvTagService csvTagService, TagService tagService,
                            CsvConnectionService csvConnectionService) {
        this.csvTagService = csvTagService;
        this.tagService = tagService;
        this.csvConnectionService = csvConnectionService;

        addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        add(new H2("Импорт и экспорт CSV"));

        Button exportAll = new Button("Экспорт всех тегов", VaadinIcon.DOWNLOAD.create());
        exportAll.addClickListener(e -> download("tags-export.csv", safeExport()));

        Button tpl = new Button("Шаблон тегов", VaadinIcon.FILE_TABLE.create());
        tpl.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        tpl.addClickListener(e -> download("tags-template.csv", safeTemplate()));

        add(new HorizontalLayout(exportAll, tpl));
        add(new H3("Подключения (CSV)"));

        Button connTpl = new Button("Шаблон подключений", VaadinIcon.FILE_TABLE.create());
        connTpl.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        connTpl.addClickListener(e -> download("connections-template.csv", safeConnectionTemplate()));

        Button openImport = new Button("Импорт подключений…", VaadinIcon.UPLOAD.create());
        openImport.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        openImport.addClickListener(e ->
                new ConnectionCsvImportDialog(csvConnectionService, () -> { }).open());

        add(new HorizontalLayout(connTpl, openImport));

        mode.setItems("merge", "replace");
        mode.setItemLabelGenerator(v -> "replace".equals(v)
                ? "Заменить (replace)" : "Дополнить (merge)");
        mode.setValue("merge");
        mode.addValueChangeListener(e -> modeValue = e.getValue());
        add(mode);

        Upload upload = new Upload();
        upload.setAcceptedFileExtensions(".csv");
        upload.setUploadHandler((UploadHandler) ctx -> {
            try {
                var report = csvTagService.importCsv(ctx.getInputStream(),
                        "replace".equals(modeValue));
                getUI().ifPresent(ui -> ui.access(() -> show(report)));
            } catch (Exception ex) {
                getUI().ifPresent(ui -> ui.access(() ->
                        Notification.show("Ошибка импорта: " + ex.getMessage(),
                                5000, Notification.Position.MIDDLE)));
            }
        });
        add(upload);
    }

    private void show(CsvTagService.ImportReport r) {
        Notification.show("Всего: %d, создано: %d, обновлено: %d, ошибок: %d"
                        .formatted(r.total(), r.created(), r.updated(), r.errors().size()),
                5000, Notification.Position.MIDDLE);
        r.errors().stream().limit(5).forEach(e ->
                Notification.show("Строка " + e.line() + " [" + e.tagName() + "]: " + e.error(),
                        8000, Notification.Position.MIDDLE));
    }

    /** Отдача CSV Blob'ом: без StreamResource, без временного Anchor, без 403. */
    private void download(String filename, byte[] bytes) {
        if (bytes == null || bytes.length == 0) {
            Notification.show("Файл пуст — выгрузка не выполнена, причина в логе",
                    5000, Notification.Position.MIDDLE);
            return;
        }
        String base64 = Base64.getEncoder().encodeToString(bytes);
        getUI().ifPresent(ui -> ui.getPage().executeJs(
                "const bin = atob($0);"
                        + "const buf = new Uint8Array(bin.length);"
                        + "for (let i = 0; i < bin.length; i++) { buf[i] = bin.charCodeAt(i); }"
                        + "const blob = new Blob([buf], { type: 'text/csv;charset=utf-8' });"
                        + "const url = URL.createObjectURL(blob);"
                        + "const a = document.createElement('a');"
                        + "a.href = url; a.download = $1; a.style.display = 'none';"
                        + "document.body.appendChild(a); a.click();"
                        + "setTimeout(() => { URL.revokeObjectURL(url); a.remove(); }, 1000);",
                base64, filename));
    }

    private byte[] safeConnectionTemplate() {
        try {
            return csvConnectionService.template();
        } catch (Exception e) {
            log.warn("Шаблон подключений не сформирован: {}", e.toString());
            return new byte[0];
        }
    }

    private byte[] safeExport() {
        try {
            return csvTagService.exportAll();
        } catch (Exception e) {
            log.warn("Экспорт тегов не выполнен: {}", e.toString());
            return new byte[0];
        }
    }

    private byte[] safeTemplate() {
        try {
            return csvTagService.template();
        } catch (Exception e) {
            log.warn("Шаблон тегов не сформирован: {}", e.toString());
            return new byte[0];
        }
    }
}