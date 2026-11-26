package com.opcproxy.ui.views;

import com.opcproxy.opcda.credentials.LegacyCredentialsMigrationService;
import com.opcproxy.opcda.credentials.LegacyCredentialsMigrationService.Plan;
import com.opcproxy.opcda.credentials.LegacyCredentialsMigrationService.Result;
import com.opcproxy.ui.MainLayout;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Div;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.FlexLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextArea;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.spring.security.AuthenticationContext;
import jakarta.annotation.security.RolesAllowed;

import java.util.List;

/** Этап 9: перенос legacy-кредов подключений в user_opc + привязки. */
@PageTitle("Миграция учётных данных")
@Route(value = "credentials-migration", layout = MainLayout.class)
@RolesAllowed("ADMIN")
public class CredentialsMigrationView extends VerticalLayout {

    private final transient LegacyCredentialsMigrationService service;
    private final transient AuthenticationContext auth;

    private final Grid<Plan> grid = new Grid<>();
    private final Span summary = new Span();
    private final TextArea log = new TextArea("Протокол");

    public CredentialsMigrationView(LegacyCredentialsMigrationService service,
                                    AuthenticationContext auth) {
        this.service = service;
        this.auth = auth;

        setSizeFull();
        setPadding(false);
        setSpacing(false);
        getStyle().set("background", "linear-gradient(180deg,#f7f9fc,#eef2f7)");

        add(header(), toolbar(), body());
        expand(body());
        refresh();
    }

    private Component header() {
        H2 t = new H2("Этап 9 · Миграция учётных данных");
        t.getStyle().set("margin", "0").set("color", "#fff").set("font-size", "22px");
        Span s = new Span("opc_da_connection.username/password → user_opc + привязка. "
                + "Шифротекст переносится дословно, исходные значения сохраняются в бэкап.");
        s.getStyle().set("color", "rgba(255,255,255,.85)").set("font-size", "13px");
        VerticalLayout box = new VerticalLayout(t, s);
        box.setPadding(false);
        box.setSpacing(false);
        Div d = new Div(box);
        d.setWidthFull();
        d.getStyle().set("padding", "16px 20px")
                .set("background", "linear-gradient(118deg,#4a148c 0%,#6a1b9a 40%,#00838f 100%)")
                .set("box-shadow", "0 10px 30px rgba(74,20,140,.26)");
        return d;
    }

    private Component toolbar() {
        Button analyze = new Button("Проверить (dry-run)", VaadinIcon.SEARCH.create(), e -> refresh());
        Button run = new Button("Перенести", VaadinIcon.ARROW_RIGHT.create(), e -> confirmMigrate());
        run.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        summary.getStyle().set("font-size", "13px").set("font-weight", "600");

        FlexLayout f = new FlexLayout(analyze, run, summary);
        f.setAlignItems(FlexComponent.Alignment.CENTER);
        f.setFlexWrap(FlexLayout.FlexWrap.WRAP);
        f.getStyle().set("gap", "14px").set("padding", "12px 20px").set("width", "100%")
                .set("background", "rgba(255,255,255,.92)")
                .set("border-bottom", "1px solid rgba(74,20,140,.12)");
        return f;
    }

    private Component body() {
        grid.addColumn(Plan::connectionId).setHeader("ID").setWidth("70px").setFlexGrow(0);
        grid.addColumn(Plan::connectionName).setHeader("Подключение").setFlexGrow(1);
        grid.addColumn(Plan::username).setHeader("Legacy username").setFlexGrow(0).setWidth("160px");
        grid.addColumn(Plan::domain).setHeader("Domain").setFlexGrow(0).setWidth("150px");
        grid.addColumn(p -> p.userId() == null ? "—" : p.userId())
                .setHeader("user_opc").setWidth("100px").setFlexGrow(0);
        grid.addColumn(p -> p.bindingId() == null ? "нет" : "есть")
                .setHeader("Привязка").setWidth("100px").setFlexGrow(0);
        grid.addComponentColumn(p -> {
            Span chip = new Span(p.action());
            String bg = switch (p.action()) {
                case "ERROR", "MANUAL" -> "#c62828";
                case "CLEAR_ONLY" -> "#2e7d32";
                case "CREATE_USER_AND_BIND" -> "#6a1b9a";
                default -> "#00838f";
            };
            chip.getStyle().set("font-size", "11px").set("font-weight", "700").set("color", "#fff")
                    .set("padding", "2px 8px").set("border-radius", "999px").set("background", bg);
            chip.getElement().setAttribute("title", p.problem());
            return chip;
        }).setHeader("Действие").setWidth("210px").setFlexGrow(0);
        grid.addColumn(Plan::problem).setHeader("Проблема").setFlexGrow(1);
        grid.setEmptyStateText("Legacy-кредов не осталось — Этап 9 по данным завершён");
        grid.setSizeFull();

        log.setWidthFull();
        log.setReadOnly(true);
        log.setHeight("180px");

        VerticalLayout wrap = new VerticalLayout(grid, log);
        wrap.setPadding(true);
        wrap.setWidthFull();
        wrap.getStyle().set("min-height", "0");
        wrap.expand(grid);
        return wrap;
    }

    private void refresh() {
        List<Plan> plans = service.analyze();
        grid.setItems(plans);
        long err = plans.stream()
                .filter(p -> "ERROR".equals(p.action()) || "MANUAL".equals(p.action())).count();
        summary.setText("Подключений с legacy-кредами: " + plans.size() + " · проблемных: " + err);
        summary.getStyle().set("color", err > 0 ? "#c62828" : plans.isEmpty() ? "#2e7d32" : "#4a148c");
    }

    private void confirmMigrate() {
        List<Plan> plans = service.analyze();
        if (plans.isEmpty()) {
            Notification.show("Нечего переносить");
            return;
        }
        ConfirmDialog c = new ConfirmDialog();
        c.setHeader("Перенести учётные данные?");
        c.setText("Будет обработано подключений: " + plans.size()
                + ". Исходные значения сохранятся в legacy_credential_backup, "
                + "поля username/password_encrypted в подключениях будут очищены. "
                + "Операция выполняется в одной транзакции.");
        c.setCancelable(true);
        c.setConfirmText("Перенести");
        c.addConfirmListener(e -> {
            try {
                Result r = service.migrate(auth.getPrincipalName().orElse("admin"));
                log.setValue(String.join("\n", r.messages()));
                Notification.show("Перенесено: " + r.migrated() + ", ошибок: " + r.errors(),
                        4000, Notification.Position.BOTTOM_END);
            } catch (Exception ex) {
                log.setValue("ОТКАТ транзакции:\n" + ex.getMessage());
                Notification.show("Перенос отменён: " + ex.getMessage(),
                        6000, Notification.Position.MIDDLE);
            }
            refresh();
        });
        c.open();
    }
}