package com.opcproxy.rest;

import com.opcproxy.config.AppRestartService;
import jakarta.annotation.security.RolesAllowed;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/** Рестарт шлюза (ТЗ 4.2 §6.7): только ADMIN. */
@RestController
@RequestMapping("/api/v1/maintenance")
@RequiredArgsConstructor
@RolesAllowed("ADMIN")
public class MaintenanceApiController {

    private final AppRestartService restartService;

    @PostMapping("/restart")
    public Map<String, String> restart() {
        restartService.restart();
        return Map.of("status", "restarting");
    }
}