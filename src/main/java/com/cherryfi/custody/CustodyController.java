package com.cherryfi.custody;

import com.cherryfi.common.Req;
import java.math.BigDecimal;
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
 * Custody 链上充提 Mock API。外部节点监听与签名广播以本接口模拟，入账/扣款仍统一走 Funds/Ledger。
 */
@RestController
@RequestMapping("/api/v1/custody")
public class CustodyController {

    private final CustodyService custodyService;

    public CustodyController(CustodyService custodyService) {
        this.custodyService = custodyService;
    }

    @PostMapping("/deposits/mock")
    public Map<String, Object> mockDeposit(@RequestBody Map<String, Object> body) {
        Long blockNumber = Req.lngOrNull(body, "blockNumber");
        Long eventIndex = Req.lngOrNull(body, "eventIndex");
        return custodyService.simulateDeposit(
                Req.lng(body, "accountId"),
                Req.lng(body, "assetId"),
                Req.dec(body, "amount"),
                Req.str(body, "chainId"),
                Req.str(body, "txHash"),
                eventIndex == null ? 0 : eventIndex.intValue(),
                blockNumber,
                Req.strOr(body, "fromAddress", null),
                Req.strOr(body, "toAddress", null));
    }

    @GetMapping("/deposits/{depositNo}")
    public Map<String, Object> deposit(@PathVariable String depositNo) {
        return custodyService.deposit(depositNo);
    }

    @GetMapping("/deposits")
    public List<Map<String, Object>> deposits(@RequestParam long accountId) {
        return custodyService.deposits(accountId);
    }

    @PostMapping("/withdrawals")
    public Map<String, Object> createWithdrawal(@RequestBody Map<String, Object> body) {
        Object fee = body.get("feeAmount");
        BigDecimal feeAmount = fee == null || String.valueOf(fee).isBlank()
                ? BigDecimal.ZERO : Req.dec(body, "feeAmount");
        Object gasFee = body.get("gasFeeAmount");
        BigDecimal gasFeeAmount = gasFee == null || String.valueOf(gasFee).isBlank()
                ? BigDecimal.ZERO : Req.dec(body, "gasFeeAmount");
        return custodyService.createWithdrawal(
                Req.lng(body, "accountId"),
                Req.lng(body, "assetId"),
                Req.dec(body, "amount"),
                feeAmount,
                Req.str(body, "chainId"),
                Req.str(body, "toAddress"),
                gasFeeAmount,
                Req.lngOrNull(body, "gasAssetId"),
                Req.strOr(body, "gasPayerAddress", null),
                Req.str(body, "idempotencyKey"));
    }

    @PostMapping("/withdrawals/{withdrawalNo}/broadcast")
    public Map<String, Object> broadcast(@PathVariable String withdrawalNo, @RequestBody Map<String, Object> body) {
        return custodyService.broadcast(withdrawalNo, Req.str(body, "txHash"));
    }

    @PostMapping("/withdrawals/{withdrawalNo}/confirm")
    public Map<String, Object> confirm(@PathVariable String withdrawalNo) {
        return custodyService.confirmWithdrawal(withdrawalNo);
    }

    @PostMapping("/withdrawals/{withdrawalNo}/fail")
    public Map<String, Object> fail(@PathVariable String withdrawalNo) {
        return custodyService.failWithdrawal(withdrawalNo);
    }

    @GetMapping("/withdrawals/{withdrawalNo}")
    public Map<String, Object> withdrawal(@PathVariable String withdrawalNo) {
        return custodyService.withdrawal(withdrawalNo);
    }

    @GetMapping("/withdrawals")
    public List<Map<String, Object>> withdrawals(@RequestParam long accountId) {
        return custodyService.withdrawals(accountId);
    }

    @PostMapping("/sweeps")
    public Map<String, Object> sweep(@RequestBody Map<String, Object> body) {
        Object gasFee = body.get("gasFeeAmount");
        BigDecimal gasFeeAmount = gasFee == null || String.valueOf(gasFee).isBlank()
                ? BigDecimal.ZERO : Req.dec(body, "gasFeeAmount");
        return custodyService.sweep(
                Req.lng(body, "assetId"),
                Req.str(body, "chainId"),
                Req.str(body, "fromAddress"),
                Req.str(body, "toAddress"),
                Req.dec(body, "amount"),
                gasFeeAmount,
                Req.lngOrNull(body, "gasAssetId"),
                Req.strOr(body, "gasPayerAddress", null),
                Req.strOr(body, "legalEntityCode", null),
                Req.str(body, "txHash"),
                Req.lngOrNull(body, "blockNumber"));
    }

    @GetMapping("/addresses/{address}/balance")
    public Map<String, Object> addressBalance(@PathVariable String address,
                                              @RequestParam long assetId,
                                              @RequestParam String chainId) {
        return custodyService.addressBalance(assetId, chainId, address);
    }
}
