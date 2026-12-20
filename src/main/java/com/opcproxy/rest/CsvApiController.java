package com.opcproxy.rest;

import com.opcproxy.csv.CsvTagService;
import com.opcproxy.persistence.audit.AuditContext;
import com.opcproxy.persistence.audit.AuditEvent;
import com.opcproxy.persistence.audit.AuditService;
import com.opcproxy.rest.dto.RestDtos.ImportResultDto;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.annotation.security.RolesAllowed;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.*;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

import java.nio.charset.StandardCharsets;
import java.util.UUID;

/**
 * Импорт/экспорт тегов по REST (ТЗ §5.7, §5.9).
 *
 * <p>Этап 5: операции аудируются с источником REST. Импорт получает
 * correlationId и выставляет {@link AuditContext} на время вызова —
 * построчные записи AuditInterceptor связываются в одну операцию (AU-03),
 * плюс пишется сводная строка IMPORT с итогом.
 */
@Slf4j
@Tag(name = "CSV", description = "Импорт/экспорт тегов (ТЗ §5.7, §5.9)")
@RestController
@RequestMapping("/api/v1")
@RequiredArgsConstructor
@RolesAllowed({"ADMIN", "OPERATOR"})
public class CsvApiController {

    private final CsvTagService csvTagService;
    private final AuditService auditService;

    @Operation(summary = "Экспорт всех тегов в CSV")
    @GetMapping(value = "/export/csv", produces = "text/csv;charset=UTF-8")
    public ResponseEntity<byte[]> exportCsv() throws Exception {
        byte[] body = csvTagService.exportAll();
        audit("EXPORT", null, "source=REST; format=CSV; bytes=" + (body == null ? 0 : body.length), null);
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=tags-export.csv")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(body);
    }

    @Operation(summary = "Скачать шаблон CSV")
    @GetMapping(value = "/export/template", produces = "text/csv;charset=UTF-8")
    public ResponseEntity<byte[]> template() throws Exception {
        // Шаблон не содержит данных конфигурации — не аудируем, чтобы не шуметь.
        return ResponseEntity.ok()
                .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=tags-template.csv")
                .contentType(new MediaType("text", "csv", StandardCharsets.UTF_8))
                .body(csvTagService.template());
    }

    @Operation(summary = "Импорт CSV (multipart; mode=merge|replace)")
    @PostMapping(value = "/import/csv", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    @RolesAllowed({"ADMIN", "OPERATOR"})
    public ImportResultDto importCsv(@RequestParam("file") MultipartFile file,
                                     @RequestParam(defaultValue = "merge") String mode) throws Exception {
        if (file.isEmpty()) {
            throw new IllegalArgumentException("Файл не передан");
        }
        if (!"merge".equals(mode) && !"replace".equals(mode)) {
            throw new IllegalArgumentException("mode должен быть merge или replace");
        }

        String corr = UUID.randomUUID().toString();
        String actor = currentActor();
        String fileName = file.getOriginalFilename();
        AuditContext.set(corr);
        try {
            var report = csvTagService.importCsv(file.getInputStream(), "replace".equals(mode));
            String summary = "source=REST; mode=" + mode
                    + "; file=" + (fileName == null ? "?" : fileName)
                    + "; total=" + report.total()
                    + "; created=" + report.created()
                    + "; updated=" + report.updated()
                    + "; errors=" + report.errors().size();

            if (report.hasErrors()) {
                // importCsv коммитит валидные строки и возвращает ошибки по остальным:
                // факт частичного применения обязан попасть в аудит до выброса 400.
                var first = report.errors().get(0);
                audit("IMPORT", "result=PARTIAL; " + summary
                        + "; firstError=line " + first.line() + ": " + first.error(), corr);
                throw new IllegalArgumentException("Ошибки валидации: "
                        + first.line() + ": " + first.error());
            }
            audit("IMPORT", "result=SUCCESS; " + summary, corr);
            return new ImportResultDto(report.total(), report.created(), report.updated(), 0);
        } catch (IllegalArgumentException e) {
            throw e;   // аудит уже записан выше для PARTIAL; валидацию входа не аудируем
        } catch (Exception e) {
            audit("IMPORT", "result=FAILED; source=REST; mode=" + mode
                    + "; file=" + (fileName == null ? "?" : fileName)
                    + "; error=" + e.getMessage(), corr);
            throw e;
        } finally {
            AuditContext.clear();
        }
    }

    /** Сводная запись аудита: entityId=null — операция над множеством объектов. */
    private void audit(String action, String newValue, String correlationId) {
        audit(action, null, newValue, correlationId);
    }

    private void audit(String action, Long entityId, String newValue, String correlationId) {
        try {
            auditService.handleAuditEvent(new AuditEvent(entityId, "Tag", action,
                    null, newValue, currentActor(), null, correlationId));
        } catch (Exception ex) {
            log.warn("Аудит REST {} не записан: {}", action, ex.toString());
        }
    }

    private static String currentActor() {
        var auth = SecurityContextHolder.getContext().getAuthentication();
        return auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getName())
                ? auth.getName() : "system";
    }

    /** RBAC: отказ method security (@RolesAllowed) → 403, а не 500 через internal(). */
    @ExceptionHandler(AccessDeniedException.class)
    public ProblemDetail forbidden(AccessDeniedException e) {
        ProblemDetail pd = ProblemDetail.forStatusAndDetail(HttpStatus.FORBIDDEN,
                "Недостаточно прав для операции");
        pd.setTitle("Forbidden");
        return pd;
    }
}