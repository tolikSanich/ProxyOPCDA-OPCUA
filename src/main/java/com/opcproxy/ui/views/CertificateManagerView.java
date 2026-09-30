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
import com.vaadin.flow.theme.lumo.LumoUtility;
import lombok.extern.slf4j.Slf4j;

import java.util.List;

/**
 * Экран управления сертификатами OPC UA (ТЗ §5.5.2).
 * Теперь является компонентом для встраивания в SettingsView.
 *
 * Вкладки:
 * - Own: собственные сертификаты сервера (pki/own/)
 * - Trusted: доверенные сертификаты (pki/trusted/)
 * - Rejected: отклонённые сертификаты (pki/rejected/)
 */
@Slf4j
// УДАЛЕНО: @PageTitle и @Route, так как теперь это компонент внутри SettingsView
public class CertificateManagerView extends VerticalLayout {

    private final CertificateService certificateService;
    private final Tabs tabs = new Tabs();
    private final VerticalLayout content = new VerticalLayout();

    private boolean suppressActiveChange = false;

    // Own certificates
    private final ComboBox<CertificateInfo> ownCertBox = new ComboBox<>("Активный сертификат сервера");
    private final Button createCertButton = new Button("Создать сертификат", new Icon(VaadinIcon.PLUS));
    private final Button refreshOwnButton = new Button("Обновить", new Icon(VaadinIcon.REFRESH));

    // Trusted certificates
    private final Grid<CertificateInfo> trustedGrid = new Grid<>();
    private final Upload uploadTrusted = new Upload();
    private final Button refreshTrustedButton = new Button("Обновить", new Icon(VaadinIcon.REFRESH));

    // Rejected certificates
    private final Grid<CertificateInfo> rejectedGrid = new Grid<>();
    private final Button refreshRejectedButton = new Button("Обновить", new Icon(VaadinIcon.REFRESH));

    public CertificateManagerView(CertificateService certificateService) {
        this.certificateService = certificateService;

        addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Gap.MEDIUM);
        setSizeFull();

        createHeader();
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

    // ==================== OWN CERTIFICATES ====================
    private void showOwnCertificates() {
        content.removeAll();
        H3 title = new H3("Собственные сертификаты сервера (pki/own/)");

        ownCertBox.setItemLabelGenerator(CertificateInfo::displayName);
        ownCertBox.setWidth("400px");
        ownCertBox.addValueChangeListener(e -> {
            if (e.getValue() != null) {
                certificateService.setActiveOwnCertificate(e.getValue().fileName());
                Notification.show("Активный: " + e.getValue().cn()
                                + " — применится после перезапуска приложения",
                        4000, Notification.Position.BOTTOM_END);
                refreshActiveInfo();   // подпись ниже обновится при следующем открытии вкладки
            }
        });

        createCertButton.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        createCertButton.addClickListener(e -> createCertificate());

        refreshOwnButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        refreshOwnButton.addClickListener(e -> loadOwnCertificates());

        // P1-4: сброс на дефолт — активный по умолчанию лежит в корне pki/,
        // в own/ его нет, поэтому отдельная кнопка, а не пункт комбобокса
        Button resetActive = new Button("Сбросить на pki/server.der", new Icon(VaadinIcon.UNLINK));
        resetActive.addThemeVariants(ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_SMALL);
        resetActive.addClickListener(e -> {
            certificateService.resetActiveToDefault();
            loadOwnCertificates();
            Notification.show("Активный сертификат сброшен на pki/server.der "
                            + "— применится после перезапуска приложения",
                    4000, Notification.Position.BOTTOM_END);
        });

        HorizontalLayout controls = new HorizontalLayout(ownCertBox, createCertButton,
                refreshOwnButton, resetActive);
        controls.setAlignItems(FlexComponent.Alignment.END);
        controls.setWidthFull();

        content.add(title, controls);
        content.add(activeInfoDiv());   // P1-4: честная сводка «кто сейчас активный»
    }

    /** Сводка активного сертификата (значение читает и UaCertificateManager при старте). */
    private Div activeInfoDiv() {
        Div currentInfo = new Div();
        currentInfo.addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Background.CONTRAST_5,
                LumoUtility.BorderRadius.MEDIUM, LumoUtility.Margin.Top.MEDIUM);
        Span labelText = new Span("Текущий активный сертификат: ");
        labelText.addClassNames(LumoUtility.FontWeight.BOLD);
        Span valueText = new Span("pki/" + certificateService.getActiveCertificateFileName());
        Span note = new Span("  (изменения применяются при перезапуске приложения — Settings → Restart)");
        note.addClassNames(LumoUtility.FontSize.SMALL, LumoUtility.TextColor.SECONDARY);
        currentInfo.add(labelText, valueText, note);
        return currentInfo;
    }

    private void refreshActiveInfo() {
        // Контент вкладки пересобирается при переключении — обновление происходит
        // автоматически в showOwnCertificates(); метод оставлен как точка расширения.
    }

    private void loadOwnCertificates() {
        List<CertificateInfo> certs = certificateService.getOwnCertificates();
        ownCertBox.setItems(certs);
        certificateService.getActiveOwnFileName()
                .flatMap(active -> certs.stream()
                        .filter(c -> c.fileName().equals(active)).findFirst())
                .ifPresent(ownCertBox::setValue);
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
                content.removeAll();
                showOwnCertificates();   // перерисовать сводку активного
            } catch (Exception ex) {
                Notification.show("Ошибка создания сертификата: " + ex.getMessage(),
                        5000, Notification.Position.MIDDLE);
                log.error("Failed to create certificate", ex);
            }
        });
        dialog.open();
    }




    // ==================== TRUSTED CERTIFICATES ====================
    private void showTrustedCertificates() {
        content.removeAll();
        H3 title = new H3("Доверенные сертификаты (pki/trusted/)");

        MemoryBuffer buffer = new MemoryBuffer();
        uploadTrusted.setReceiver(buffer);
        uploadTrusted.setAcceptedFileTypes(".der", ".cer");
        uploadTrusted.setMaxFileSize(1_048_576); // 1 MB

        uploadTrusted.addSucceededListener(e -> {
            try {
                String fileName = e.getFileName();
                byte[] contentBytes = buffer.getInputStream().readAllBytes();
                certificateService.uploadCertificate(fileName, contentBytes, "trusted");
                Notification.show("Сертификат загружен: " + fileName, 3000, Notification.Position.BOTTOM_END);
                loadTrustedCertificates();
            } catch (Exception ex) {
                Notification.show("Ошибка загрузки: " + ex.getMessage(), 5000, Notification.Position.MIDDLE);
            }
        });

        uploadTrusted.addFailedListener(e -> {
            Notification.show("Загрузка не удалась: " + e.getReason().getMessage(),
                    5000, Notification.Position.MIDDLE);
        });

        refreshTrustedButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        refreshTrustedButton.addClickListener(e -> loadTrustedCertificates());

        HorizontalLayout controls = new HorizontalLayout(uploadTrusted, refreshTrustedButton);
        controls.setAlignItems(FlexComponent.Alignment.END);

        trustedGrid.addColumn(CertificateInfo::cn).setHeader("Common Name").setFlexGrow(2);
        trustedGrid.addColumn(CertificateInfo::validTo).setHeader("Valid To").setFlexGrow(1);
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
            deleteBtn.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_ERROR);
            deleteBtn.addClickListener(e -> confirmDelete("trusted", cert));

            return new HorizontalLayout(detailsBtn, deleteBtn);
        }).setHeader("Actions").setFlexGrow(0).setWidth("120px");

        content.add(title, controls, trustedGrid);
        loadTrustedCertificates();
    }

    private void loadTrustedCertificates() {
        trustedGrid.setItems(certificateService.getTrustedCertificates());
    }

    // ==================== REJECTED CERTIFICATES ====================
    private void showRejectedCertificates() {
        content.removeAll();
        H3 title = new H3("Отклонённые сертификаты (pki/rejected/)");

        refreshRejectedButton.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        refreshRejectedButton.addClickListener(e -> loadRejectedCertificates());

        HorizontalLayout controls = new HorizontalLayout(refreshRejectedButton);
        controls.setAlignItems(FlexComponent.Alignment.END);

        rejectedGrid.addColumn(CertificateInfo::cn).setHeader("Common Name").setFlexGrow(2);
        rejectedGrid.addColumn(CertificateInfo::validTo).setHeader("Valid To").setFlexGrow(1);
        rejectedGrid.addComponentColumn(cert -> {
            Button acceptBtn = new Button("Принять", new Icon(VaadinIcon.CHECK));
            acceptBtn.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_SUCCESS);
            acceptBtn.addClickListener(e -> acceptCertificate(cert));

            Button deleteBtn = new Button(new Icon(VaadinIcon.TRASH));
            deleteBtn.addThemeVariants(ButtonVariant.LUMO_SMALL, ButtonVariant.LUMO_TERTIARY, ButtonVariant.LUMO_ERROR);
            deleteBtn.addClickListener(e -> confirmDelete("rejected", cert));

            return new HorizontalLayout(acceptBtn, deleteBtn);
        }).setHeader("Actions").setFlexGrow(0).setWidth("200px");

        content.add(title, controls, rejectedGrid);
        loadRejectedCertificates();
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
                Notification.show("Сертификат принят: " + cert.cn(), 3000, Notification.Position.BOTTOM_END);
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