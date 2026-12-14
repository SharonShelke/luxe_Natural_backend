package com.lichtluxe.backend.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.*;

/**
 * Direct PayPal Orders v2 REST API client using https://api-m.paypal.com (Live).
 * Supports Advanced Credit & Debit Card Payments with 3D Secure (SCA_WHEN_REQUIRED),
 * reads credentials strictly from environment variables, and logs every non-200 response.
 */
@Service
public class PayPalApiService {

    private static final Logger log = LoggerFactory.getLogger(PayPalApiService.class);
    private static final String LIVE_BASE_URL = "https://api-m.paypal.com";
    private static final String SANDBOX_BASE_URL = "https://api-m.sandbox.paypal.com";

    @Value("${paypal.client-id:}")
    private String clientId;

    @Value("${paypal.client-secret:}")
    private String clientSecret;

    @Value("${paypal.mode:live}")
    private String mode;

    @Value("${paypal.api-base:https://api-m.paypal.com}")
    private String configuredApiBase;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .build();

    private volatile String cachedAccessToken;
    private volatile Instant tokenExpiresAt = Instant.EPOCH;

    public static class PayPalApiException extends RuntimeException {
        private final int statusCode;
        private final String responseBody;

        public PayPalApiException(int statusCode, String responseBody, String message) {
            super(message);
            this.statusCode = statusCode;
            this.responseBody = responseBody;
        }

        public int getStatusCode() {
            return statusCode;
        }

        public String getResponseBody() {
            return responseBody;
        }
    }

    public String getApiBaseUrl() {
        if ("sandbox".equalsIgnoreCase(mode != null ? mode.trim() : "")) {
            return SANDBOX_BASE_URL;
        }
        if (configuredApiBase != null && !configuredApiBase.isBlank()) {
            return configuredApiBase.trim().replaceAll("/+$", "");
        }
        return LIVE_BASE_URL;
    }

    private void ensureCredentialsConfigured() {
        if (clientId == null || clientId.isBlank() || clientSecret == null || clientSecret.isBlank()) {
            log.error("[PayPal API] PAYPAL_CLIENT_ID or PAYPAL_CLIENT_SECRET environment variable is missing.");
            throw new IllegalStateException("PayPal payment service is not configured. Missing PAYPAL_CLIENT_ID or PAYPAL_CLIENT_SECRET.");
        }
    }

    private synchronized String getAccessToken() throws IOException, InterruptedException {
        ensureCredentialsConfigured();

        if (cachedAccessToken != null && Instant.now().isBefore(tokenExpiresAt.minusSeconds(60))) {
            return cachedAccessToken;
        }

        String apiBase = getApiBaseUrl();
        String basicAuth = Base64.getEncoder().encodeToString(
                (clientId.trim() + ":" + clientSecret.trim()).getBytes(StandardCharsets.UTF_8));

        HttpRequest tokenRequest = HttpRequest.newBuilder()
                .uri(URI.create(apiBase + "/v1/oauth2/token"))
                .timeout(Duration.ofSeconds(20))
                .header("Authorization", "Basic " + basicAuth)
                .header("Content-Type", "application/x-www-form-urlencoded")
                .header("Accept", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("grant_type=client_credentials"))
                .build();

        HttpResponse<String> response = httpClient.send(tokenRequest, HttpResponse.BodyHandlers.ofString());

        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            log.error("[PayPal API] OAuth token failure: status={}, body={}", response.statusCode(), response.body());
            throw new PayPalApiException(response.statusCode(), response.body(),
                    "PayPal OAuth authentication failed (HTTP " + response.statusCode() + ").");
        }

        Map<String, Object> tokenData = objectMapper.readValue(response.body(), new TypeReference<>() {});
        String accessToken = tokenData.get("access_token") != null ? String.valueOf(tokenData.get("access_token")) : null;
        if (accessToken == null || accessToken.isBlank()) {
            log.error("[PayPal API] OAuth response missing access_token: body={}", response.body());
            throw new PayPalApiException(502, response.body(), "PayPal OAuth response missing access token.");
        }

        long expiresIn = 300;
        if (tokenData.get("expires_in") instanceof Number num) {
            expiresIn = num.longValue();
        }
        cachedAccessToken = accessToken;
        tokenExpiresAt = Instant.now().plusSeconds(expiresIn);
        log.info("[PayPal API] Obtained live OAuth token from {} (expires_in={}s)", apiBase, expiresIn);
        return cachedAccessToken;
    }

    /**
     * Creates a PayPal Orders v2 order in GBP with exact 2-decimal server totals.
     * Enables 3D Secure (SCA_WHEN_REQUIRED) when paymentSource is "card".
     */
    public Map<String, Object> createOrder(PricingService.PricingResult pricingResult, String currency, String paymentSource)
            throws IOException, InterruptedException {

        String accessToken = getAccessToken();
        String apiBase = getApiBaseUrl();

        String subtotalStr = pricingResult.getSubtotal().setScale(2, RoundingMode.HALF_UP).toPlainString();
        String shippingStr = pricingResult.getDeliveryFee().setScale(2, RoundingMode.HALF_UP).toPlainString();
        String totalStr = pricingResult.getTotal().setScale(2, RoundingMode.HALF_UP).toPlainString();

        List<Map<String, Object>> items = new ArrayList<>();
        for (PricingService.PricedItem pItem : pricingResult.getItems()) {
            String name = pItem.getProductName();
            if (name.length() > 120) {
                name = name.substring(0, 117) + "...";
            }
            Map<String, Object> itemMap = new LinkedHashMap<>();
            itemMap.put("name", name);
            itemMap.put("unit_amount", Map.of(
                    "currency_code", currency,
                    "value", pItem.getUnitPrice().setScale(2, RoundingMode.HALF_UP).toPlainString()
            ));
            itemMap.put("quantity", String.valueOf(pItem.getQuantity()));
            itemMap.put("category", "PHYSICAL_GOODS");
            items.add(itemMap);
        }

        Map<String, Object> breakdown = new LinkedHashMap<>();
        breakdown.put("item_total", Map.of("currency_code", currency, "value", subtotalStr));
        breakdown.put("shipping", Map.of("currency_code", currency, "value", shippingStr));

        Map<String, Object> amount = new LinkedHashMap<>();
        amount.put("currency_code", currency);
        amount.put("value", totalStr);
        amount.put("breakdown", breakdown);

        Map<String, Object> purchaseUnit = new LinkedHashMap<>();
        purchaseUnit.put("description", "LICHT LUXE NATURALS - Pure Botanicals Order");
        purchaseUnit.put("amount", amount);
        purchaseUnit.put("items", items);

        Map<String, Object> orderPayload = new LinkedHashMap<>();
        orderPayload.put("intent", "CAPTURE");
        orderPayload.put("purchase_units", List.of(purchaseUnit));

        boolean isCardPayment = "card".equalsIgnoreCase(paymentSource) || "card-fields".equalsIgnoreCase(paymentSource);
        if (isCardPayment) {
            // Required for Advanced Credit & Debit Card Payments with UK/EEA 3D Secure
            Map<String, Object> verification = Map.of("method", "SCA_WHEN_REQUIRED");
            Map<String, Object> cardSource = Map.of("attributes", Map.of("verification", verification));
            orderPayload.put("payment_source", Map.of("card", cardSource));
        } else {
            // Standard Checkout: keeps both PayPal Wallet and fallback Card button eligible
            Map<String, Object> applicationContext = new LinkedHashMap<>();
            applicationContext.put("brand_name", "LICHT LUXE NATURALS");
            applicationContext.put("landing_page", "NO_PREFERENCE");
            applicationContext.put("user_action", "PAY_NOW");
            applicationContext.put("return_url", "https://lichtluxenaturals.org/?payment=success");
            applicationContext.put("cancel_url", "https://lichtluxenaturals.org/?payment=cancelled");
            orderPayload.put("application_context", applicationContext);
        }

        String jsonBody = objectMapper.writeValueAsString(orderPayload);
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(apiBase + "/v2/checkout/orders"))
                .timeout(Duration.ofSeconds(25))
                .header("Authorization", "Bearer " + accessToken)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("PayPal-Request-Id", UUID.randomUUID().toString())
                .POST(HttpRequest.BodyPublishers.ofString(jsonBody))
                .build();

        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());

        if (resp.statusCode() != 200 && resp.statusCode() != 201) {
            log.error("[PayPal API] createOrder non-200 response: status={}, body={}", resp.statusCode(), resp.body());
            if (resp.statusCode() == 401) {
                cachedAccessToken = null;
            }
            throw new PayPalApiException(resp.statusCode(), resp.body(),
                    "PayPal order creation failed (HTTP " + resp.statusCode() + ").");
        }

        Map<String, Object> parsed = objectMapper.readValue(resp.body(), new TypeReference<>() {});
        log.info("[PayPal API] createOrder succeeded: status={}, orderId={}, total={} {}, source={}",
                resp.statusCode(), parsed.get("id"), totalStr, currency, isCardPayment ? "card(3DS)" : "paypal");
        return parsed;
    }

    /**
     * Captures a PayPal Orders v2 order after buyer approval / 3D Secure completion.
     */
    public Map<String, Object> captureOrder(String paypalOrderId) throws IOException, InterruptedException {
        String accessToken = getAccessToken();
        String apiBase = getApiBaseUrl();

        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(apiBase + "/v2/checkout/orders/" + paypalOrderId + "/capture"))
                .timeout(Duration.ofSeconds(25))
                .header("Authorization", "Bearer " + accessToken)
                .header("Content-Type", "application/json")
                .header("Accept", "application/json")
                .header("PayPal-Request-Id", "cap-" + paypalOrderId)
                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                .build();

        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());

        if (resp.statusCode() != 200 && resp.statusCode() != 201) {
            log.error("[PayPal API] captureOrder non-200 response for order {}: status={}, body={}",
                    paypalOrderId, resp.statusCode(), resp.body());
            if (resp.statusCode() == 401) {
                cachedAccessToken = null;
            }
            throw new PayPalApiException(resp.statusCode(), resp.body(),
                    "PayPal payment capture failed (HTTP " + resp.statusCode() + ").");
        }

        Map<String, Object> parsed = objectMapper.readValue(resp.body(), new TypeReference<>() {});
        log.info("[PayPal API] captureOrder succeeded: orderId={}, status={}, payPalStatus={}",
                paypalOrderId, resp.statusCode(), parsed.get("status"));
        return parsed;
    }
}
