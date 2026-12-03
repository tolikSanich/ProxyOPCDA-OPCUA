package com.opcproxy;

import com.vaadin.flow.component.dependency.StyleSheet;
import com.vaadin.flow.component.page.AppShellConfigurator;
import com.vaadin.flow.component.page.Push;
import com.vaadin.flow.shared.communication.PushMode;
import com.vaadin.flow.shared.ui.Transport;
import com.vaadin.flow.theme.lumo.Lumo;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.security.Security;

@EnableAsync
@EnableScheduling
@SpringBootApplication
@StyleSheet(Lumo.STYLESHEET)
@StyleSheet("context://styles.css")
@Push
public class Application implements AppShellConfigurator{

    static {
        // Убираем старую версию провайдера, если она где-то загрузилась
        Security.removeProvider("BC");
        // Регистрируем современный BC
        Security.addProvider(new BouncyCastleProvider());
    }

    public static void main(String[] args) {

        SpringApplication.run(Application.class, args);
    }

}
