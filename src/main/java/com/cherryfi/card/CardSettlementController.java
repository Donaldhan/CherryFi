package com.cherryfi.card;

import com.cherryfi.common.Req;
import java.math.BigDecimal;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 卡结算与争议 REST API：结算批次、结算指令、结算完成、拒付争议。
 */
@RestController
@RequestMapping("/api/v1/cards")
public class CardSettlementController {

    private final CardSettlementService settlementService;

    public CardSettlementController(CardSettlementService settlementService) {
        this.settlementService = settlementService;
    }

    @PostMapping("/settlements")
    public Map<String, Object> createBatch(@RequestBody Map<String, Object> body) {
        BigDecimal schemeFee = body.get("schemeFee") == null
                ? BigDecimal.ZERO : new BigDecimal(String.valueOf(body.get("schemeFee")));
        return settlementService.createBatch(
                Req.str(body, "processorCode"),
                Req.str(body, "settlementDate"),
                Req.str(body, "currency"),
                Req.lng(body, "legalEntityId"),
                schemeFee,
                Req.str(body, "idempotencyKey"));
    }

    @PostMapping("/settlements/{batchNo}/instructions")
    public Map<String, Object> instruct(@PathVariable String batchNo, @RequestBody Map<String, Object> body) {
        Long treasuryAccountId = body.get("treasuryAccountId") == null ? null : Req.lng(body, "treasuryAccountId");
        return settlementService.instruct(batchNo, treasuryAccountId);
    }

    @PostMapping("/settlements/{batchNo}/complete")
    public Map<String, Object> complete(@PathVariable String batchNo, @RequestBody Map<String, Object> body) {
        Object externalRef = body.get("externalRef");
        return settlementService.complete(batchNo, externalRef == null ? null : String.valueOf(externalRef));
    }

    @GetMapping("/settlements/{batchNo}")
    public Map<String, Object> batch(@PathVariable String batchNo) {
        return settlementService.batch(batchNo);
    }

    @GetMapping("/settlements")
    public java.util.List<Map<String, Object>> batches() {
        return settlementService.batches();
    }

    @PostMapping("/disputes")
    public Map<String, Object> createDispute(@RequestBody Map<String, Object> body) {
        return settlementService.createDispute(
                Req.str(body, "authorizationNo"),
                Req.str(body, "processorDisputeId"),
                Req.strOr(body, "type", "CHARGEBACK"),
                Req.dec(body, "amount"),
                Req.strOr(body, "reason", "chargeback"),
                Req.str(body, "idempotencyKey"));
    }

    @PostMapping("/disputes/{disputeNo}/resolve")
    public Map<String, Object> resolveDispute(@PathVariable String disputeNo, @RequestBody Map<String, Object> body) {
        return settlementService.resolveDispute(disputeNo, Req.str(body, "outcome"));
    }

    @GetMapping("/disputes/{disputeNo}")
    public Map<String, Object> dispute(@PathVariable String disputeNo) {
        return settlementService.dispute(disputeNo);
    }

    @GetMapping("/disputes")
    public java.util.List<Map<String, Object>> disputes() {
        return settlementService.disputes();
    }
}
