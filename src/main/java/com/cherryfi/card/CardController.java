package com.cherryfi.card;

import com.cherryfi.common.constant.DefaultValue;

import com.cherryfi.common.Req;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * 发卡 REST API：卡账户、卡片、授权、清算、退款、撤销。
 */
@RestController
@RequestMapping("/api/v1/cards")
public class CardController {

    private final CardService cardService;

    public CardController(CardService cardService) {
        this.cardService = cardService;
    }

    @PostMapping("/accounts")
    public Map<String, Object> createCardAccount(@RequestBody Map<String, Object> body) {
        return cardService.createCardAccount(
                Req.lng(body, "userId"),
                Req.lng(body, "accountId"),
                Req.lng(body, "assetId"),
                Req.lng(body, "legalEntityId"));
    }

    @PostMapping
    public Map<String, Object> createCard(@RequestBody Map<String, Object> body) {
        return cardService.createCard(Req.lng(body, "cardAccountId"), Req.lng(body, "productId"));
    }

    @PostMapping("/authorizations")
    public Map<String, Object> authorize(@RequestBody Map<String, Object> body) {
        return cardService.authorize(
                Req.str(body, "processorCode"),
                Req.str(body, "processorTransactionId"),
                Req.str(body, "cardNo"),
                Req.dec(body, "amount"),
                Req.strOr(body, "currency", DefaultValue.CARD_CURRENCY),
                Req.strOr(body, "merchantName", "Demo Merchant"),
                Req.strOr(body, "mcc", "5411"));
    }

    @PostMapping("/authorizations/{authorizationNo}/clearing")
    public Map<String, Object> clearing(@PathVariable String authorizationNo, @RequestBody Map<String, Object> body) {
        boolean releaseRemaining = Boolean.parseBoolean(
                String.valueOf(body.getOrDefault("releaseRemaining", "false")));
        Object transactionAmount = body.get("transactionAmount");
        Object transactionCurrency = body.get("transactionCurrency");
        return cardService.clearing(authorizationNo, Req.str(body, "processorCode"),
                Req.str(body, "processorClearingId"), Req.dec(body, "amount"),
                transactionAmount == null ? null : new BigDecimal(String.valueOf(transactionAmount)),
                transactionCurrency == null ? null : String.valueOf(transactionCurrency),
                feeRequests(body.get("fees")),
                releaseRemaining);
    }

    /**
     * 解析清算费用明细：[{"type":"CARDHOLDER_FEE","amount":"1"}]。
     */
    private List<CardService.CardFeeRequest> feeRequests(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<CardService.CardFeeRequest> fees = new ArrayList<>();
        for (Object item : list) {
            Map<?, ?> fee = (Map<?, ?>) item;
            fees.add(new CardService.CardFeeRequest(String.valueOf(fee.get("type")),
                    new BigDecimal(String.valueOf(fee.get("amount")))));
        }
        return fees;
    }

    @PostMapping("/authorizations/{authorizationNo}/refunds")
    public Map<String, Object> refund(@PathVariable String authorizationNo, @RequestBody Map<String, Object> body) {
        return cardService.refund(authorizationNo, Req.dec(body, "amount"),
                Req.str(body, "idempotencyKey"), Req.strOr(body, "reason", "merchant refund"));
    }

    @PostMapping("/authorizations/{authorizationNo}/reversal")
    public Map<String, Object> reversal(@PathVariable String authorizationNo) {
        return cardService.reverseAuthorization(authorizationNo);
    }

    @GetMapping("/{cardNo}")
    public Map<String, Object> card(@PathVariable String cardNo) {
        return cardService.card(cardNo);
    }

    @GetMapping("/authorizations/{authorizationNo}")
    public Map<String, Object> authorization(@PathVariable String authorizationNo) {
        return cardService.authorization(authorizationNo);
    }
}
