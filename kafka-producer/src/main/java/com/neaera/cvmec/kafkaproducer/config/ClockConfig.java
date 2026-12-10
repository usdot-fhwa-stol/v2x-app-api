package com.neaera.cvmec.kafkaproducer.config;

import java.time.Clock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * Provides the clock used for message timestamps, expiry and refresh checks,
 * so tests can replace it.
 */
@Configuration
public class ClockConfig {

    /**
     * @return the UTC system clock
     */
    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }
}
