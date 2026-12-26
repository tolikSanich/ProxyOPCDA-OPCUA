package com.opcproxy.ui.views.scada;

import com.opcproxy.scada.model.ScadaScreen;
import com.opcproxy.scada.model.ScadaScreenDto;
import com.opcproxy.scada.model.ScadaShapeDto;
import com.opcproxy.scada.service.ScadaScreenService;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.confirmdialog.ConfirmDialog;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.IntegerField;
import com.vaadin.flow.component.textfield.TextField;

import java.util.List;
import java.util.function.Consumer;

/**
 * CRUD мнемосхем (мини-ТЗ: минимальный CRUD + аудит).
 * Создание/удаление идут через ScadaScreenService — там correlationId,
 * source=UI и событие после коммита.
 */
public class ScadaScreenDialog extends Dialog {

    private final transient ScadaScreenService service;
    private final Grid<ScadaScreen> grid = new Grid<>();
    private final TextField code = new TextField("Код");
    private final TextField title = new TextField("Название");
    private final IntegerField width = new IntegerField("Ширина");
    private final IntegerField height = new IntegerField("Высота");
    private final Consumer<String> onOpen;

    public ScadaScreenDialog(ScadaScreenService service, Consumer<String> onOpen) {
        this.service = service;
        this.onOpen = onOpen;
        setHeaderTitle("Мнемосхемы");
        setWidth("760px");
        setHeight("560px");
        setResizable(true);

        grid.setSizeFull();
        grid.addColumn(ScadaScreen::getCode).setHeader("Код").setWidth("120px").setFlexGrow(0);
        grid.addColumn(ScadaScreen::getTitle).setHeader("Название").setFlexGrow(2);
        grid.addColumn(s -> s.getWidth() + "×" + s.getHeight())
                .setHeader("Размер").setWidth("110px").setFlexGrow(0);
        grid.addColumn(ScadaScreen::getVersion).setHeader("Версия").setWidth("80px").setFlexGrow(0);
        grid.setSelectionMode(Grid.SelectionMode.SINGLE);
        grid.addItemDoubleClickListener(e -> {
            onOpen.accept(e.getItem().getCode());
            close();
        });

        code.setPlaceholder("NPS2");
        title.setPlaceholder("Генплан НПС-2");
        width.setValue(1920);
        height.setValue(1080);
        width.setMin(100);
        height.setMin(100);
        HorizontalLayout form = new HorizontalLayout(code, title, width, height);
        form.setWidthFull();

        Button create = new Button("Создать", e -> create());
        create.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        Button open = new Button("Открыть", e -> openSelected());
        Button broken = new Button("Битые привязки", e -> reportBroken());
        broken.addThemeVariants(ButtonVariant.LUMO_TERTIARY);
        Button delete = new Button("Удалить", e -> deleteSelected());
        delete.addThemeVariants(ButtonVariant.LUMO_ERROR);

        HorizontalLayout tools = new HorizontalLayout(create, open, broken, delete);
        tools.setPadding(false);

        Span hint = new Span("Двойной клик по строке — открыть экран. "
                + "Удаление экрана не удаляет теги.");
        hint.getStyle().set("font-size", "11px").set("color", "var(--lumo-secondary-text-color)");

        VerticalLayout body = new VerticalLayout(form, tools, hint, grid);
        body.setPadding(false);
        body.setSpacing(true);
        body.setSizeFull();
        body.expand(grid);
        add(body);
        getFooter().add(new Button("Закрыть", e -> close()));
        reload();
    }

    private void reload() {
        grid.setItems(service.all());
    }

    private void create() {
        try {
            ScadaScreenDto dto = service.create(
                    ScadaScreenService.normalizeCode(code.getValue()),
                    title.getValue(),
                    width.getValue() == null ? 1920 : width.getValue(),
                    height.getValue() == null ? 1080 : height.getValue());
            code.clear();
            title.clear();
            reload();
            Notification.show("Экран «" + dto.title() + "» создан", 2500, Notification.Position.BOTTOM_END);
            onOpen.accept(dto.code());
            close();
        } catch (Exception ex) {
            Notification.show(ex.getMessage(), 5000, Notification.Position.MIDDLE);
        }
    }

    private void openSelected() {
        ScadaScreen s = grid.asSingleSelect().getValue();
        if (s == null) {
            Notification.show("Выберите экран", 2000, Notification.Position.MIDDLE);
            return;
        }
        onOpen.accept(s.getCode());
        close();
    }

    private void reportBroken() {
        ScadaScreen s = grid.asSingleSelect().getValue();
        if (s == null) {
            Notification.show("Выберите экран", 2000, Notification.Position.MIDDLE);
            return;
        }
        List<String> problems = service.brokenBindings(s.getCode());
        Dialog d = new Dialog();
        d.setHeaderTitle("Битые привязки: " + s.getCode());
        d.setWidth("620px");
        VerticalLayout v = new VerticalLayout();
        v.setPadding(false);
        if (problems.isEmpty()) {
            v.add(new Span("Все привязки живы."));
        } else {
            for (String p : problems) {
                Span line = new Span("• " + p);
                line.getStyle().set("font-size", "12px").set("color", "var(--lumo-error-text-color)");
                v.add(line);
            }
        }
        d.add(v);
        d.getFooter().add(new Button("Закрыть", e -> d.close()));
        d.open();
    }

    private void deleteSelected() {
        ScadaScreen s = grid.asSingleSelect().getValue();
        if (s == null) {
            Notification.show("Выберите экран", 2000, Notification.Position.MIDDLE);
            return;
        }
        ConfirmDialog c = new ConfirmDialog();
        c.setHeader("Удалить мнемосхему");
        c.setText("Экран «" + s.getTitle() + "» (" + s.getCode() + ") будет удалён. "
                + "Теги и их привязки к иерархии не затрагиваются.");
        c.setCancelable(true);
        c.setConfirmText("Удалить");
        c.setConfirmButtonTheme("error primary");
        c.addConfirmListener(e -> {
            try {
                service.delete(s.getId());
                reload();
                Notification.show("Экран удалён", 2500, Notification.Position.BOTTOM_END);
            } catch (Exception ex) {
                Notification.show(ex.getMessage(), 5000, Notification.Position.MIDDLE);
            }
        });
        c.open();
    }
}