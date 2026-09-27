package com.opcproxy.ui.views;

import com.opcproxy.security.CertificateService.CertificateInfo;
import com.vaadin.flow.component.Component;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.dialog.Dialog;
import com.vaadin.flow.component.html.*;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.theme.lumo.LumoUtility;

import java.time.LocalDate;

/**
 * Диалог просмотра деталей сертификата.
 */
public class CertificateDetailsDialog extends Dialog {

    public CertificateDetailsDialog(CertificateInfo cert) {
        setHeaderTitle("Детали сертификата: " + cert.cn());
        setWidth("600px");
        setCloseOnOutsideClick(true);

        VerticalLayout content = new VerticalLayout();
        content.setPadding(false);

        // Основная информация
        content.add(createSection("Основная информация",
                createRow("Common Name (CN)", cert.cn()),
                createRow("Subject", cert.subject()),
                createRow("Issuer", cert.issuer()),
                createRow("Valid From", cert.validFrom().toString()),
                createRow("Valid To", cert.validTo().toString()),
                createRow("Status", getStatusText(cert))
        ));

        // Ключ
        content.add(createSection("Ключ",
                createRow("Algorithm", cert.keyAlgorithm()),
                createRow("Key Size", cert.keySize() + " bits"),
                createRow("Strength", cert.weakKey() ? "⚠️ WEAK (< 2048)" : "✅ STRONG")
        ));

        // SAN
        if (!cert.sans().isEmpty()) {
            content.add(createSection("Subject Alternative Names (SAN)",
                    cert.sans().stream()
                            .map(san -> new Div(san))
                            .toArray(Div[]::new)
            ));
        }

        // Предупреждения
        if (cert.isExpired() || cert.expiresSoon() || cert.weakKey()) {
            Div warnings = new Div();
            warnings.addClassNames(LumoUtility.Padding.MEDIUM, LumoUtility.Background.ERROR_10,
                    LumoUtility.BorderRadius.MEDIUM, LumoUtility.Margin.Top.MEDIUM);

            if (cert.isExpired()) {
                warnings.add(new Div("❌ Сертификат истёк " + cert.validTo()));
            }
            if (cert.expiresSoon()) {
                warnings.add(new Div("⚠️ Сертификат истекает через " +
                        java.time.temporal.ChronoUnit.DAYS.between(LocalDate.now(), cert.validTo()) + " дней"));
            }
            if (cert.weakKey()) {
                warnings.add(new Div("⚠️ Слабый ключ: " + cert.keySize() + " bits (рекомендуется 2048+)"));
            }
            content.add(warnings);
        }

        Button closeButton = new Button("Закрыть", e -> close());
        closeButton.addThemeVariants(ButtonVariant.LUMO_PRIMARY);

        content.add(closeButton);
        add(content);
    }

    private Div createSection(String title, Component... items) {
        Div section = new Div();
        section.addClassNames(LumoUtility.Margin.Bottom.MEDIUM);
        section.add(new H3(title));
        for (Component item : items) {
            section.add(item);
        }
        return section;
    }

    private Div createRow(String label, String value) {
        Div row = new Div();
        row.addClassNames(LumoUtility.Display.FLEX, LumoUtility.Gap.SMALL, LumoUtility.Margin.Bottom.XSMALL);

        Span labelSpan = new Span(label + ":");
        // ИСПРАВЛЕНО: используем Span с жирным начертанием вместо несуществующего Strong
        Span valueSpan = new Span(value);
        valueSpan.addClassNames(LumoUtility.FontWeight.BOLD);

        row.add(labelSpan, valueSpan);
        return row;
    }

    private String getStatusText(CertificateInfo cert) {
        if (cert.isExpired()) return "❌ EXPIRED";
        if (cert.expiresSoon()) return "⚠️ EXPIRING SOON";
        return "✅ VALID";
    }
}