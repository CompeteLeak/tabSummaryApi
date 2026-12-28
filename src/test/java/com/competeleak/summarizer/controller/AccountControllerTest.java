package com.competeleak.summarizer.controller;

import com.competeleak.summarizer.repository.UsageRepository;
import com.competeleak.summarizer.service.KeyRequestService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class AccountControllerTest {

    @Mock
    private UsageRepository usageRepository;

    @Mock
    private KeyRequestService keyRequestService;

    @InjectMocks
    private AccountController controller;

    @Test
    void keyRequest_returns202WithGenericMessage_andNeverTheKey() {
        MockHttpServletRequest http = new MockHttpServletRequest();
        http.setRemoteAddr("9.9.9.9");

        ResponseEntity<Map<String, String>> res =
                controller.keyRequest(new AccountController.KeyRequest("pro@example.com"), http);

        assertEquals(202, res.getStatusCode().value());
        assertEquals(AccountController.KEY_REQUEST_MESSAGE, res.getBody().get("message"));
        assertFalse(res.getBody().containsKey("apiKey"));
        verify(keyRequestService).requestKey("pro@example.com", "9.9.9.9");
    }

    @Test
    void keyRequest_usesFirstForwardedForAddress() {
        MockHttpServletRequest http = new MockHttpServletRequest();
        http.addHeader("X-Forwarded-For", "203.0.113.7, 10.0.0.1");

        controller.keyRequest(new AccountController.KeyRequest("pro@example.com"), http);

        verify(keyRequestService).requestKey("pro@example.com", "203.0.113.7");
    }

    @Test
    void oldKeyLookup_isGone_andReturnsNoKey() {
        ResponseEntity<Map<String, String>> res = controller.keyLookup();

        assertEquals(410, res.getStatusCode().value());
        assertEquals(AccountController.KEY_LOOKUP_GONE_MESSAGE, res.getBody().get("error"));
        assertFalse(res.getBody().containsKey("apiKey"));
    }
}
