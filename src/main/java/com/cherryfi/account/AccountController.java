package com.cherryfi.account;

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
 * 账户 REST API。
 */
@RestController
@RequestMapping("/api/v1/accounts")
public class AccountController {

    private final AccountService accountService;

    public AccountController(AccountService accountService) {
        this.accountService = accountService;
    }

    @PostMapping
    public Map<String, Object> create(@RequestBody Map<String, Object> body) {
        return accountService.createAccount(
                Req.str(body, "holderType").toUpperCase(),
                Req.lng(body, "holderId"),
                Req.str(body, "accountType").toUpperCase(),
                Req.lng(body, "legalEntityId"),
                Req.longList(body, "assetIds"));
    }

    @GetMapping("/{accountId}")
    public Map<String, Object> detail(@PathVariable long accountId) {
        return accountService.detail(accountId);
    }

    @GetMapping("/{accountId}/balances")
    public List<Map<String, Object>> balances(@PathVariable long accountId) {
        return accountService.balances(accountId);
    }

    @GetMapping("/{accountId}/balances/{assetId}")
    public Map<String, Object> balance(@PathVariable long accountId, @PathVariable long assetId) {
        return accountService.balance(accountId, assetId);
    }

    @GetMapping("/{accountId}/trading-summary")
    public Map<String, Object> tradingSummary(@PathVariable long accountId) {
        return accountService.tradingSummary(accountId);
    }

    @GetMapping
    public List<Map<String, Object>> list(@RequestParam String holderType, @RequestParam long holderId) {
        return accountService.listByHolder(holderType.toUpperCase(), holderId);
    }
}
