package com.competeleak.summarizer.service;

import com.competeleak.summarizer.model.User;
import com.competeleak.summarizer.repository.UserRepository;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Locale;
import java.util.UUID;

@Service
public class UserService {

    private final UserRepository userRepository;

    public UserService(UserRepository userRepository) {
        this.userRepository = userRepository;
    }

    /**
     * Called by WebhookService after a successful Lemon Squeezy payment.
     * Creates a new paid user or upgrades an existing free user.
     * Returns the API key to be delivered to the customer (e.g. via email).
     */
    @Transactional
    public User createOrUpgradePaidUser(String email, String lemonSqueezySubscriptionId) {
        return userRepository.findByEmail(email)
                .map(existing -> {
                    existing.setTier(User.Tier.PAID);
                    existing.setLemonSqueezySubscriptionId(lemonSqueezySubscriptionId);
                    return userRepository.save(existing);
                })
                .orElseGet(() -> {
                    User user = new User();
                    user.setEmail(email);
                    user.setApiKey(generateApiKey());
                    user.setTier(User.Tier.PAID);
                    user.setLemonSqueezySubscriptionId(lemonSqueezySubscriptionId);
                    return userRepository.save(user);
                });
    }

    /**
     * Downgrades a user to FREE tier (e.g. subscription cancelled or payment failed).
     */
    @Transactional
    public void downgradeToFree(String lemonSqueezySubscriptionId) {
        userRepository.findByLemonSqueezySubscriptionId(lemonSqueezySubscriptionId)
                .ifPresent(user -> {
                    user.setTier(User.Tier.FREE);
                    userRepository.save(user);
                });
    }

    /** Result of a Stripe checkout: the user, and whether this call is what made them PAID. */
    public record StripeUpgrade(User user, boolean newlyPaid) {}

    /**
     * Called after a paid Stripe Checkout. Creates the user or upgrades an existing one (keeping
     * their API key), and records the Stripe ids. {@code newlyPaid} is false when the user was
     * already PAID, e.g. a retried webhook, so the caller doesn't email the key twice.
     */
    @Transactional
    public StripeUpgrade upgradeFromStripeCheckout(String email, String customerId, String subscriptionId) {
        String normalized = email.trim().toLowerCase(Locale.ROOT);
        User user = userRepository.findByEmail(normalized)
                .or(() -> userRepository.findByEmail(email.trim()))
                .orElseGet(() -> {
                    User created = new User();
                    created.setEmail(normalized);
                    created.setApiKey(generateApiKey());
                    created.setTier(User.Tier.FREE);
                    return created;
                });

        boolean newlyPaid = user.getTier() != User.Tier.PAID;
        user.setTier(User.Tier.PAID);
        if (customerId != null) user.setStripeCustomerId(customerId);
        if (subscriptionId != null) user.setStripeSubscriptionId(subscriptionId);
        return new StripeUpgrade(userRepository.save(user), newlyPaid);
    }

    /**
     * Applies a Stripe subscription status change. Finds the user by subscription id, falling back
     * to the Stripe customer id (and then remembering the subscription id). Returns false if no
     * user matches.
     */
    @Transactional
    public boolean applyStripeSubscriptionStatus(String subscriptionId, String customerId, boolean paid) {
        return userRepository.findByStripeSubscriptionId(subscriptionId)
                .or(() -> customerId == null ? java.util.Optional.empty()
                        : userRepository.findFirstByStripeCustomerId(customerId))
                .map(user -> {
                    user.setStripeSubscriptionId(subscriptionId);
                    user.setTier(paid ? User.Tier.PAID : User.Tier.FREE);
                    userRepository.save(user);
                    return true;
                })
                .orElse(false);
    }

    private String generateApiKey() {
        // Prefixed for easy identification in logs/support
        return "tsk_" + UUID.randomUUID().toString().replace("-", "");
    }
}
