package com.competeleak.summarizer.service;

import com.competeleak.summarizer.exception.RateLimitExceededException;
import com.competeleak.summarizer.model.User;
import com.competeleak.summarizer.repository.UserRepository;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.Locale;

/**
 * Self-serve API key recovery: the key is emailed to the address on file, never returned in the
 * HTTP response. The caller always gets the same answer whether or not the email belongs to a
 * paying customer, so the endpoint can't be used to check who is a customer.
 */
@Service
public class KeyRequestService {

    static final int MAX_PER_EMAIL = 3;
    static final int MAX_PER_IP = 10;
    static final Duration WINDOW = Duration.ofHours(1);

    private final UserRepository userRepository;
    private final EmailService emailService;
    private final RequestThrottle throttle;

    public KeyRequestService(UserRepository userRepository, EmailService emailService, RequestThrottle throttle) {
        this.userRepository = userRepository;
        this.emailService = emailService;
        this.throttle = throttle;
    }

    /**
     * @throws RateLimitExceededException if this IP or this email has asked too often in the last hour
     */
    public void requestKey(String rawEmail, String clientIp) {
        String email = rawEmail.trim().toLowerCase(Locale.ROOT);

        if (!throttle.tryAcquire("key-request:ip:" + clientIp, MAX_PER_IP, WINDOW)
                || !throttle.tryAcquire("key-request:email:" + email, MAX_PER_EMAIL, WINDOW)) {
            throw new RateLimitExceededException("Too many requests. Please wait an hour and try again.");
        }

        userRepository.findByEmail(email)
                .filter(u -> u.getTier() == User.Tier.PAID)
                .ifPresent(u -> emailService.sendApiKey(u.getEmail(), u.getApiKey()));
    }
}
