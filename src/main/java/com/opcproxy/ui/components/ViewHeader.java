package com.opcproxy.ui.components;

import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.orderedlayout.FlexComponent;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.tabs.Tab;
import com.vaadin.flow.component.tabs.Tabs;

/**
 * Единая шапка экранов «Серверы и теги»: заголовок, переключатель режима
 * и правая область (счётчики/подписи). Одинаковая на обоих экранах —
 * раньше один использовал вкладки, другой ссылки, вид «прыгал».
 *
 * <p>Навигация строковая ("masterdetail"/"plant") — без импорта view-классов
 * и без зависимости от текущего роута.
 */
public class ViewHeader extends HorizontalLayout {

    public enum Mode { SERVERS, PLANT }

    public ViewHeader(Mode current, Component... right) {
        getElement().getClassList().add("opc-bar");
        setWidthFull();
        setPadding(false);
        setSpacing(false);
        setAlignItems(FlexComponent.Alignment.CENTER);
        getStyle().set("gap", "12px").set("padding", "6px 10px")
                .set("flex", "none")
                .set("border-bottom", "1px solid var(--lumo-contrast-10pct)");

        Span title = new Span("Серверы и теги");
        title.getElement().getClassList().add("opc-bar__t");
        title.getStyle().set("font-size", "15px").set("font-weight", "700")
                .set("white-space", "nowrap");

        Tab servers = new Tab("По серверам");
        Tab plant = new Tab("По структуре завода");
        Tabs tabs = new Tabs(servers, plant);
        tabs.getElement().getClassList().add("opc-seg");
        tabs.setSelectedTab(current == Mode.PLANT ? plant : servers);
        tabs.addSelectedChangeListener(e -> {
            if (!e.isFromClient()) {
                return;
            }
            String target = e.getSelectedTab() == plant ? "plant" : "masterdetail";
            getUI().ifPresent(ui -> ui.navigate(target));
        });

        add(title, tabs);

        if (right != null && right.length > 0) {
            HorizontalLayout box = new HorizontalLayout(right);
            box.setPadding(false);
            box.setSpacing(false);
            box.setAlignItems(FlexComponent.Alignment.CENTER);
            box.getStyle().set("gap", "10px").set("margin-left", "auto");
            add(box);
        }
    }
}