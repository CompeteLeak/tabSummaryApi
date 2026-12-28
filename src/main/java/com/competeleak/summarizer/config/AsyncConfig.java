package com.competeleak.summarizer.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableAsync;

/**
 * Enables @Async so emails are sent in the background (see EmailService#sendApiKey).
 * Uses Spring Boot's auto-configured "applicationTaskExecutor" thread pool.
 */
@Configuration
@EnableAsync
public class AsyncConfig {
}
