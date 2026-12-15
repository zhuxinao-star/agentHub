package com.agenthub.api;

import com.agenthub.cfg.Config;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 高危操作审计查询（从 ApiController 按领域拆出的第一块）：
 * 只读 runtime/data/audit.log 尾部，新的在前，给界面/核对/排查用。
 */
@RestController
public class AuditController {
    private final Config cfg;

    public AuditController(Config cfg) { this.cfg = cfg; }

    @GetMapping("/api/audit/high-risk")
    Map<String, Object> recent(@RequestParam(required = false, defaultValue = "50") int limit) {
        return HighRiskAudit.recent(cfg.dataDir, Math.max(1, Math.min(200, limit)));
    }
}
