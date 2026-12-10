package com.cherryfi.treasury;

import com.cherryfi.common.Req;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

/**
 * Treasury REST API：资金账户、结算、外部流水、头寸快照。
 */
@RestController
@RequestMapping("/api/v1/treasury")
public class TreasuryController {

    private final TreasuryService treasuryService;

    public TreasuryController(TreasuryService treasuryService) {
        this.treasuryService = treasuryService;
    }

    @GetMapping("/accounts")
    public List<Map<String, Object>> accounts(@RequestParam(required = false) Long legalEntityId) {
        return treasuryService.accounts(legalEntityId);
    }

    @PostMapping("/settlements")
    public Map<String, Object> createSettlement(@RequestBody Map<String, Object> body) {
        return treasuryService.createSettlement(
                Req.str(body, "settlementType"),
                Req.lng(body, "legalEntityId"),
                Req.str(body, "currency").toUpperCase(),
                Req.dec(body, "amount"),
                Req.lngOrNull(body, "sourceAccountId"),
                Req.lngOrNull(body, "targetAccountId"),
                Req.str(body, "idempotencyKey"));
    }

    @PostMapping("/settlements/{settlementNo}/complete")
    public Map<String, Object> completeSettlement(@PathVariable String settlementNo) {
        return treasuryService.completeSettlement(settlementNo);
    }

    @GetMapping("/settlements")
    public List<Map<String, Object>> settlements() {
        return treasuryService.settlements();
    }

    @PostMapping("/external-transactions")
    public Map<String, Object> importExternal(@RequestBody Map<String, Object> body) {
        return treasuryService.importExternalTransaction(
                Req.str(body, "institutionCode"),
                Req.str(body, "externalTransactionId"),
                Req.str(body, "direction").toUpperCase(),
                Req.str(body, "currency").toUpperCase(),
                Req.dec(body, "amount"),
                Req.strOr(body, "paymentReference", null));
    }

    @GetMapping("/external-transactions")
    public List<Map<String, Object>> externalTransactions(
            @RequestParam(required = false) String reconcileStatus) {
        return treasuryService.externalTransactions(reconcileStatus);
    }

    @PostMapping("/positions/snapshot")
    public List<Map<String, Object>> snapshot(@RequestBody Map<String, Object> body) {
        return treasuryService.snapshotPositions(Req.lng(body, "legalEntityId"));
    }
}
