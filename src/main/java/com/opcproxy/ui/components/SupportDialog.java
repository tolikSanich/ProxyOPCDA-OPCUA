package com.opcproxy.ui.components;

import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.Anchor;
import com.vaadin.flow.component.html.Paragraph;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.textfield.TextArea;

/**
 * Обращение в техподдержку. Модуль обращений — этап 9+, поэтому форма
 * показывается, но отправка не выполняется: контакты и черновик письма.
 */
public class SupportDialog extends Dialog {

    public SupportDialog() {
        setHeaderTitle("Техническая поддержка");
        setWidth("480px");
        setCloseOnOutsideClick(true);

        Paragraph note = new Paragraph(
                "Модуль обращений находится в разработке. Пока письмо можно "
                        + "отправить почтой — тема и описание сохранятся в черновике.");
        note.getStyle().set("font-size", "13px").set("margin-top", "0");

        TextArea message = new TextArea("Описание проблемы");
        message.setWidthFull();
        message.setMinHeight("120px");
        message.setPlaceholder("Что произошло, на каком экране, время инцидента…");

        Anchor mail = new Anchor("mailto:support@opcproxy.local"
                + "?subject=OPC%20DA-UA%20Proxy%20%E2%80%94%20%D0%BE%D0%B1%D1%80%D0%B0%D1%89%D0%B5%D0%BD%D0%B8%D0%B5",
                "support@opcproxy.local");
        mail.getElement().setAttribute("target", "_blank");

        Span phone = new Span("Телефон: +7 (000) 000-00-00");
        phone.getStyle().set("font-size", "12px")
                .set("color", "var(--lumo-secondary-text-color)");

        Button send = new Button("Отправить обращение", VaadinIcon.PAPERPLANE.create());
        send.addThemeVariants(ButtonVariant.LUMO_PRIMARY);
        send.setEnabled(false);
        send.setTooltipText("Отправка появится после реализации модуля обращений");

        Button close = new Button("Закрыть", e -> close());
        close.addThemeVariants(ButtonVariant.LUMO_TERTIARY);

        VerticalLayout body = new VerticalLayout(note, message, mail, phone);
        body.setPadding(false);
        body.setSpacing(false);
        add(body);
        getFooter().add(close, send);
    }
}