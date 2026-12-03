package pe.rutafija.metrics.api;

import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import pe.rutafija.metrics.application.AdminMetricsService;

@RestController
public class AdminMetricsController {

    private final AdminMetricsService metrics;

    public AdminMetricsController(AdminMetricsService metrics) {
        this.metrics = metrics;
    }

    @GetMapping("/api/v1/admin/metrics")
    @PreAuthorize("hasRole('ADMIN')")
    public ResponseEntity<AdminMetricsSnapshot> read() {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(metrics.capture());
    }
}
