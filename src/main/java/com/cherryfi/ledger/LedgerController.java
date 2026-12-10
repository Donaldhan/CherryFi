package com.cherryfi.ledger;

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
 * 账务查询与冲正 API。
 */
@RestController
@RequestMapping("/api/v1/ledger")
public class LedgerController {

    private final LedgerService ledgerService;

    public LedgerController(LedgerService ledgerService) {
        this.ledgerService = ledgerService;
    }

    @GetMapping("/accounts/{accountNo}/balance")
    public Map<String, Object> balance(@PathVariable String accountNo) {
        return ledgerService.getBalance(accountNo);
    }

    @GetMapping("/accounts/{accountNo}/entries")
    public List<Map<String, Object>> entries(@PathVariable String accountNo) {
        return ledgerService.listEntries(accountNo);
    }

    @GetMapping("/transactions/{transactionNo}")
    public Map<String, Object> transaction(@PathVariable String transactionNo) {
        return ledgerService.getTransaction(transactionNo);
    }

    @PostMapping("/transactions/{transactionNo}/reverse")
    public Map<String, Object> reverse(@PathVariable String transactionNo,
                                       @RequestBody Map<String, Object> body) {
        String reason = body.get("reason") == null ? "manual reversal" : String.valueOf(body.get("reason"));
        return ledgerService.reverse(transactionNo, reason);
    }

    @GetMapping("/balances")
    public List<Map<String, Object>> balances(@RequestParam String accountNoPrefix) {
        return ledgerService.listBalancesByPrefix(accountNoPrefix);
    }
}
