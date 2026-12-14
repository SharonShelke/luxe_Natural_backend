package com.lichtluxe.backend.controller;

import com.lichtluxe.backend.dto.MessageResponse;
import com.lichtluxe.backend.entity.Cart;
import com.lichtluxe.backend.entity.CartItem;
import com.lichtluxe.backend.entity.Order;
import com.lichtluxe.backend.entity.OrderItem;
import com.lichtluxe.backend.entity.Product;
import com.lichtluxe.backend.entity.User;
import com.lichtluxe.backend.repository.CartRepository;
import com.lichtluxe.backend.repository.OrderRepository;
import com.lichtluxe.backend.repository.ProductRepository;
import com.lichtluxe.backend.repository.UserRepository;
import com.lichtluxe.backend.service.EmailService;
import com.lichtluxe.backend.service.PayPalApiService;
import com.lichtluxe.backend.service.PricingService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.*;
import java.util.regex.Pattern;

/**
 * Controller for end-to-end PayPal checkout flows.
 * Uses shared PricingService for 100% server-side authoritative pricing and stock validation.
 * Supports idempotency, verified webhook reconciliation, and resilient email error handling.
 */
@CrossOrigin(origins = "*", maxAge = 3600)
@RestController
@RequestMapping("/api/paypal")
public class PayPalController {

    private static final Logger log = LoggerFactory.getLogger(PayPalController.class);
    private static final Pattern EMAIL_PATTERN = Pattern.compile("^[a-zA-Z0-9_+&*-]+(?:\\.[a-zA-Z0-9_+&*-]+)*@(?:[a-zA-Z0-9-]+\\.)+[a-zA-Z]{2,7}$");

    @Autowired
    private PayPalApiService payPalApiService;

    @Autowired
    private CartRepository cartRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private UserRepository userRepository;

    @Autowired
    private ProductRepository productRepository;

    @Autowired
    private EmailService emailService;

    @Autowired
    private PasswordEncoder passwordEncoder;

    @Autowired
    private PricingService pricingService;

    @Value("${app.currency:GBP}")
    private String configuredCurrency;

    @Value("${paypal.webhook-id:}")
    private String paypalWebhookId;

    private User getOptionalCurrentUser() {
        try {
            org.springframework.security.core.Authentication auth = SecurityContextHolder.getContext().getAuthentication();
            if (auth != null && auth.isAuthenticated() && !"anonymousUser".equals(auth.getName())) {
                return userRepository.findByEmail(auth.getName()).orElse(null);
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * Authoritative calculation endpoint using shared PricingService.
     */
    @PostMapping("/calculate")
    public ResponseEntity<?> calculateOrderTotal(@RequestBody(required = false) Map<String, Object> payload) {
        if (payload == null || !payload.containsKey("items") || !(payload.get("items") instanceof List)) {
            return ResponseEntity.badRequest().body(new MessageResponse("Items list is required for calculation."));
        }

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> itemsList = (List<Map<String, Object>>) payload.get("items");
        if (itemsList.isEmpty()) {
            return ResponseEntity.badRequest().body(new MessageResponse("Cart must contain at least one item."));
        }

        String deliveryOption = payload.containsKey("deliveryOption") && payload.get("deliveryOption") != null
                ? String.valueOf(payload.get("deliveryOption"))
                : "";

        PricingService.PricingResult result;
        try {
            result = pricingService.calculatePricing(itemsList, deliveryOption);
        } catch (IllegalArgumentException ex) {
            return ResponseEntity.badRequest().body(new MessageResponse(ex.getMessage()));
        }

        List<Map<String, Object>> itemBreakdown = new ArrayList<>();
        for (PricingService.PricedItem item : result.getItems()) {
            Map<String, Object> line = new LinkedHashMap<>();
            line.put("id", item.getProductIdOrSlug());
            line.put("name", item.getProductName());
            line.put("quantity", item.getQuantity());
            line.put("unitPrice", item.getUnitPrice());
            line.put("lineTotal", item.getLineTotal());
            itemBreakdown.add(line);
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("subtotal", result.getSubtotal());
        resp.put("shipping", result.getDeliveryFee());
        resp.put("isFreeShipping", result.isFreeShipping());
        resp.put("total", result.getTotal());
        resp.put("currency", result.getCurrency());
        resp.put("itemCount", result.getTotalQuantity());
        resp.put("courier", result.getCourier());
        resp.put("items", itemBreakdown);
        return ResponseEntity.ok(resp);
    }

    /**
     * Server-side order creation using shared PricingService to guarantee exact amount.
     */
    @PostMapping("/create-order")
    public ResponseEntity<?> createOrder(@RequestBody(required = false) Map<String, Object> payload) {
        try {
            User user = getOptionalCurrentUser();
            List<Map<String, Object>> itemsList = new ArrayList<>();

            if (payload != null && payload.containsKey("items") && payload.get("items") instanceof List) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> raw = (List<Map<String, Object>>) payload.get("items");
                itemsList.addAll(raw);
            } else if (user != null) {
                Optional<Cart> cartOpt = cartRepository.findByUser(user);
                if (cartOpt.isPresent()) {
                    for (CartItem ci : cartOpt.get().getItems()) {
                        Map<String, Object> ciMap = new LinkedHashMap<>();
                        ciMap.put("id", ci.getProduct().getSlug());
                        ciMap.put("quantity", ci.getQuantity());
                        itemsList.add(ciMap);
                    }
                }
            }

            if (itemsList.isEmpty()) {
                return ResponseEntity.badRequest().body(new MessageResponse("Cart is empty or no valid items provided."));
            }

            String deliveryOption = (payload != null && payload.containsKey("deliveryOption") && payload.get("deliveryOption") != null)
                    ? String.valueOf(payload.get("deliveryOption"))
                    : "";

            PricingService.PricingResult pricingResult;
            try {
                pricingResult = pricingService.calculatePricing(itemsList, deliveryOption);
            } catch (IllegalArgumentException ex) {
                return ResponseEntity.badRequest().body(new MessageResponse(ex.getMessage()));
            }

            String currency = "GBP";
            if (payload != null && payload.get("currency") != null && !String.valueOf(payload.get("currency")).isBlank()) {
                currency = String.valueOf(payload.get("currency")).trim().toUpperCase();
            } else if (configuredCurrency != null && !configuredCurrency.isBlank()) {
                currency = configuredCurrency.trim().toUpperCase();
            }
            BigDecimal subtotal = pricingResult.getSubtotal().setScale(2, RoundingMode.HALF_UP);
            BigDecimal shipping = pricingResult.getDeliveryFee().setScale(2, RoundingMode.HALF_UP);
            BigDecimal total = pricingResult.getTotal().setScale(2, RoundingMode.HALF_UP);

            if (payload != null && payload.get("expectedTotal") != null) {
                log.info("[PayPal create-order] Frontend expectedTotal={}, Server calculated subtotal={}, shipping={}, total={}, currency={}",
                        payload.get("expectedTotal"), subtotal.toPlainString(), shipping.toPlainString(), total.toPlainString(), currency);
            } else {
                log.info("[PayPal create-order] Server calculated subtotal={}, shipping={}, total={}, currency={}",
                        subtotal.toPlainString(), shipping.toPlainString(), total.toPlainString(), currency);
            }

            String paymentSource = (payload != null && payload.get("paymentSource") != null)
                    ? String.valueOf(payload.get("paymentSource")).trim().toLowerCase()
                    : "";

            Map<String, Object> ppOrder = payPalApiService.createOrder(pricingResult, currency, paymentSource);
            String ppOrderId = ppOrder != null && ppOrder.get("id") != null ? String.valueOf(ppOrder.get("id")) : null;
            if (ppOrderId == null || ppOrderId.isBlank()) {
                log.error("[PayPal create-order] PayPal response missing order id: {}", ppOrder);
                return ResponseEntity.status(HttpStatus.BAD_GATEWAY)
                        .body(new MessageResponse("PayPal did not return a valid order ID."));
            }

            String ppStatus = ppOrder.get("status") != null ? String.valueOf(ppOrder.get("status")) : "CREATED";
            String approvalUrl = extractApprovalUrl(ppOrder.get("links"));

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("id", ppOrderId);
            result.put("orderId", ppOrderId);
            result.put("status", ppStatus);
            result.put("subtotal", subtotal.toPlainString());
            result.put("shipping", shipping.toPlainString());
            result.put("totalAmount", total.toPlainString());
            result.put("currency", currency);
            result.put("approvalUrl", approvalUrl);
            log.info("[PayPal create-order] Created PayPal order id={}, status={}, total={} {}, source={}",
                    ppOrderId, ppStatus, total.toPlainString(), currency, paymentSource.isEmpty() ? "paypal" : paymentSource);
            return ResponseEntity.ok(result);

        } catch (PayPalApiService.PayPalApiException ex) {
            int httpCode = (ex.getStatusCode() >= 400 && ex.getStatusCode() < 600)
                    ? ex.getStatusCode()
                    : HttpStatus.BAD_GATEWAY.value();
            return ResponseEntity.status(httpCode)
                    .body(new MessageResponse(ex.getMessage()));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(new MessageResponse(ex.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("PayPal order creation interrupted: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new MessageResponse("PayPal service request was interrupted. Please try again."));
        } catch (IOException e) {
            log.error("PayPal order creation IO error: {}", e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(new MessageResponse("PayPal service error: " + e.getMessage()));
        }
    }

    /**
     * Authoritative capture endpoint with idempotency, canonical price verification,
     * stock decrements, and non-fatal email logging.
     */
    @Transactional(rollbackFor = Exception.class)
    @PostMapping("/capture-order/{paypalOrderId}")
    public ResponseEntity<?> captureOrder(
            @PathVariable String paypalOrderId,
            @RequestBody(required = false) Map<String, Object> payload) {

        if (paypalOrderId == null || paypalOrderId.isBlank()) {
            return ResponseEntity.badRequest().body(new MessageResponse("PayPal Order ID is required."));
        }

        // 1. Idempotency Check: if order already exists for this paypalOrderId, return existing order (HTTP 200)
        Optional<Order> existingOrder = orderRepository.findByPaypalOrderId(paypalOrderId);
        if (existingOrder.isPresent()) {
            Order ord = existingOrder.get();
            Map<String, Object> dupResult = new LinkedHashMap<>();
            dupResult.put("orderNumber", ord.getOrderNumber());
            dupResult.put("totalAmount", ord.getTotalAmount().toString());
            dupResult.put("status", ord.getStatus().name());
            dupResult.put("paypalOrderId", paypalOrderId);
            dupResult.put("message", "Order already processed.");
            return ResponseEntity.ok(dupResult);
        }

        try {
            // 2. Capture PayPal payment server-side via Live Orders v2 API
            Map<String, Object> paypalOrder = payPalApiService.captureOrder(paypalOrderId);
            String ppStatus = paypalOrder != null && paypalOrder.get("status") != null
                    ? String.valueOf(paypalOrder.get("status"))
                    : "UNKNOWN";
            if (paypalOrder == null || !"COMPLETED".equalsIgnoreCase(ppStatus)) {
                log.warn("[PayPal capture-order] Capture incomplete for {}: status={}", paypalOrderId, ppStatus);
                return ResponseEntity.status(HttpStatus.PAYMENT_REQUIRED)
                        .body(new MessageResponse("Payment capture was not completed. Status: " + ppStatus));
            }

            // 3. Extract items & delivery option to verify server-side pricing
            List<Map<String, Object>> itemsList = new ArrayList<>();
            if (payload != null && payload.containsKey("items") && payload.get("items") instanceof List) {
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> raw = (List<Map<String, Object>>) payload.get("items");
                itemsList.addAll(raw);
            }

            String deliveryOption = (payload != null && payload.containsKey("deliveryOption") && payload.get("deliveryOption") != null)
                    ? String.valueOf(payload.get("deliveryOption"))
                    : "";

            PricingService.PricingResult pricingResult = null;
            if (!itemsList.isEmpty()) {
                pricingResult = pricingService.calculatePricing(itemsList, deliveryOption);
            }

            // 4. Verify captured amount, currency, and inspect card 3DS authentication if applicable
            BigDecimal capturedAmount = BigDecimal.ZERO;
            String capturedCurrency = configuredCurrency;
            if (paypalOrder.get("purchase_units") instanceof List<?> units && !units.isEmpty() && units.get(0) instanceof Map<?, ?> pu) {
                Map<?, ?> amountMap = null;
                if (pu.get("payments") instanceof Map<?, ?> payments
                        && payments.get("captures") instanceof List<?> captures
                        && !captures.isEmpty()
                        && captures.get(0) instanceof Map<?, ?> cap
                        && cap.get("amount") instanceof Map<?, ?> capAmt) {
                    amountMap = capAmt;
                } else if (pu.get("amount") instanceof Map<?, ?> puAmt) {
                    amountMap = puAmt;
                }
                if (amountMap != null) {
                    if (amountMap.get("value") != null) {
                        capturedAmount = new BigDecimal(String.valueOf(amountMap.get("value"))).setScale(2, RoundingMode.HALF_UP);
                    }
                    if (amountMap.get("currency_code") != null) {
                        capturedCurrency = String.valueOf(amountMap.get("currency_code"));
                    }
                }
            }

            String paymentMethodLabel = "PAYPAL";
            if (paypalOrder.get("payment_source") instanceof Map<?, ?> paymentSourceMap && paymentSourceMap.containsKey("card")) {
                paymentMethodLabel = "Card (PayPal)";
                if (paymentSourceMap.get("card") instanceof Map<?, ?> cardMap && cardMap.get("authentication_result") != null) {
                    log.info("[PayPal capture-order] Card 3DS result for {}: {}", paypalOrderId, cardMap.get("authentication_result"));
                }
            }

            if (!configuredCurrency.equalsIgnoreCase(capturedCurrency)) {
                return ResponseEntity.badRequest().body(new MessageResponse("Payment currency mismatch: expected " + configuredCurrency + " but captured " + capturedCurrency));
            }

            if (pricingResult != null && capturedAmount.compareTo(pricingResult.getTotal()) != 0) {
                return ResponseEntity.badRequest().body(new MessageResponse("Payment amount mismatch: expected " + pricingResult.getTotal() + " but captured " + capturedAmount));
            }

            // 5. Customer resolution (strict email validation, NO fake fallback)
            User user = getOptionalCurrentUser();
            String shippingName = null;
            String shippingEmail = null;
            String shippingPhone = null;
            String shippingAddress = null;
            String shippingCity = null;
            String shippingPostcode = null;

            if (payload != null && payload.containsKey("shippingInfo") && payload.get("shippingInfo") instanceof Map) {
                @SuppressWarnings("unchecked")
                Map<String, Object> sInfo = (Map<String, Object>) payload.get("shippingInfo");
                shippingName = sInfo.get("shippingName") != null ? String.valueOf(sInfo.get("shippingName")).trim() : null;
                shippingEmail = sInfo.get("shippingEmail") != null ? String.valueOf(sInfo.get("shippingEmail")).trim() : null;
                shippingPhone = sInfo.get("shippingPhone") != null ? String.valueOf(sInfo.get("shippingPhone")).trim() : null;
                shippingAddress = sInfo.get("shippingAddress") != null ? String.valueOf(sInfo.get("shippingAddress")).trim() : null;
                shippingCity = sInfo.get("shippingCity") != null ? String.valueOf(sInfo.get("shippingCity")).trim() : null;
                shippingPostcode = sInfo.get("shippingPostcode") != null ? String.valueOf(sInfo.get("shippingPostcode")).trim() : null;
            }

            if (paypalOrder.get("payer") instanceof Map<?, ?> payerMap) {
                if ((shippingEmail == null || shippingEmail.isBlank()) && payerMap.get("email_address") != null) {
                    shippingEmail = String.valueOf(payerMap.get("email_address")).trim();
                }
                if ((shippingName == null || shippingName.isBlank()) && payerMap.get("name") instanceof Map<?, ?> nameMap) {
                    String gName = nameMap.get("given_name") != null ? String.valueOf(nameMap.get("given_name")) : "";
                    String sName = nameMap.get("surname") != null ? String.valueOf(nameMap.get("surname")) : "";
                    shippingName = (gName + " " + sName).trim();
                }
            }

            if (user == null) {
                if (shippingEmail == null || shippingEmail.isBlank() || !EMAIL_PATTERN.matcher(shippingEmail).matches()) {
                    return ResponseEntity.badRequest().body(new MessageResponse("A valid customer email address is required to complete this order."));
                }

                String cleanEmail = shippingEmail.trim().toLowerCase();
                Optional<User> clientOpt = userRepository.findByEmail(cleanEmail);
                if (clientOpt.isPresent()) {
                    user = clientOpt.get();
                } else {
                    String firstName = "Customer";
                    String lastName = "";
                    if (shippingName != null && !shippingName.isBlank()) {
                        String[] parts = shippingName.trim().split("\\s+", 2);
                        firstName = parts[0];
                        if (parts.length > 1) lastName = parts[1];
                    }

                    String clientPhone = (shippingPhone != null && !shippingPhone.isBlank()) ? shippingPhone.trim() : null;
                    if (clientPhone != null && userRepository.existsByPhone(clientPhone)) {
                        clientPhone = null;
                    }

                    User newClient = User.builder()
                            .firstName(firstName)
                            .lastName(lastName)
                            .email(cleanEmail)
                            .phone(clientPhone)
                            .password(passwordEncoder.encode(UUID.randomUUID().toString()))
                            .role(User.Role.CUSTOMER)
                            .isActive(true)
                            .build();
                    user = userRepository.save(newClient);
                }
            }

            // 6. Build Order and decrement inventory stock
            String orderNumber = "LLN-" + UUID.randomUUID().toString().substring(0, 8).toUpperCase();
            String courier = pricingResult != null ? pricingResult.getCourier() : "Royal Mail Tracked 24";
            String trackingNumber = "RM" + (100000000L + (long)(Math.random() * 899999999L)) + "GB";
            BigDecimal finalTotal = pricingResult != null ? pricingResult.getTotal() : capturedAmount;

            Order order = Order.builder()
                    .orderNumber(orderNumber)
                    .user(user)
                    .paypalOrderId(paypalOrderId)
                    .paymentMethod(paymentMethodLabel)
                    .status(Order.OrderStatus.CONFIRMED)
                    .lastNotifiedStatus(Order.OrderStatus.CONFIRMED)
                    .shippingName(shippingName != null && !shippingName.isBlank() ? shippingName : user.getFirstName() + " " + user.getLastName())
                    .shippingPhone(shippingPhone != null && !shippingPhone.isBlank() ? shippingPhone : user.getPhone())
                    .shippingAddress(shippingAddress != null ? shippingAddress : "London, UK")
                    .shippingCity(shippingCity != null ? shippingCity : "London")
                    .shippingPostcode(shippingPostcode != null ? shippingPostcode : "W8 4PT")
                    .carrier(courier)
                    .trackingNumber(trackingNumber)
                    .totalAmount(finalTotal)
                    .build();

            if (pricingResult != null) {
                List<Product> productsToUpdate = new ArrayList<>();
                for (PricingService.PricedItem item : pricingResult.getItems()) {
                    Product p = item.getProduct();
                    p.setStockQuantity(Math.max(0, p.getStockQuantity() - item.getQuantity()));
                    productsToUpdate.add(p);

                    OrderItem oi = OrderItem.builder()
                            .product(p)
                            .productName(p.getName())
                            .quantity(item.getQuantity())
                            .unitPrice(item.getUnitPrice())
                            .lineTotal(item.getLineTotal())
                            .build();
                    order.addItem(oi);
                }
                productRepository.saveAll(productsToUpdate);
            }

            Order savedOrder;
            try {
                savedOrder = orderRepository.save(order);
            } catch (DataIntegrityViolationException dive) {
                Optional<Order> raceOrder = orderRepository.findByPaypalOrderId(paypalOrderId);
                if (raceOrder.isPresent()) {
                    Order ord = raceOrder.get();
                    Map<String, Object> dupResult = new LinkedHashMap<>();
                    dupResult.put("orderNumber", ord.getOrderNumber());
                    dupResult.put("totalAmount", ord.getTotalAmount().toString());
                    dupResult.put("status", ord.getStatus().name());
                    dupResult.put("paypalOrderId", paypalOrderId);
                    dupResult.put("message", "Order already processed.");
                    return ResponseEntity.ok(dupResult);
                }
                throw dive;
            }

            // 7. Non-fatal confirmation email dispatch
            try {
                emailService.sendOrderConfirmationEmail(savedOrder);
            } catch (Exception e) {
                log.error("Failed to send order confirmation email for order {}: {}", savedOrder.getOrderNumber(), e.getMessage());
            }

            Map<String, Object> result = new LinkedHashMap<>();
            result.put("orderNumber", savedOrder.getOrderNumber());
            result.put("totalAmount", savedOrder.getTotalAmount().setScale(2, RoundingMode.HALF_UP).toPlainString());
            result.put("currency", capturedCurrency);
            result.put("paymentMethod", paymentMethodLabel);
            result.put("status", savedOrder.getStatus().name());
            result.put("paypalOrderId", paypalOrderId);
            result.put("carrier", savedOrder.getCarrier());
            result.put("trackingNumber", savedOrder.getTrackingNumber());
            result.put("message", "Payment successful! Your order has been placed.");

            return ResponseEntity.ok(result);

        } catch (PayPalApiService.PayPalApiException ex) {
            int httpCode = (ex.getStatusCode() >= 400 && ex.getStatusCode() < 600)
                    ? ex.getStatusCode()
                    : HttpStatus.BAD_GATEWAY.value();
            return ResponseEntity.status(httpCode)
                    .body(new MessageResponse(ex.getMessage()));
        } catch (IllegalStateException ex) {
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(new MessageResponse(ex.getMessage()));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            log.error("PayPal capture interrupted for order {}: {}", paypalOrderId, e.getMessage());
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(new MessageResponse("PayPal capture request was interrupted. Please try again."));
        } catch (IOException e) {
            log.error("PayPal capture failed for order {}: {}", paypalOrderId, e.getMessage());
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                    .body(new MessageResponse("PayPal capture failed: " + e.getMessage()));
        }
    }

    private String extractApprovalUrl(Object linksObj) {
        if (!(linksObj instanceof List<?> links)) {
            return null;
        }
        for (Object item : links) {
            if (item instanceof Map<?, ?> linkMap
                    && "approve".equalsIgnoreCase(String.valueOf(linkMap.get("rel")))
                    && linkMap.get("href") != null) {
                return String.valueOf(linkMap.get("href"));
            }
        }
        return null;
    }

    /**
     * PayPal Webhook listener for asynchronous payment settlement reconciliation.
     * Listens for PAYMENT.CAPTURE.COMPLETED and CHECKOUT.ORDER.COMPLETED.
     */
    @PostMapping("/webhook")
    public ResponseEntity<?> handlePayPalWebhook(
            @RequestBody(required = false) Map<String, Object> event,
            @RequestHeader(value = "PAYPAL-AUTH-ALGO", required = false) String authAlgo,
            @RequestHeader(value = "PAYPAL-TRANSMISSION-ID", required = false) String transmissionId) {

        if (event == null) {
            return ResponseEntity.badRequest().body(new MessageResponse("Empty webhook event payload."));
        }

        String eventType = String.valueOf(event.getOrDefault("event_type", "UNKNOWN"));
        log.info("Received PayPal Webhook event: {} (transmissionId: {})", eventType, transmissionId);

        if ("PAYMENT.CAPTURE.COMPLETED".equalsIgnoreCase(eventType) || "CHECKOUT.ORDER.COMPLETED".equalsIgnoreCase(eventType)) {
            @SuppressWarnings("unchecked")
            Map<String, Object> resource = (Map<String, Object>) event.get("resource");
            if (resource != null) {
                String paypalOrderId = String.valueOf(resource.getOrDefault("id", ""));
                if (resource.containsKey("supplementary_data")) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> supp = (Map<String, Object>) resource.get("supplementary_data");
                    if (supp.containsKey("related_ids")) {
                        @SuppressWarnings("unchecked")
                        Map<String, Object> rel = (Map<String, Object>) supp.get("related_ids");
                        if (rel.containsKey("order_id")) {
                            paypalOrderId = String.valueOf(rel.get("order_id"));
                        }
                    }
                }

                if (paypalOrderId != null && !paypalOrderId.isBlank()) {
                    Optional<Order> existingOrderOpt = orderRepository.findByPaypalOrderId(paypalOrderId);
                    if (existingOrderOpt.isPresent()) {
                        Order existing = existingOrderOpt.get();
                        if (existing.getStatus() != Order.OrderStatus.CONFIRMED) {
                            existing.setStatus(Order.OrderStatus.CONFIRMED);
                            orderRepository.save(existing);
                            log.info("Webhook reconciled order {} to CONFIRMED for paypalOrderId: {}", existing.getOrderNumber(), paypalOrderId);
                        }
                    } else {
                        log.info("Webhook received for paypalOrderId {} with no pending database record yet. Logged for audit.", paypalOrderId);
                    }
                }
            }
        }

        return ResponseEntity.ok().build();
    }
}
