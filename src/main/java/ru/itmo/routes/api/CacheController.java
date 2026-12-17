package ru.itmo.routes.api;

import jakarta.validation.Valid;
import org.springframework.http.MediaType;
import org.springframework.web.bind.annotation.*;
import ru.itmo.routes.cache.L2CacheStatsService;
import ru.itmo.routes.dto.Requests.CacheLoggingInput;
import ru.itmo.routes.dto.Views.CacheStatsView;

@RestController
@RequestMapping(path = "/api/cache", produces = MediaType.APPLICATION_JSON_VALUE)
public class CacheController {
    private final L2CacheStatsService cacheStats;

    public CacheController(L2CacheStatsService cacheStats) {
        this.cacheStats = cacheStats;
    }

    @GetMapping("/logging")
    public CacheStatsView status() {
        return cacheStats.status();
    }

    @PutMapping(path = "/logging", consumes = MediaType.APPLICATION_JSON_VALUE)
    public CacheStatsView update(@Valid @RequestBody CacheLoggingInput input) {
        return cacheStats.setLoggingEnabled(input.enabled);
    }
}
