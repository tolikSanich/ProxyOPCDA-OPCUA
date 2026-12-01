package com.opcproxy.config;

import com.opcproxy.ui.views.LoginView;
import com.vaadin.flow.spring.security.VaadinSecurityConfigurer;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.config.Customizer;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;

@Configuration
@EnableMethodSecurity
public class SecurityConfig {

    /**
     * FIX §2.3 (FR-SEC-05): Swagger открыт ТОЛЬКО при явном включении.
     * Дефолт false (fail-closed): в проде /swagger-ui и /v3/api-docs
     * требуют аутентификации, а генерация документации отключается
     * springdoc.*.enabled=false в prod-профиле.
     */
    @Value("${app.swagger.enabled:false}")
    private boolean swaggerEnabled;

    @Bean
    public SecurityFilterChain securityFilterChain(HttpSecurity http) throws Exception {
        http
                .authorizeHttpRequests(auth -> {
                    // REST и actuator. anyRequest() ЗДЕСЬ НЕ ВЫЗЫВАТЬ:
                    // VaadinSecurityConfigurer в init() сам добавляет матчеры
                    // внутренних URL Vaadin и catch-all правило. anyRequest()
                    // «запечатывает» реестр → IllegalStateException
                    // "Can't configure requestMatchers after anyRequest".
                    // Доступ к Vaadin-view регулируется аннотациями
                    // @RolesAllowed / @PermitAll на классах view (RBAC).
                    auth.requestMatchers("/api/v1/**").authenticated()
                            .requestMatchers("/actuator/health", "/actuator/health/**",
                                    "/actuator/info").permitAll()
                            .requestMatchers("/actuator/**").hasRole("ADMIN");
                    if (swaggerEnabled) {
                        auth.requestMatchers("/swagger-ui/**", "/swagger-ui.html",
                                "/v3/api-docs/**").permitAll();
                    }
                })
                .csrf(csrf -> csrf.ignoringRequestMatchers("/api/v1/**"))
                .httpBasic(Customizer.withDefaults())
                .with(VaadinSecurityConfigurer.vaadin(),
                        vaadinSecurity -> vaadinSecurity.loginView(LoginView.class));
        return http.build();
    }

    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder(10);
    }
}