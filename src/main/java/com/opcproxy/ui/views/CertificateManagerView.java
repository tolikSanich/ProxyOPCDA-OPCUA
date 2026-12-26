package com.opcproxy.ui.views;

import com.opcproxy.security.CertificateService;
import com.opcproxy.security.CertificateService.CertificateInfo;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.combobox.ComboBox;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.Icon;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.tabs.Tab;
import com.vaadin.flow.component.tabs.Tabs;
import com.vaadin.flow.component.upload.Upload;
import com.vaadin.flow.component.upload.receivers.MemoryBuffer;
import com.vaadin.flow.server.streams.UploadHandler;
import com.vaadin.flow.theme.lumo.LumoUtility;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/**
 * Экран управления сертификатами OPC UA (ТЗ §5.5.2) — компонент SettingsView.
 *
 * <p>ФИКС накопления: содержимое вкладок собирается РОВНО один раз в
 * конструкторе. Прежняя редакция строила UI внутри show*Certificates(),
 * вызываемых на каждое переключение вкладки, и каждый раз добавляла
 * слушатели к одним и тем же полям/кнопкам и колонки к одним и тем же гридам.
 * Симптом: 16 одинаковых записей audit_log UPDATE Certificate с одной
 * микросекундой, N диалогов на одно нажатие, дубли колонок.
 *
 * <p>Программная установка активного сертификата (loadOwnCertificates)
 * защищена suppressActiveChange — иначе простое открытие вкладки писало
 * аудит без действия пользователя.
 */
@Slf4j
public class CertificateManagerView extends VerticalLayout {

    private final CertificateService certificateService;

    private final Tabs tabs = new Tabs();
    private final VerticalLayout content = new VerticalLayout();

    /** Контейнеры вкладок: собираются один раз, переключение только подменяет их. */
    private final VerticalLayout ownTab = new VerticalLayout();
    private final VerticalLayout trustedTab = new VerticalLayout();
    private final VerticalLayout rejectedTab = new VerticalLayout();

    /** Предохранитель: программный setValue не должен писать аудит. */
    private boolean suppressActiveChange = false;

    private final ComboBox<CertificateInfo> ownCertBox =
            new ComboBox<>("Активный сертификат сервера");
    private final Button createCertButton = new Button("Создать сертификат", new Icon(VaadinIcon.PLUS));
    private final Button refreshOwnButton = new Button("Обновить", new Icon(VaadinIcon.REFRESH));
    private final Button resetActiveButton =
            new Button("Сбросить на pki/server.der", new Icon(VaadinIcon.UNLINK));
    private final Span activeValueText = new Span();

    private final Grid<CertificateInfo> trustedGrid = new Grid<>();
    private final Upload uploadTrusted = new Upload();
    private final MemoryBuffer trustedBuffer = new MemoryBuffer();
    private final Button refreshTrustedButton = new Button("Обновить", new Icon(VaadinIcon.REFRESH));

    private final Grid<CertificateInfo> rejectedGrid = new Grid<>();
    private final Button refreshRejectedButton = new Button("Обновить", new Icon(VaadinIcon.REFRESH));

    public CertificateManagerView(CertificateService certificateService) {
        this.certificateService = certificateService;

        addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        setSizeFull();

        createHeader();
        buildOwnTab();
        buildTrustedTab();
        buildRejectedTab();
        createTabs();

        loadOwnCertificates();
    }

    private void createHeader() {
        H2 title = new H2("Управление сертификатами OPC UA");
        title.addClassNames(LumoUtility.Margin.Bottom.NONE);
        add(title);
    }

    private void createTabs() {
        Tab own = new Tab("Собственные (Own)");
        Tab trusted = new Tab("Доверенные (Trusted)");
        Tab rejected = new Tab("Отклонённые (Rejected)");
        tabs.add(own, trusted, rejected);
        tabs.addSelectedChangeListener(e -> {
            content.removeAll();
            if (e.getSelectedTab() == own) {
                content.add(ownTab);
                loadOwnCertificates();
            } else if (e.getSelectedTab() == trusted) {
                content.add(trustedTab);
                loadTrustedCertificates();
            } else {
                content.add(rejectedTab);
                loadRejectedCertificates();
            }
        });
        add(tabs);

        content.setSizeFull();
        content.setPadding(false);
        content.add(ownTab);
        add(content);
        expand(content);
    }

    // ==================== OWN ====================

    private void buildOwnTab() {
        ownTab.setPadding(false);
        ownTab.setWidthFull();

        ownCertBox.setItemLabelGenerator(CertificateInfo::displayName);
        ownCertBox.setWidth("400px");
        ownCertBox.addValueChangeListener(e -> {
            if (suppressActiveChange) return;
            CertificateInfo sel = e.getValue();
            if (sel == null) return;
            // No-op выбор не пишет аудит: повторный выбор уже активного файла.
            String current = certificateService.getActiveOwnFileName().orElse(null);
            if (sel.fileName().equals(current)) {
                refreshActiveInfo();
                return;
            }
            certificateService.setActiveOwnCertificate(sel.fileName());
            refreshActiveInfo();
            Notification.show("Активный: " + sel.cn()
                            + " — применится после перезапуска приложения",
                    4000, Notification.Position.BOTTOM_END);
        });

        createCertButton.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        createCertButton.addClickListener(e -> createCertificate());

        refreshOwnButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        refreshOwnButton.addClickListener(e -> loadOwnCertificates());

        resetActiveButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_SMALL);
        resetActiveButton.addClickListener(e -> {
            certificateService.resetActiveToDefault();
            loadOwnCertificates();
            Notification.show("Активный сертификат сброшен на pki/server.der "
                            + "— применится после перезапуска приложения",
                    4000, Notification.Position.BOTTOM_END);
        });

        HorizontalLayout controls = new HorizontalLayout(
                ownCertBox, createCertButton, refreshOwnButton, resetActiveButton);
        controls.setAlignItems(FlexComponent.Alignment.END);
        controls.setWidthFull();

        ownTab.add(new H3("Собственные сертификаты сервера (pki/own/)"),
                controls, activeInfoBlock());
        refreshActiveInfo();
    }

    /** Сводка активного сертификата: текст обновляется, а не пересобирается. */
    private Div activeInfoBlock() {
        Div box = new Div();
        box.addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Background.CONTRAST_5,
                LumoUtility.BorderRadius.MEDIUM, LumoUtility.Margin.Top.MEDIUM);
        Span label = new Span("Текущий активный сертификат: ");
        label.addClassNames(LumoUtility.FontWeight.BOLD);
        Span note = new Span("  (изменения применяются при перезапуске приложения — Settings → Restart)");
        note.addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY);
        box.add(label, activeValueText, note);
        return box;
    }

    private void refreshActiveInfo() {
        activeValueText.setText("pki/" + certificateService.getActiveCertificateFileName());
    }

    private void loadOwnCertificates() {
        List<CertificateInfo> certs = certificateService.getOwnCertificates();
        suppressActiveChange = true;
        try {
            ownCertBox.setItems(certs);
            certificateService.getActiveOwnFileName()
                    .flatMap(active -> certs.stream()
                            .filter(c -> c.fileName().equals(active)).findFirst())
                    .ifPresentOrElse(ownCertBox::setValue, ownCertBox::clear);
        } finally {
            suppressActiveChange = false;
        }
        refreshActiveInfo();
    }

    private void createCertificate() {
        ConfirmDialog dialog = new ConfirmDialog();
        dialog.setHeader("Создать self-signed сертификат");
        dialog.setText("Будет создан новый self-signed сертификат в pki/own/ и назначен АКТИВНЫМ. "
                + "Применяется при перезапуске приложения (Settings → Restart). "
                + "Клиенты (UaExpert) должны будут заново доверять новому сертификату.");
        dialog.setConfirmText("Создать");
        dialog.setCancelable(true);
        dialog.addConfirmListener(e -> {
            try {
                CertificateInfo cert = certificateService.createSelfSignedCertificate();
                Notification.show("Сертификат создан и активирован (после рестарта): " + cert.cn(),
                        4000, Notification.Position.BOTTOM_END);
                loadOwnCertificates();
            } catch (Exception ex) {
                Notification.show("Ошибка создания сертификата: " + ex.getMessage(),
                        5000, Notification.Position.MIDDLE);
                log.error("Failed to create certificate", ex);
            }
        });
        dialog.open();
    }

    // ==================== TRUSTED ====================

    private void buildTrustedTab() {
        // UploadHandler вместо MemoryBuffer/Receiver: последние помечены
        // for removal в Vaadin 25. Обработчик работает в фоновом потоке —
        // чтение bytes и запись сертификата не блокируют UI, а обновления
        // интерфейса выполняются через ui.access().
        uploadTrusted.setAcceptedFileExtensions(".der", ".cer");
        uploadTrusted.setMaxFileSize(1_048_576);
        uploadTrusted.setUploadHandler((UploadHandler) ctx -> {
            String fileName = ctx.getFileName();
            try {
                byte[] bytes = ctx.getInputStream().readAllBytes();
                certificateService.uploadCertificate(fileName, bytes, "trusted");
                getUI().ifPresent(ui -> ui.access(() -> {
                    loadTrustedCertificates();
                    Notification.show("Сертификат загружен: " + fileName,
                            3000, Notification.Position.BOTTOM_END);
                }));
            } catch (Exception ex) {
                getUI().ifPresent(ui -> ui.access(() -> Notification.show(
                        "Ошибка загрузки: " + ex.getMessage(),
                        5000, Notification.Position.MIDDLE)));
            }
        });

        refreshTrustedButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        refreshTrustedButton.addClickListener(e -> loadTrustedCertificates());

        trustedGrid.addColumn(CertificateInfo::cn).setHeader("Common Name").setFlexGrow(2);
        trustedGrid.addColumn(CertificateInfo::validTo).setHeader("Valid To").setFlexGrow(1);
        trustedGrid.addComponentColumn(cert -> {
            Span status = new Span(cert.isExpired() ? "❌" : (cert.expiresSoon() ? "⚠️" : "✅"));
            status.getElement().setProperty("title",
                    cert.isExpired() ? "Expired" : (cert.expiresSoon() ? "Expiring soon" : "Valid"));
            return status;
        }).setHeader("Status").setFlexGrow(0).setWidth("80px");
        trustedGrid.addComponentColumn(cert -> {
            Button details = new Button(new Icon(VaadinIcon.INFO_CIRCLE));
            details.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
            details.setTooltipText("Детали сертификата");
            details.addClickListener(e -> new CertificateDetailsDialog(cert).open());
            Button delete = new Button(new Icon(VaadinIcon.TRASH));
            delete.addThemeVariants(ButtonVariant.LUMO_SMALL,
                    ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_ERROR);
            delete.setTooltipText("Удалить");
            delete.addClickListener(e -> confirmDelete("trusted", cert));
            return new HorizontalLayout(details, delete);
        }).setHeader("Actions").setFlexGrow(0).setWidth("120px");
        trustedGrid.setWidthFull();
        trustedGrid.setHeight("320px");

        HorizontalLayout controls = new HorizontalLayout(uploadTrusted, refreshTrustedButton);
        controls.setAlignItems(FlexComponent.Alignment.END);
        trustedTab.add(new H3("Доверенные сертификаты (pki/trusted/)"), controls, trustedGrid);
    }

    private void loadTrustedCertificates() {
        trustedGrid.setItems(certificateService.getTrustedCertificates());
    }

    // ==================== REJECTED ====================

    private void buildRejectedTab() {
        rejectedTab.setPadding(false);
        rejectedTab.setWidthFull();

        refreshRejectedButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        refreshRejectedButton.addClickListener(e -> loadRejectedCertificates());

        rejectedGrid.addColumn(CertificateInfo::cn).setHeader("Common Name").setFlexGrow(2);
        rejectedGrid.addColumn(CertificateInfo::validTo).setHeader("Valid To").setFlexGrow(1);
        rejectedGrid.addComponentColumn(cert -> {
            Button accept = new Button("Принять", new Icon(VaadinIcon.CHECK));
            accept.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_SUCCESS);
            accept.addClickListener(e -> acceptCertificate(cert));
            Button delete = new Button(new Icon(VaadinIcon.TRASH));
            delete.addThemeVariants(ButtonVariant.LUMO_SMALL,
                    ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_ERROR);
            delete.addClickListener(e -> confirmDelete("rejected", cert));
            return new HorizontalLayout(accept, delete);
        }).setHeader("Actions").setFlexGrow(0).setWidth("200px");
        rejectedGrid.setWidthFull();
        rejectedGrid.setHeight("320px");

        HorizontalLayout controls = new HorizontalLayout(refreshRejectedButton);
        controls.setAlignItems(FlexComponent.Alignment.END);
        rejectedTab.add(new H3("Отклонённые сертификаты (pki/rejected/)"), controls, rejectedGrid);
    }

    private void loadRejectedCertificates() {
        rejectedGrid.setItems(certificateService.getRejectedCertificates());
    }

    private void acceptCertificate(CertificateInfo cert) {
        ConfirmDialog dialog = new ConfirmDialog();
        dialog.setHeader("Принять сертификат");
        dialog.setText("Переместить сертификат '" + cert.cn() + "' из отклонённых в доверенные?");
        dialog.setConfirmText("Принять");
        dialog.setCancelable(true);
        dialog.addConfirmListener(e -> {
            try {
                certificateService.acceptCertificate(cert.fileName());
                Notification.show("Сертификат принят: " + cert.cn(),
                        3000, Notification.Position.BOTTOM_END);
                loadTrustedCertificates();
                loadRejectedCertificates();
            } catch (Exception ex) {
                Notification.show("Ошибка: " + ex.getMessage(),
                        5000, Notification.Position.MIDDLE);
            }
        });
        dialog.open();
    }

    private void confirmDelete(String folder, CertificateInfo cert) {
        ConfirmDialog dialog = new ConfirmDialog();
        dialog.setHeader("Удалить сертификат");
        dialog.setText("Удалить сертификат '" + cert.cn() + "' из " + folder + "?");
        dialog.setConfirmText("Удалить");
        dialog.setConfirmButtonTheme("error primary");
        dialog.setCancelable(true);
        dialog.addConfirmListener(e -> {
            try {
                certificateService.deleteCertificate(folder, cert.fileName());
                Notification.show("Сертификат удалён", 3000, Notification.Position.BOTTOM_END);
                if ("trusted".equals(folder)) loadTrustedCertificates();
                else if ("rejected".equals(folder)) loadRejectedCertificates();
                else loadOwnCertificates();
            } catch (Exception ex) {
                Notification.show("Ошибка: " + ex.getMessage(),
                        5000, Notification.Position.MIDDLE);
            }
        });
        dialog.open();
    }
}