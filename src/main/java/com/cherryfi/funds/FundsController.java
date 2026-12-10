package com.cherryfi.funds;

import com.cherryfi.common.constant.SubjectCode;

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
 * 资金操作 REST API：冻结、释放、扣款、入账、扣减、内部转账。
 */
@RestController
@RequestMapping("/api/v1/funds")
public class FundsController {

    private final FundsService fundsService;

    public FundsController(FundsService fundsService) {
        this.fundsService = fundsService;
    }

    @PostMapping("/holds")
    public Map<String, Object> hold(@RequestBody Map<String, Object> body) {
        return fundsService.hold(
                Req.lng(body, "accountId"),
                Req.lng(body, "assetId"),
                Req.str(body, "businessType"),
                Req.str(body, "businessNo"),
                Req.dec(body, "amount"),
                Req.str(body, "idempotencyKey"));
    }

    @PostMapping("/holds/{holdNo}/release")
    public Map<String, Object> release(@PathVariable String holdNo, @RequestBody Map<String, Object> body) {
        return fundsService.release(holdNo, Req.dec(body, "amount"), Req.str(body, "idempotencyKey"));
    }

    @PostMapping("/holds/{holdNo}/commit")
    public Map<String, Object> commit(@PathVariable String holdNo, @RequestBody Map<String, Object> body) {
        return fundsService.commit(holdNo, Req.dec(body, "amount"), Req.str(body, "idempotencyKey"),
                Req.strOr(body, "creditSubjectCode", SubjectCode.MERCHANT_PAYABLE.code()));
    }

    @PostMapping("/credits")
    public Map<String, Object> credit(@RequestBody Map<String, Object> body) {
        return fundsService.credit(
                Req.lng(body, "accountId"),
                Req.lng(body, "assetId"),
                Req.dec(body, "amount"),
                Req.str(body, "businessType"),
                Req.str(body, "businessNo"),
                Req.str(body, "idempotencyKey"),
                Req.strOr(body, "debitSubjectCode", SubjectCode.PAYMENT_RECEIVABLE.code()));
    }

    @PostMapping("/debits")
    public Map<String, Object> debit(@RequestBody Map<String, Object> body) {
        return fundsService.debit(
                Req.lng(body, "accountId"),
                Req.lng(body, "assetId"),
                Req.dec(body, "amount"),
                Req.str(body, "businessType"),
                Req.str(body, "businessNo"),
                Req.str(body, "idempotencyKey"),
                Req.strOr(body, "creditSubjectCode", SubjectCode.MERCHANT_PAYABLE.code()));
    }

    @PostMapping("/transfers")
    public Map<String, Object> transfer(@RequestBody Map<String, Object> body) {
        return fundsService.transfer(
                Req.lng(body, "fromAccountId"),
                Req.lng(body, "fromAssetId"),
                Req.lng(body, "toAccountId"),
                Req.lng(body, "toAssetId"),
                Req.dec(body, "amount"),
                Req.str(body, "idempotencyKey"));
    }

    @PostMapping("/funding-to-trading")
    public Map<String, Object> fundingToTrading(@RequestBody Map<String, Object> body) {
        return fundsService.fundingToTrading(
                Req.lng(body, "fromAccountId"),
                Req.lng(body, "toAccountId"),
                Req.lng(body, "assetId"),
                Req.dec(body, "amount"),
                Req.str(body, "idempotencyKey"));
    }

    @PostMapping("/trading-to-funding")
    public Map<String, Object> tradingToFunding(@RequestBody Map<String, Object> body) {
        return fundsService.tradingToFunding(
                Req.lng(body, "fromAccountId"),
                Req.lng(body, "toAccountId"),
                Req.lng(body, "assetId"),
                Req.dec(body, "amount"),
                Req.str(body, "idempotencyKey"));
    }

    @GetMapping("/holds/{holdNo}")
    public Map<String, Object> holdDetail(@PathVariable String holdNo) {
        return fundsService.holdDetail(holdNo);
    }

    @GetMapping("/operations")
    public List<Map<String, Object>> operations(@RequestParam String businessType,
                                                @RequestParam String businessNo) {
        return fundsService.operations(businessType, businessNo);
    }
}
