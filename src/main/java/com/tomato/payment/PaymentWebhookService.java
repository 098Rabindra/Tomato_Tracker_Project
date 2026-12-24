package com.tomato.payment;

import com.tomato.exception.ApiException;
import com.tomato.order.Order;
import com.tomato.order.OrderService;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

@Service
public class PaymentWebhookService {

    private static final HexFormat HEX = HexFormat.of();

    private final PaymentEventRepository paymentEventRepository;
    private final OrderService orderService;
    private final ObjectMapper objectMapper;
    private final String webhookSecret;
    private final long signatureToleranceSeconds;

    public PaymentWebhookService(
            PaymentEventRepository paymentEventRepository,
            OrderService orderService,
            ObjectMapper objectMapper,
            @Value("${app.payment.webhook-secret:whsec_aiopen_r2_test}") String webhookSecret,
            @Value("${app.payment.signature-tolerance-seconds:300}") long signatureToleranceSeconds) {
        this.paymentEventRepository = paymentEventRepository;
        this.orderService = orderService;
        this.objectMapper = objectMapper;
        this.webhookSecret = webhookSecret;
        this.signatureToleranceSeconds = signatureToleranceSeconds;
    }

    public static String computeSignature(String secret, long timestampSeconds, String rawBody) {
        return computeSignature(secret, timestampSeconds, rawBody.getBytes(StandardCharsets.UTF_8));
    }

    public static String computeSignature(String secret, long timestampSeconds, byte[] rawBody) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            byte[] prefix = (timestampSeconds + ".").getBytes(StandardCharsets.UTF_8);
            mac.update(prefix);
            byte[] digest = mac.doFinal(rawBody);
            return HEX.formatHex(digest);
        } catch (Exception ex) {
            throw new IllegalStateException("Failed to compute HMAC-SHA256 signature", ex);
        }
    }

    public void verifySignature(String signatureHeader, byte[] rawBody) {
        if (signatureHeader == null || signatureHeader.isBlank()) {
            throw ApiException.unauthorized("MISSING_SIGNATURE", "X-Signature header is required");
        }

        String timestampPart = null;
        String v1Part = null;
        for (String token : signatureHeader.split(",")) {
            String trimmed = token.trim();
            int eq = trimmed.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = trimmed.substring(0, eq).trim();
            String value = trimmed.substring(eq + 1).trim();
            if ("t".equals(key)) {
                timestampPart = value;
            } else if ("v1".equals(key)) {
                v1Part = value.toLowerCase();
            }
        }

        if (timestampPart == null || v1Part == null || v1Part.isEmpty()) {
            throw ApiException.unauthorized("INVALID_SIGNATURE_FORMAT",
                    "X-Signature must be in format t=<unix_seconds>,v1=<hex_hmac>");
        }

        long timestampSeconds;
        try {
            timestampSeconds = Long.parseLong(timestampPart);
        } catch (NumberFormatException ex) {
            throw ApiException.unauthorized("INVALID_SIGNATURE_TIMESTAMP",
                    "Invalid timestamp in X-Signature header");
        }

        long nowSeconds = Instant.now().getEpochSecond();
        if (Math.abs(nowSeconds - timestampSeconds) > signatureToleranceSeconds) {
            throw ApiException.unauthorized("SIGNATURE_EXPIRED",
                    "Webhook signature timestamp is outside the allowed tolerance window");
        }

        String expectedHex = computeSignature(webhookSecret, timestampSeconds, rawBody);
        byte[] expectedBytes = expectedHex.getBytes(StandardCharsets.UTF_8);
        byte[] providedBytes = v1Part.getBytes(StandardCharsets.UTF_8);

        if (!MessageDigest.isEqual(expectedBytes, providedBytes)) {
            throw ApiException.unauthorized("INVALID_SIGNATURE", "Webhook signature verification failed");
        }
    }

    @Transactional
    public Map<String, Object> processWebhook(String signatureHeader, String rawBody) {
        return processWebhook(signatureHeader, (rawBody != null ? rawBody : "").getBytes(StandardCharsets.UTF_8));
    }

    @Transactional
    public Map<String, Object> processWebhook(String signatureHeader, byte[] rawBody) {
        byte[] safeBytes = rawBody != null ? rawBody : new byte[0];

        // 1. Always verify HMAC-SHA256 signature and timestamp freshness on exact raw bytes
        verifySignature(signatureHeader, safeBytes);

        // 2. Parse JSON payload
        JsonNode root;
        try {
            root = objectMapper.readTree(safeBytes);
        } catch (Exception ex) {
            throw ApiException.badRequest("INVALID_JSON", "Invalid payment webhook JSON payload");
        }

        String eventId = root.path("id").asText("").trim();
        String eventType = root.path("type").asText("").trim();
        JsonNode data = root.path("data");

        if (eventId.isEmpty() || eventType.isEmpty() || data.isMissingNode()) {
            throw ApiException.badRequest("INVALID_WEBHOOK_PAYLOAD",
                    "Webhook payload must include id, type, and data");
        }

        // 3. Idempotency check (already processed event_id -> 200 duplicate, no side effects)
        if (paymentEventRepository.existsByEventId(eventId)) {
            Map<String, Object> dup = new LinkedHashMap<>();
            dup.put("status", "duplicate");
            dup.put("event_id", eventId);
            dup.put("idempotent", true);
            return dup;
        }

        JsonNode orderIdNode = data.has("order_id") ? data.get("order_id") : data.get("orderId");
        if (orderIdNode == null || orderIdNode.isNull()) {
            throw ApiException.badRequest("MISSING_ORDER_ID", "Webhook data must include order_id");
        }

        Long orderId;
        try {
            orderId = orderIdNode.isNumber()
                    ? orderIdNode.longValue()
                    : Long.parseLong(orderIdNode.asText().trim());
        } catch (Exception ex) {
            throw ApiException.badRequest("INVALID_ORDER_ID", "order_id must be a valid numeric ID");
        }

        BigDecimal amount = null;
        if (data.has("amount") && !data.get("amount").isNull()) {
            try {
                amount = new BigDecimal(data.get("amount").asText());
                if (amount.compareTo(BigDecimal.ZERO) <= 0) {
                    throw ApiException.badRequest("INVALID_AMOUNT", "Payment amount must be greater than zero");
                }
            } catch (NumberFormatException ex) {
                throw ApiException.badRequest("INVALID_AMOUNT", "Invalid payment amount");
            }
        }

        // 4. Record event ID atomically (DB unique constraint guards against concurrent duplicates)
        PaymentEvent event = new PaymentEvent(eventId, eventType, orderId, amount, "PROCESSED");
        try {
            paymentEventRepository.saveAndFlush(event);
        } catch (DataIntegrityViolationException ex) {
            Map<String, Object> dup = new LinkedHashMap<>();
            dup.put("status", "duplicate");
            dup.put("event_id", eventId);
            dup.put("idempotent", true);
            return dup;
        }

        // 5. Apply payment state change to order
        Order updatedOrder;
        String outcome;
        if ("payment.succeeded".equalsIgnoreCase(eventType)) {
            updatedOrder = orderService.markPaymentSucceeded(orderId, eventId);
            outcome = "paid";
        } else if ("payment.failed".equalsIgnoreCase(eventType)) {
            updatedOrder = orderService.markPaymentFailed(orderId, eventId);
            outcome = "failed";
        } else {
            updatedOrder = orderService.getOrderById(orderId);
            outcome = "ignored";
        }

        Map<String, Object> response = new LinkedHashMap<>();
        response.put("status", "processed");
        response.put("outcome", outcome);
        response.put("event_id", eventId);
        response.put("order_id", updatedOrder.getId());
        response.put("order_status", updatedOrder.getStatus().name());
        response.put("payment_status", updatedOrder.getPaymentStatus().name());
        return response;
    }
}
