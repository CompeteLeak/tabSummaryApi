package com.competeleak.summarizer.filter;

import com.competeleak.summarizer.model.User;
import com.competeleak.summarizer.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class ApiKeyAuthFilterTest {

    @Mock
    private UserRepository userRepository;

    @InjectMocks
    private ApiKeyAuthFilter filter;

    @Test
    void noKey_passesThroughAnonymously() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, new MockHttpServletResponse(), chain);

        assertNotNull(chain.getRequest(), "request should continue down the chain");
        assertNull(req.getAttribute(ApiKeyAuthFilter.USER_ATTRIBUTE));
        verifyNoInteractions(userRepository);
    }

    @Test
    void blankKey_isTreatedAsNoKey() throws Exception {
        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-Api-Key", "   ");
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, new MockHttpServletResponse(), chain);

        assertNotNull(chain.getRequest());
        verify(userRepository, never()).findByApiKey(anyString());
    }

    @Test
    void validKey_attachesUser() throws Exception {
        User user = new User();
        user.setApiKey("tsk_valid");
        when(userRepository.findByApiKey("tsk_valid")).thenReturn(Optional.of(user));

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-Api-Key", "tsk_valid");
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, new MockHttpServletResponse(), chain);

        assertSame(user, req.getAttribute(ApiKeyAuthFilter.USER_ATTRIBUTE));
        assertNotNull(chain.getRequest());
    }

    @Test
    void unknownKey_is401_andStopsTheChain() throws Exception {
        when(userRepository.findByApiKey("tsk_bogus")).thenReturn(Optional.empty());

        MockHttpServletRequest req = new MockHttpServletRequest();
        req.addHeader("X-Api-Key", "tsk_bogus");
        MockHttpServletResponse res = new MockHttpServletResponse();
        MockFilterChain chain = new MockFilterChain();

        filter.doFilter(req, res, chain);

        assertEquals(401, res.getStatus());
        assertTrue(res.getContentAsString().contains("Invalid API key"));
        assertNull(chain.getRequest(), "request must not reach the controller");
    }
}
