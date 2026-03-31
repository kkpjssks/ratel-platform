package dev.ratel.api.v1;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * Lightweight liveness probe — distinct from the Spring Boot actuator health endpoint.
 *
 * <p>Returns immediately without checking dependencies, so it is suitable for
 * load-balancer liveness checks that must not fail during Redis degradation.
 */
@RestController
@RequestMapping("/v1")
public class HealthController {

    @GetMapping("/health")
    public Map<String, String> health() {
        return Map.of("status", "up");
    }
}
