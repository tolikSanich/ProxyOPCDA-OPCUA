package com.opcproxy;

import com.opcproxy.config.JasyptConfig;
import org.jasypt.encryption.StringEncryptor;
import org.springframework.boot.Banner;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;

public class RepairPassword {
    public static void main(String[] args) {
        if (args.length < 2) {
            System.err.println("Использование: RepairPassword <master> <plain-password>");
            return;
        }
        System.setProperty("jasypt.encryptor.password", args[0]);
        // P1-10: ТОЛЬКО шифратор — без Application (иначе OPC DA/MQTT/UA стартуют
        // и конфликтуют портами 4840/8080 с живым экземпляром шлюза)
        try (var ctx = new SpringApplicationBuilder(JasyptConfig.class)
                .web(WebApplicationType.NONE)
                .bannerMode(Banner.Mode.OFF)
                .logStartupInfo(false)
                .run()) {
            System.out.println("ENC(" + ctx.getBean(StringEncryptor.class).encrypt(args[1]) + ")");
        }

    }
}
