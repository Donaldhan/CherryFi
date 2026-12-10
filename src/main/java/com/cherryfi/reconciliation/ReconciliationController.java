package com.cherryfi.reconciliation;

import com.cherryfi.common.Req;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 对账 REST API。
 */
@RestController
@RequestMapping("/api/v1/reconciliation")
public class ReconciliationController {

    private final ReconciliationService reconciliationService;

    public ReconciliationController(ReconciliationService reconciliationService) {
        this.reconciliationService = reconciliationService;
    }

    @PostMapping("/tasks")
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        return reconciliationService.createTask(
                Req.str(body, "taskType"),
                Req.lngOrNull(body, "legalEntityId"),
                Req.strOr(body, "currency", null),
                Req.strOr(body, "businessDate", null));
    }

    @PostMapping("/tasks/{taskNo}/run")
    public Map<String, Object> run(@PathVariable String taskNo) {
        return reconciliationService.run(taskNo);
    }

    @GetMapping("/tasks/{taskNo}")
    public Map<String, Object> task(@PathVariable String taskNo) {
        return reconciliationService.task(taskNo);
    }

    @GetMapping("/tasks")
    public List<Map<String, Object>> tasks() {
        return reconciliationService.tasks();
    }

    @GetMapping("/tasks/{taskNo}/differences")
    public List<Map<String, Object>> differences(@PathVariable String taskNo) {
        return reconciliationService.differences(taskNo);
    }
}
