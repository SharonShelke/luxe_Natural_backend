package com.lichtluxe.backend.config;

import com.paypal.core.PayPalEnvironment;
import com.paypal.core.PayPalHttpClient;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * PayPal API client configuration.
 * Supports sandbox and live modes via application.properties.
 */
@Configuration
public class PayPalConfig {

    @Value("${paypal.client-id:}")
    private String clientId;

    @Value("${paypal.client-secret:}")
    private String clientSecret;

    @Value("${paypal.mode:live}")
    private String mode;

    @Value("${paypal.api-base:https://api-m.paypal.com}")
    private String apiBase;

    @Bean
    public PayPalHttpClient payPalHttpClient() {
        PayPalEnvironment environment;
        if ("sandbox".equalsIgnoreCase(mode != null ? mode.trim() : "")) {
            environment = new PayPalEnvironment.Sandbox(clientId, clientSecret);
        } else {
            String liveBase = (apiBase != null && !apiBase.isBlank()) ? apiBase.trim().replaceAll("/+$", "") : "https://api-m.paypal.com";
            environment = new PayPalEnvironment(clientId, clientSecret, liveBase, "https://www.paypal.com");
        }
        return new PayPalHttpClient(environment);
    }
}
