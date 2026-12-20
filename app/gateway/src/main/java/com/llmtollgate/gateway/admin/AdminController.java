package com.llmtollgate.gateway.admin;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import com.llmtollgate.gateway.common.GatewayException;
import com.llmtollgate.gateway.config.GatewayProperties;
import com.llmtollgate.gateway.credit.CreditService;
import com.llmtollgate.gateway.credit.DailySettlementJob;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Positive;
import jakarta.validation.constraints.PositiveOrZero;

/**
 * 운영자용 API: 고객 등록, 키 발급, 크레딧 충전.
 * X-Admin-Token 헤더가 ADMIN_TOKEN 환경 변수와 같아야 한다. 값이 비어 있으면 전부 막는다.
 */
@RestController
@RequestMapping("/admin")
public class AdminController {

    private final GatewayProperties properties;
    private final CustomerService customerService;
    private final CreditService creditService;
    private final DailySettlementJob settlementJob;

    public AdminController(GatewayProperties properties, CustomerService customerService,
                           CreditService creditService, DailySettlementJob settlementJob) {
        this.properties = properties;
        this.customerService = customerService;
        this.creditService = creditService;
        this.settlementJob = settlementJob;
    }

    @PostMapping("/customers")
    @ResponseStatus(HttpStatus.CREATED)
    public CustomerService.CreatedCustomer createCustomer(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                                          @Valid @RequestBody CreateCustomerRequest request) {
        checkAdmin(token);
        return customerService.create(request.name(), request.initialCredits() == null ? 0 : request.initialCredits());
    }

    @PostMapping("/customers/{customerId}/api-keys")
    @ResponseStatus(HttpStatus.CREATED)
    public ApiKeyResponse issueKey(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                   @PathVariable long customerId) {
        checkAdmin(token);
        return new ApiKeyResponse(customerId, customerService.issueKey(customerId));
    }

    @PostMapping("/customers/{customerId}/credits")
    public BalanceResponse charge(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                  @PathVariable long customerId,
                                  @Valid @RequestBody ChargeRequest request) {
        checkAdmin(token);
        return new BalanceResponse(customerId, creditService.charge(customerId, request.amount()));
    }

    /**
     * 일별 정산 결과 (고객별 합계와 불일치 수). 날짜는 DB 시계 기준(UTC)이라,
     * 예: 2026-11-30 정산은 한국 시간 11/30 09:00 ~ 12/01 09:00에 들어온 요청이다
     */
    @GetMapping("/settlements/{date}")
    public List<Map<String, Object>> settlement(@RequestHeader(value = "X-Admin-Token", required = false) String token,
                                                @PathVariable LocalDate date) {
        checkAdmin(token);
        return settlementJob.customersOf(date);
    }

    private void checkAdmin(String token) {
        String expected = properties.adminToken();
        boolean ok = expected != null && !expected.isBlank() && token != null
                && MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), token.getBytes(StandardCharsets.UTF_8));
        if (!ok) {
            throw new GatewayException(HttpStatus.FORBIDDEN, "forbidden", "관리자 토큰이 올바르지 않습니다.");
        }
    }

    public record CreateCustomerRequest(@NotBlank String name, @PositiveOrZero Long initialCredits) {
    }

    public record ChargeRequest(@Positive long amount) {
    }

    public record ApiKeyResponse(long customerId, String apiKey) {
    }

    public record BalanceResponse(long customerId, long balance) {
    }
}
