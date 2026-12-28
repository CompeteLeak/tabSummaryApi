package com.competeleak.summarizer.controller;

import com.competeleak.summarizer.filter.ApiKeyAuthFilter;
import com.competeleak.summarizer.model.User;
import com.competeleak.summarizer.repository.UsageRepository;
import com.competeleak.summarizer.service.KeyRequestService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.time.YearMonth;
import java.util.Map;

@RestController
@RequestMapping("/api/account")
public class AccountController {

    static final String KEY_REQUEST_MESSAGE =
            "If that email has a Pro account, we've sent its API key there. "
            + "Check your inbox (and spam folder) in a minute or two.";

    static final String KEY_LOOKUP_GONE_MESSAGE =
            "For security, API keys are now sent by email. Refresh this page and try again.";

    private final UsageRepository usageRepository;
    private final KeyRequestService keyRequestService;

    @Value("${app.free-tier.monthly-limit}")
    private int freeTierLimit;

    public AccountController(UsageRepository usageRepository, KeyRequestService keyRequestService) {
        this.usageRepository = usageRepository;
        this.keyRequestService = keyRequestService;
    }

    public record AccountStatus(String tier, long usageCount, int limit) {}

    public record KeyRequest(@NotBlank @Email @Size(max = 254) String email) {}

    /**
     * Self-serve key recovery. Emails the API key to the address if it belongs to a PAID account.
     * Always returns the same 202 response, whether or not the email is a customer's.
     */
    @PostMapping("/key-request")
    public ResponseEntity<Map<String, String>> keyRequest(@Valid @RequestBody KeyRequest request,
                                                          HttpServletRequest httpRequest) {
        keyRequestService.requestKey(request.email(), clientIp(httpRequest));
        return ResponseEntity.status(HttpStatus.ACCEPTED).body(Map.of("message", KEY_REQUEST_MESSAGE));
    }

    /**
     * Retired: this used to return the API key directly to anyone who knew the email.
     * Kept as 410 Gone so an old cached copy of the landing page shows a useful message.
     */
    @GetMapping("/key-lookup")
    public ResponseEntity<Map<String, String>> keyLookup() {
        return ResponseEntity.status(HttpStatus.GONE).body(Map.of("error", KEY_LOOKUP_GONE_MESSAGE));
    }

    @GetMapping("/status")
    public ResponseEntity<AccountStatus> status(HttpServletRequest request) {
        User user = (User) request.getAttribute(ApiKeyAuthFilter.USER_ATTRIBUTE);
        if (user == null) {
            return ResponseEntity.status(401).build();
        }

        String billingMonth = YearMonth.now().toString(); // e.g. "2026-04"
        long usage = usageRepository.countByUserAndBillingMonth(user, billingMonth);
        int limit = user.getTier() == User.Tier.PAID ? Integer.MAX_VALUE : freeTierLimit;

        return ResponseEntity.ok(new AccountStatus(user.getTier().name().toLowerCase(), usage, limit));
    }

    /** Same client-IP resolution as SummarizeController (Railway's proxy sets X-Forwarded-For). */
    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        return forwarded != null ? forwarded.split(",")[0].trim() : request.getRemoteAddr();
    }
}
