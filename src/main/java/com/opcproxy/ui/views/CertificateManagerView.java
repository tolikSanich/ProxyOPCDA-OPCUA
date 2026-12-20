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
import com.vaadin.flow.server.streams.UploadHandler;
import com.vaadin.flow.theme.lumo.LumoUtility;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/**
 * Экран управления сертификатами OPC UA (ТЗ §5.5.2) — компонент внутри SettingsView.
 *
 * <p>Вкладки: Own (pki/own/), Trusted (pki/trusted/), Rejected (pki/rejected/).
 *
 * <p>ФИКС: листенеры кнопок/комбобокса/Upload и колонки гридов создаются ОДИН раз
 * в конструкторе. Раньше они добавлялись внутри showXxx() — каждое переключение
 * вкладки дублировало колонки и множило обработчики (один клик «Создать сертификат»
 * создавал несколько сертификатов, одна загрузка файла выполнялась повторно).
 *
 * <p>Upload переведён на UploadHandler: MemoryBuffer/setReceiver/
 * addSucceededListener/addFailedListener помечены for removal в Vaadin 25.
 */
@Slf4j
public class CertificateManagerView extends VerticalLayout {

    private final CertificateService certificateService;
    private final Tabs tabs = new Tabs();
    private final VerticalLayout content = new VerticalLayout();

    // Own
    private final ComboBox<CertificateInfo> ownCertBox = new ComboBox<>("Активный сертификат сервера");
    private final Button createCertButton = new Button("Создать сертификат", new Icon(VaadinIcon.PLUS));
    private final Button refreshOwnButton = new Button("Обновить", new Icon(VaadinIcon.REFRESH));
    private final Button resetActiveButton =
            new Button("Сбросить на pki/server.der", new Icon(VaadinIcon.UNLINK));
    private final Span activeValue = new Span();
    private final Div activeInfo = new Div();
    private HorizontalLayout ownControls;

    // Trusted
    private final Grid<CertificateInfo> trustedGrid = new Grid<>();
    private final Upload uploadTrusted = new Upload();
    private final Button refreshTrustedButton = new Button("Обновить", new Icon(VaadinIcon.REFRESH));
    private HorizontalLayout trustedControls;

    // Rejected
    private final Grid<CertificateInfo> rejectedGrid = new Grid<>();
    private final Button refreshRejectedButton = new Button("Обновить", new Icon(VaadinIcon.REFRESH));
    private HorizontalLayout rejectedControls;

    public CertificateManagerView(CertificateService certificateService) {
        this.certificateService = certificateService;

        addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        setSizeFull();

        createHeader();
        buildActiveInfo();
        initOwnControls();
        initTrustedControls();
        initRejectedControls();
        createTabs();
        loadOwnCertificates();
    }

    private void createHeader() {
        H2 title = new H2("Управление сертификатами OPC UA");
        title.addClassNames(LumoUtility.Margin.Bottom.NONE);
        add(title);
    }

    private void createTabs() {
        Tab ownTab = new Tab("Собственные (Own)");
        Tab trustedTab = new Tab("Доверенные (Trusted)");
        Tab rejectedTab = new Tab("Отклонённые (Rejected)");

        tabs.add(ownTab, trustedTab, rejectedTab);
        tabs.addSelectedChangeListener(e -> {
            Tab selected = tabs.getSelectedTab();
            if (selected == ownTab) showOwnCertificates();
            else if (selected == trustedTab) showTrustedCertificates();
            else if (selected == rejectedTab) showRejectedCertificates();
        });

        add(tabs);
        content.setSizeFull();
        add(content);

        showOwnCertificates();
    }

    // ==================== wiring: один раз ====================

    private void buildActiveInfo() {
        activeInfo.addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Background.CONTRAST_5,
                LumoUtility.BorderRadius.MEDIUM, LumoUtility.Margin.Top.MEDIUM);
        Span label = new Span("Текущий активный сертификат: ");
        label.addClassNames(LumoUtility.FontWeight.BOLD);
        Span note = new Span("  (изменения применяются при перезапуске приложения — Settings → Restart)");
        note.addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY);
        activeInfo.add(label, activeValue, note);
    }

    private void initOwnControls() {
        ownCertBox.setItemLabelGenerator(CertificateInfo::displayName);
        ownCertBox.setWidth("400px");
        ownCertBox.addValueChangeListener(e -> {
            CertificateInfo v = e.getValue();
            if (v == null) {
                return;
            }
            // Программная установка при загрузке списка — не пользовательский выбор
            String active = certificateService.getActiveOwnFileName().orElse(null);
            if (v.fileName().equals(active)) {
                return;
            }
            certificateService.setActiveOwnCertificate(v.fileName());
            refreshActiveInfo();
            Notification.show("Активный: " + v.cn() + " — применится после перезапуска приложения",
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
            refreshActiveInfo();
            Notification.show("Активный сертификат сброшен на pki/server.der "
                            + "— применится после перезапуска приложения",
                    4000, Notification.Position.BOTTOM_END);
        });

        ownControls = new HorizontalLayout(ownCertBox, createCertButton,
                refreshOwnButton, resetActiveButton);
        ownControls.setAlignItems(FlexComponent.Alignment.END);
        ownControls.setWidthFull();
    }

    private void initTrustedControls() {
        uploadTrusted.setAcceptedFileExtensions(".der", ".cer");
        uploadTrusted.setMaxFileSize(1_048_576); // 1 MB
        uploadTrusted.setMaxFiles(1);
        uploadTrusted.setDropAllowed(false);
        Button pick = new Button("Загрузить сертификат", VaadinIcon.UPLOAD.create());
        pick.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
        uploadTrusted.setUploadButton(pick);
        uploadTrusted.setUploadHandler((UploadHandler) ctx -> {
            String fileName = ctx.getFileName();
            try {
                byte[] bytes = ctx.getInputStream().readAllBytes();
                certificateService.uploadCertificate(fileName, bytes, "trusted");
                getUI().ifPresent(ui -> ui.access(() -> {
                    uploadTrusted.clearFileList();
                    Notification.show("Сертификат загружен: " + fileName,
                            3000, Notification.Position.BOTTOM_END);
                    loadTrustedCertificates();
                }));
            } catch (Exception ex) {
                log.warn("Загрузка сертификата '{}' не удалась: {}", fileName, ex.toString());
                getUI().ifPresent(ui -> ui.access(() -> {
                    uploadTrusted.clearFileList();
                    Notification.show("Ошибка загрузки: " + ex.getMessage(),
                            5000, Notification.Position.MIDDLE);
                }));
            }
        });

        refreshTrustedButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        refreshTrustedButton.addClickListener(e -> loadTrustedCertificates());

        trustedControls = new HorizontalLayout(uploadTrusted, refreshTrustedButton);
        trustedControls.setAlignItems(FlexComponent.Alignment.END);

        trustedGrid.addColumn(CertificateInfo::cn).setHeader("Common Name")
                .setFlexGrow(2).setResizable(true);
        trustedGrid.addColumn(CertificateInfo::validTo).setHeader("Valid To")
                .setFlexGrow(1).setResizable(true);
        trustedGrid.addComponentColumn(cert -> {
            Span status = new Span(cert.isExpired() ? "❌" : (cert.expiresSoon() ? "⚠️" : "✅"));
            status.getElement().setProperty("title",
                    cert.isExpired() ? "Expired" : (cert.expiresSoon() ? "Expiring soon" : "Valid"));
            return status;
        }).setHeader("Status").setFlexGrow(0).setWidth("80px");
        trustedGrid.addComponentColumn(cert -> {
            Button detailsBtn = new Button(new Icon(VaadinIcon.INFO_CIRCLE));
            detailsBtn.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY);
            detailsBtn.addClickListener(e -> new CertificateDetailsDialog(cert).open());

            Button deleteBtn = new Button(new Icon(VaadinIcon.TRASH));
            deleteBtn.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY,
                    ButtonVariant.LUMO_ERROR);
            deleteBtn.addClickListener(e -> confirmDelete("trusted", cert));

            return new HorizontalLayout(detailsBtn, deleteBtn);
        }).setHeader("Actions").setFlexGrow(0).setWidth("120px");
    }

    private void initRejectedControls() {
        refreshRejectedButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        refreshRejectedButton.addClickListener(e -> loadRejectedCertificates());

        rejectedControls = new HorizontalLayout(refreshRejectedButton);
        rejectedControls.setAlignItems(FlexComponent.Alignment.END);

        rejectedGrid.addColumn(CertificateInfo::cn).setHeader("Common Name")
                .setFlexGrow(2).setResizable(true);
        rejectedGrid.addColumn(CertificateInfo::validTo).setHeader("Valid To")
                .setFlexGrow(1).setResizable(true);
        rejectedGrid.addComponentColumn(cert -> {
            Button acceptBtn = new Button("Принять", new Icon(VaadinIcon.CHECK));
            acceptBtn.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_SUCCESS);
            acceptBtn.addClickListener(e -> acceptCertificate(cert));

            Button deleteBtn = new Button(new Icon(VaadinIcon.TRASH));
            deleteBtn.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY,
                    ButtonVariant.LUMO_ERROR);
            deleteBtn.addClickListener(e -> confirmDelete("rejected", cert));

            return new HorizontalLayout(acceptBtn, deleteBtn);
        }).setHeader("Actions").setFlexGrow(0).setWidth("200px");
    }

    // ==================== вкладки: только контент ====================

    private void showOwnCertificates() {
        content.removeAll();
        content.add(new H3("Собственные сертификаты сервера (pki/own/)"), ownControls, activeInfo);
        refreshActiveInfo();
    }

    private void showTrustedCertificates() {
        content.removeAll();
        content.add(new H3("Доверенные сертификаты (pki/trusted/)"), trustedControls, trustedGrid);
        loadTrustedCertificates();
    }

    private void showRejectedCertificates() {
        content.removeAll();
        content.add(new H3("Отклонённые сертификаты (pki/rejected/)"), rejectedControls, rejectedGrid);
        loadRejectedCertificates();
    }

    private void refreshActiveInfo() {
        activeValue.setText("pki/" + certificateService.getActiveCertificateFileName());
    }

    // ==================== данные и действия ====================

    private void loadOwnCertificates() {
        List<CertificateInfo> certs = certificateService.getOwnCertificates();
        ownCertBox.setItems(certs);
        certificateService.getActiveOwnFileName()
                .flatMap(active -> certs.stream()
                        .filter(c -> c.fileName().equals(active)).findFirst())
                .ifPresent(ownCertBox::setValue);
        refreshActiveInfo();
    }

    private void loadTrustedCertificates() {
        trustedGrid.setItems(certificateService.getTrustedCertificates());
    }

    private void loadRejectedCertificates() {
        rejectedGrid.setItems(certificateService.getRejectedCertificates());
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
                showOwnCertificates();
            } catch (Exception ex) {
                Notification.show("Ошибка создания сертификата: " + ex.getMessage(),
                        5000, Notification.Position.MIDDLE);
                log.error("Failed to create certificate", ex);
            }
        });
        dialog.open();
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
                Notification.show("Ошибка: " + ex.getMessage(), 5000, Notification.Position.MIDDLE);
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
                else if ("own".equals(folder)) loadOwnCertificates();
            } catch (Exception ex) {
                Notification.show("Ошибка: " + ex.getMessage(), 5000, Notification.Position.MIDDLE);
            }
        });
        dialog.open();
    }
}