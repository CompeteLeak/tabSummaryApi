package com.competeleak.summarizer.service;

import com.competeleak.summarizer.exception.RateLimitExceededException;
import com.competeleak.summarizer.model.User;
import com.competeleak.summarizer.repository.UserRepository;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class KeyRequestServiceTest {

    @Mock
    private UserRepository userRepository;

    @Mock
    private EmailService emailService;

    private KeyRequestService service;

    @BeforeEach
    void setUp() {
        service = new KeyRequestService(userRepository, emailService, new RequestThrottle());
    }

    private static User user(String email, User.Tier tier, String key) {
        User u = new User();
        u.setEmail(email);
        u.setTier(tier);
        u.setApiKey(key);
        return u;
    }

    @Test
    void paidUser_getsKeyEmailed() {
        when(userRepository.findByEmail("pro@example.com"))
                .thenReturn(Optional.of(user("pro@example.com", User.Tier.PAID, "tsk_abc")));

        service.requestKey("pro@example.com", "1.2.3.4");

        verify(emailService).sendApiKey("pro@example.com", "tsk_abc");
    }

    @Test
    void emailIsTrimmedAndLowercased() {
        when(userRepository.findByEmail("pro@example.com"))
                .thenReturn(Optional.of(user("pro@example.com", User.Tier.PAID, "tsk_abc")));

        service.requestKey("  Pro@Example.COM ", "1.2.3.4");

        verify(emailService).sendApiKey("pro@example.com", "tsk_abc");
    }

    @Test
    void freeUser_getsNoEmail() {
        when(userRepository.findByEmail("free@example.com"))
                .thenReturn(Optional.of(user("free@example.com", User.Tier.FREE, "tsk_free")));

        service.requestKey("free@example.com", "1.2.3.4");

        verify(emailService, never()).sendApiKey(anyString(), anyString());
    }

    @Test
    void unknownEmail_getsNoEmail_andNoError() {
        when(userRepository.findByEmail("nobody@example.com")).thenReturn(Optional.empty());

        assertDoesNotThrow(() -> service.requestKey("nobody@example.com", "1.2.3.4"));

        verify(emailService, never()).sendApiKey(anyString(), anyString());
    }

    @Test
    void sameEmail_isLimitedPerHour() {
        when(userRepository.findByEmail(any())).thenReturn(Optional.empty());

        for (int i = 0; i < KeyRequestService.MAX_PER_EMAIL; i++) {
            // different IPs, so only the per-email limit applies
            service.requestKey("target@example.com", "10.0.0." + i);
        }

        assertThrows(RateLimitExceededException.class,
                () -> service.requestKey("target@example.com", "10.0.0.99"));
    }

    @Test
    void sameIp_isLimitedPerHour() {
        when(userRepository.findByEmail(any())).thenReturn(Optional.empty());

        for (int i = 0; i < KeyRequestService.MAX_PER_IP; i++) {
            // different emails, so only the per-IP limit applies
            service.requestKey("user" + i + "@example.com", "5.5.5.5");
        }

        RateLimitExceededException ex = assertThrows(RateLimitExceededException.class,
                () -> service.requestKey("another@example.com", "5.5.5.5"));
        assertTrue(ex.getMessage().contains("Too many requests"));
    }

    @Test
    void rateLimitedRequest_doesNotLookUpOrEmail() {
        when(userRepository.findByEmail(any())).thenReturn(Optional.empty());
        for (int i = 0; i < KeyRequestService.MAX_PER_IP; i++) {
            service.requestKey("user" + i + "@example.com", "5.5.5.5");
        }
        clearInvocations(userRepository);

        assertThrows(RateLimitExceededException.class,
                () -> service.requestKey("pro@example.com", "5.5.5.5"));

        verifyNoInteractions(userRepository);
        verify(emailService, never()).sendApiKey(anyString(), anyString());
    }
}
