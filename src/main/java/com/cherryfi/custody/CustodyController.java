package com.cherryfi.custody;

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
 * Custody 链上充值 Mock API。外部链上监听以本接口模拟，入账仍统一走 Funds/Ledger。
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
}
