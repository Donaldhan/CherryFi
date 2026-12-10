package com.cherryfi.payment;

import com.cherryfi.common.constant.DefaultValue;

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
 * 支付核心 REST API。外部渠道以 Mock 方式驱动。
 */
@RestController
@RequestMapping("/api/v1/payments")
public class PaymentController {

    private final PaymentService paymentService;
    private final QrPaymentService qrPaymentService;

    public PaymentController(PaymentService paymentService, QrPaymentService qrPaymentService) {
        this.paymentService = paymentService;
        this.qrPaymentService = qrPaymentService;
    }

    @PostMapping("/qr/orders")
    public Map<String, Object> createQrOrder(@RequestBody Map<String, Object> body) {
        Long merchantId = body.get("merchantId") == null ? null : Req.lng(body, "merchantId");
        Object rate = body.get("feeRate");
        java.math.BigDecimal feeRate = rate == null || String.valueOf(rate).isBlank()
                ? java.math.BigDecimal.ZERO : new java.math.BigDecimal(String.valueOf(rate));
        return qrPaymentService.createOrder(
                merchantId,
                Req.str(body, "merchantName"),
                Req.lng(body, "assetId"),
                Req.dec(body, "amount"),
                feeRate,
                Req.strOr(body, "legalEntity", DefaultValue.LEGAL_ENTITY),
                Req.str(body, "idempotencyKey"));
    }

    @PostMapping("/qr/orders/{qrNo}/pay")
    public Map<String, Object> payQrOrder(@PathVariable String qrNo, @RequestBody Map<String, Object> body) {
        return qrPaymentService.pay(qrNo, Req.lng(body, "payerAccountId"));
    }

    @GetMapping("/qr/orders/{qrNo}")
    public Map<String, Object> qrOrder(@PathVariable String qrNo) {
        return qrPaymentService.order(qrNo);
    }

    @PostMapping("/deposits")
    public Map<String, Object> deposit(@RequestBody Map<String, Object> body) {
        return paymentService.createDeposit(
                Req.lng(body, "userId"),
                Req.lng(body, "accountId"),
                Req.lng(body, "assetId"),
                Req.dec(body, "amount"),
                Req.strOr(body, "channelCode", DefaultValue.CHANNEL_ACH_INBOUND),
                Req.str(body, "idempotencyKey"));
    }

    @PostMapping("/withdrawals")
    public Map<String, Object> withdrawal(@RequestBody Map<String, Object> body) {
        return paymentService.createWithdrawal(
                Req.lng(body, "userId"),
                Req.lng(body, "accountId"),
                Req.lng(body, "assetId"),
                Req.dec(body, "amount"),
                Req.strOr(body, "channelCode", DefaultValue.CHANNEL_WIRE_OUTBOUND),
                Req.str(body, "idempotencyKey"));
    }

    @PostMapping("/{paymentNo}/confirm")
    public Map<String, Object> confirm(@PathVariable String paymentNo) {
        return paymentService.confirmDeposit(paymentNo);
    }

    @PostMapping("/{paymentNo}/settle")
    public Map<String, Object> settle(@PathVariable String paymentNo, @RequestBody Map<String, Object> body) {
        boolean success = Boolean.parseBoolean(String.valueOf(body.getOrDefault("success", "true")));
        return paymentService.settleWithdrawal(paymentNo, success);
    }

    @PostMapping("/{paymentNo}/refunds")
    public Map<String, Object> refund(@PathVariable String paymentNo, @RequestBody Map<String, Object> body) {
        return paymentService.refund(paymentNo, Req.dec(body, "amount"),
                Req.strOr(body, "reason", "user request"), Req.str(body, "idempotencyKey"));
    }

    @PostMapping("/callbacks")
    public Map<String, Object> callback(@RequestBody Map<String, Object> body) {
        return paymentService.callback(Req.str(body, "channelCode"), Req.str(body, "eventId"),
                Req.str(body, "paymentNo"), Req.str(body, "eventStatus"));
    }

    @GetMapping("/{paymentNo}")
    public Map<String, Object> detail(@PathVariable String paymentNo) {
        return paymentService.order(paymentNo);
    }

    @GetMapping("/{paymentNo}/attempts")
    public List<Map<String, Object>> attempts(@PathVariable String paymentNo) {
        return paymentService.attempts(paymentNo);
    }

    @GetMapping("/{paymentNo}/refunds")
    public List<Map<String, Object>> refunds(@PathVariable String paymentNo) {
        return paymentService.refunds(paymentNo);
    }
}
