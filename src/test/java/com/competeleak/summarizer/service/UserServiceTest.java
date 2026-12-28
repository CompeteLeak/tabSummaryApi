package com.competeleak.summarizer.service;

import com.competeleak.summarizer.model.User;
import com.competeleak.summarizer.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class UserServiceTest {

    @Mock
    private UserRepository userRepository;

    @InjectMocks
    private UserService userService;

    @Test
    void newEmail_createsUserAsPaid() {
        when(userRepository.findByEmail("new@example.com")).thenReturn(Optional.empty());
        when(userRepository.save(any())).thenAnswer(i -> i.getArgument(0));

        User result = userService.createOrUpgradePaidUser("new@example.com", "sub-1");

        assertEquals(User.Tier.PAID, result.getTier());
        assertEquals("new@example.com", result.getEmail());
        assertNotNull(result.getApiKey());
        assertTrue(result.getApiKey().startsWith("tsk_"));
    }

    @Test
    void existingFreeUser_upgradesToPaid() {
        User existing = new User();
        existing.setEmail("free@example.com");
        existing.setTier(User.Tier.FREE);
        existing.setApiKey("tsk_existingkey");

        when(userRepository.findByEmail("free@example.com")).thenReturn(Optional.of(existing));
        when(userRepository.save(any())).thenAnswer(i -> i.getArgument(0));

        User result = userService.createOrUpgradePaidUser("free@example.com", "sub-2");

        assertEquals(User.Tier.PAID, result.getTier());
        assertEquals("tsk_existingkey", result.getApiKey()); // key preserved
    }

    @Test
    void downgradeToFree_setsUserToFree() {
        User paidUser = new User();
        paidUser.setTier(User.Tier.PAID);
        paidUser.setLemonSqueezySubscriptionId("sub-99");

        when(userRepository.findByLemonSqueezySubscriptionId("sub-99")).thenReturn(Optional.of(paidUser));
        when(userRepository.save(any())).thenAnswer(i -> i.getArgument(0));

        userService.downgradeToFree("sub-99");

        ArgumentCaptor<User> captor = ArgumentCaptor.forClass(User.class);
        verify(userRepository).save(captor.capture());
        assertEquals(User.Tier.FREE, captor.getValue().getTier());
    }

    @Test
    void downgradeToFree_unknownSubscriptionId_doesNothing() {
        when(userRepository.findByLemonSqueezySubscriptionId("unknown")).thenReturn(Optional.empty());

        assertDoesNotThrow(() -> userService.downgradeToFree("unknown"));
        verify(userRepository, never()).save(any());
    }

    // ── Stripe ───────────────────────────────────────────────────────────────

    @Test
    void stripeCheckout_newEmail_createsPaidUser_lowercased_andIsNewlyPaid() {
        when(userRepository.findByEmail(anyString())).thenReturn(Optional.empty());
        when(userRepository.save(any())).thenAnswer(i -> i.getArgument(0));

        UserService.StripeUpgrade r = userService.upgradeFromStripeCheckout(" Buyer@Example.com ", "cus_1", "sub_1");

        assertTrue(r.newlyPaid());
        assertEquals("buyer@example.com", r.user().getEmail());
        assertEquals(User.Tier.PAID, r.user().getTier());
        assertTrue(r.user().getApiKey().startsWith("tsk_"));
        assertEquals("cus_1", r.user().getStripeCustomerId());
        assertEquals("sub_1", r.user().getStripeSubscriptionId());
    }

    @Test
    void stripeCheckout_existingFreeUser_keepsKey_andIsNewlyPaid() {
        User existing = new User();
        existing.setEmail("free@example.com");
        existing.setApiKey("tsk_keep");
        existing.setTier(User.Tier.FREE);
        when(userRepository.findByEmail("free@example.com")).thenReturn(Optional.of(existing));
        when(userRepository.save(any())).thenAnswer(i -> i.getArgument(0));

        UserService.StripeUpgrade r = userService.upgradeFromStripeCheckout("free@example.com", "cus_1", "sub_1");

        assertTrue(r.newlyPaid());
        assertEquals("tsk_keep", r.user().getApiKey());
        assertEquals(User.Tier.PAID, r.user().getTier());
    }

    @Test
    void stripeCheckout_alreadyPaidUser_isNotNewlyPaid() {
        User existing = new User();
        existing.setEmail("paid@example.com");
        existing.setApiKey("tsk_keep");
        existing.setTier(User.Tier.PAID);
        when(userRepository.findByEmail("paid@example.com")).thenReturn(Optional.of(existing));
        when(userRepository.save(any())).thenAnswer(i -> i.getArgument(0));

        assertFalse(userService.upgradeFromStripeCheckout("paid@example.com", "cus_1", "sub_1").newlyPaid());
    }

    @Test
    void stripeStatus_fallsBackToCustomerId_andRemembersSubscription() {
        User u = new User();
        u.setTier(User.Tier.PAID);
        when(userRepository.findByStripeSubscriptionId("sub_new")).thenReturn(Optional.empty());
        when(userRepository.findFirstByStripeCustomerId("cus_1")).thenReturn(Optional.of(u));

        assertTrue(userService.applyStripeSubscriptionStatus("sub_new", "cus_1", false));

        assertEquals(User.Tier.FREE, u.getTier());
        assertEquals("sub_new", u.getStripeSubscriptionId());
        verify(userRepository).save(u);
    }

    @Test
    void stripeStatus_unknownSubscription_returnsFalse() {
        when(userRepository.findByStripeSubscriptionId("sub_x")).thenReturn(Optional.empty());

        assertFalse(userService.applyStripeSubscriptionStatus("sub_x", null, true));
        verify(userRepository, never()).save(any());
    }
}
