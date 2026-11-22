package com.opcproxy.rest;

import com.opcproxy.history.HistoryQueryService;
import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.*;

import java.time.Instant;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api/v1/tags")
@RequiredArgsConstructor
public class HistoryApiController {

    private final HistoryQueryService query;

    @GetMapping("/{id}/history")
    public List<Map<String, Object>> history(
            @PathVariable Long id,
            @RequestParam(required = false) String start,
            @RequestParam(required = false) String end,
            @RequestParam(defaultValue = "1000") int max) {
        Instant s = start != null ? Instant.parse(start) : Instant.now().minusSeconds(3600);
        Instant e = end != null ? Instant.parse(end) : Instant.now();
        return query.raw(id, s, e, max, false).stream()
                .map(x -> Map.<String, Object>of(
                        "ts", x.ts().toString(),
                        "value", x.num() != null ? x.num() : (x.txt() != null ? x.txt() : ""),
                        "quality", x.quality()))
                .toList();
    }
}