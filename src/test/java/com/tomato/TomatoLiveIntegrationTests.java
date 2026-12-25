package com.tomato;

import com.tomato.dispatch.DispatchOffer;
import com.tomato.dispatch.DispatchOfferRepository;
import com.tomato.dispatch.DispatchOfferService;
import com.tomato.dispatch.OfferStatus;
import com.tomato.exception.ApiException;
import com.tomato.order.Order;
import com.tomato.order.OrderRepository;
import com.tomato.order.OrderStatus;
import com.tomato.payment.PaymentWebhookService;
import com.tomato.rider.Rider;
import com.tomato.rider.RiderRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpStatus;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = "app.uploads.dir=target/test-uploads")
class TomatoLiveIntegrationTests {

    private static final String WEBHOOK_SECRET = "whsec_aiopen_r2_test";

    @LocalServerPort
    private int port;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private DispatchOfferService dispatchOfferService;

    @Autowired
    private DispatchOfferRepository offerRepository;

    @Autowired
    private OrderRepository orderRepository;

    @Autowired
    private RiderRepository riderRepository;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private String url(String path) {
        return "http://localhost:" + port + path;
    }

    private HttpResponse<String> sendJson(String method, String path, Object body, String token, Map<String, String> headers)
            throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder()
                .uri(URI.create(url(path)))
                .timeout(Duration.ofSeconds(10));
        if (token != null) {
            builder.header("Authorization", "Bearer " + token);
        }
        if (headers != null) {
            headers.forEach(builder::header);
        }
        if (body != null) {
            String raw = (body instanceof String s) ? s : objectMapper.writeValueAsString(body);
            builder.header("Content-Type", "application/json");
            builder.method(method, HttpRequest.BodyPublishers.ofString(raw, StandardCharsets.UTF_8));
        } else {
            builder.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private HttpResponse<String> uploadImage(String path, String token, byte[] imageBytes) throws Exception {
        String boundary = "TomatoLiveBoundary" + UUID.randomUUID();
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(("--" + boundary + "\r\n"
                + "Content-Disposition: form-data; name=\"image\"; filename=\"dish.png\"\r\n"
                + "Content-Type: image/png\r\n\r\n").getBytes(StandardCharsets.UTF_8));
        body.write(imageBytes);
        body.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(url(path)))
                .timeout(Duration.ofSeconds(10))
                .header("Authorization", "Bearer " + token)
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray()))
                .build();
        return http.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private JsonNode createEvalActors(int riders, int restaurants, int customers, int capacity, double lat, double lng)
            throws Exception {
        HttpResponse<String> resp = sendJson("POST", "/api/eval/actors", Map.of(
                "riders", riders,
                "restaurants", restaurants,
                "customers", customers,
                "rider_capacity", capacity,
                "near", Map.of("lat", lat, "lng", lng)
        ), null, null);
        assertEquals(200, resp.statusCode(), "eval/actors failed: " + resp.body());
        return objectMapper.readTree(resp.body());
    }

    private HttpResponse<String> sendSignedWebhook(String eventId, String type, long orderId, double amount,
                                                   String secret, long tsSeconds) throws Exception {
        String raw = objectMapper.writeValueAsString(Map.of(
                "id", eventId,
                "type", type,
                "data", Map.of("order_id", orderId, "amount", amount)
        ));
        String sig = "t=" + tsSeconds + ",v1=" + PaymentWebhookService.computeSignature(secret, tsSeconds, raw);
        return sendJson("POST", "/api/payments/webhook", raw, null, Map.of("X-Signature", sig));
    }

    private long createOrder(String customerToken, long restaurantId, double total, String idemKey) throws Exception {
        Map<String, String> hdrs = idemKey != null ? Map.of("Idempotency-Key", idemKey) : Map.of();
        HttpResponse<String> resp = sendJson("POST", "/api/orders", Map.of(
                "restaurantId", restaurantId,
                "total", total,
                "dropoffLat", 12.9850,
                "dropoffLng", 77.6050
        ), customerToken, hdrs);
        assertTrue(resp.statusCode() == 201 || resp.statusCode() == 200, "createOrder failed: " + resp.body());
        return objectMapper.readTree(resp.body()).get("id").longValue();
    }

    private JsonNode payAndReadyOrder(String restToken, long orderId, double amount) throws Exception {
        HttpResponse<String> wh = sendSignedWebhook(
                "evt_" + UUID.randomUUID(), "payment.succeeded", orderId, amount,
                WEBHOOK_SECRET, Instant.now().getEpochSecond());
        assertEquals(200, wh.statusCode(), wh.body());

        HttpResponse<String> acc = sendJson("POST", "/api/orders/" + orderId + "/status",
                Map.of("status", "ACCEPTED"), restToken, null);
        assertEquals(200, acc.statusCode(), acc.body());

        HttpResponse<String> rdy = sendJson("POST", "/api/orders/" + orderId + "/status",
                Map.of("status", "READY"), restToken, null);
        assertEquals(200, rdy.statusCode(), rdy.body());
        return objectMapper.readTree(rdy.body());
    }

    private DispatchOffer waitForPendingOffer(long orderId, Duration timeout) throws InterruptedException {
        long deadline = System.currentTimeMillis() + timeout.toMillis();
        while (System.currentTimeMillis() < deadline) {
            List<DispatchOffer> pending = offerRepository.findByOrderId(orderId).stream()
                    .filter(o -> o.getStatus() == OfferStatus.PENDING)
                    .toList();
            if (!pending.isEmpty()) {
                return pending.get(0);
            }
            Thread.sleep(100);
        }
        return null;
    }

    @Test
    void openApiAndDocsEndpointsAreAccessible() throws Exception {
        HttpResponse<String> jsonResp = sendJson("GET", "/v3/api-docs", null, null, null);
        assertEquals(200, jsonResp.statusCode());
        JsonNode spec = objectMapper.readTree(jsonResp.body());
        assertEquals("3.1.0", spec.get("openapi").asText());
        assertTrue(spec.get("paths").has("/api/orders"));
        assertTrue(spec.get("paths").has("/api/payments/webhook"));

        HttpResponse<String> htmlResp = sendJson("GET", "/docs", null, null, null);
        assertEquals(200, htmlResp.statusCode());
        assertTrue(htmlResp.body().contains("Tomato Live"));
    }

    @Test
    void authValidationAndConsistentErrorFormat() throws Exception {
        // Unauthorized request -> consistent error JSON
        HttpResponse<String> unauth = sendJson("GET", "/api/orders/1", null, null, null);
        assertEquals(401, unauth.statusCode());
        JsonNode err = objectMapper.readTree(unauth.body());
        assertEquals("UNAUTHORIZED", err.get("error").get("code").asText());
        assertEquals(401, err.get("status").intValue());
        assertNotNull(err.get("timestamp"));

        // Validation error on bad login
        HttpResponse<String> badLogin = sendJson("POST", "/api/auth/login",
                Map.of("email", "not-an-email", "password", ""), null, null);
        assertEquals(400, badLogin.statusCode());
        assertEquals("VALIDATION_ERROR", objectMapper.readTree(badLogin.body()).get("error").get("code").asText());
    }

    @Test
    void restaurantCanUpdateEveryDishField() throws Exception {
        JsonNode actors = createEvalActors(0, 1, 0, 1, 13.5000, 77.9000);
        JsonNode restaurant = actors.get("restaurants").get(0);
        String restaurantToken = restaurant.get("token").asText();
        long restaurantId = restaurant.get("id").longValue();
        String dishesPath = "/api/restaurants/" + restaurantId + "/dishes";

        HttpResponse<String> created = sendJson("POST", dishesPath, Map.of(
                "name", "Original dish",
                "description", "Original description",
                "price", new BigDecimal("10.50"),
                "imageUrl", "/uploads/original.png",
                "available", true
        ), restaurantToken, null);
        assertEquals(201, created.statusCode(), created.body());
        long dishId = objectMapper.readTree(created.body()).get("id").longValue();

        HttpResponse<String> updated = sendJson("PUT", dishesPath + "/" + dishId, Map.of(
                "name", "Updated dish",
                "description", "Updated description",
                "price", new BigDecimal("25.75"),
                "imageUrl", "/uploads/updated.png",
                "available", false
        ), restaurantToken, null);
        assertEquals(200, updated.statusCode(), updated.body());
        JsonNode updatedDish = objectMapper.readTree(updated.body());
        assertEquals("Updated dish", updatedDish.get("name").asText());
        assertEquals("Updated description", updatedDish.get("description").asText());
        assertEquals(0, new BigDecimal("25.75").compareTo(updatedDish.get("price").decimalValue()));
        assertEquals("/uploads/updated.png", updatedDish.get("imageUrl").asText());
        assertFalse(updatedDish.get("available").asBoolean());

        HttpResponse<String> listed = sendJson("GET", dishesPath, null, restaurantToken, null);
        assertEquals(200, listed.statusCode(), listed.body());
        assertEquals("Updated dish", objectMapper.readTree(listed.body()).get(0).get("name").asText());
    }

    @Test
    void restaurantCanUploadDishImageAndCustomersCanReadIt() throws Exception {
        JsonNode actors = createEvalActors(0, 1, 0, 1, 13.5000, 77.9000);
        JsonNode restaurant = actors.get("restaurants").get(0);
        String token = restaurant.get("token").asText();
        long restaurantId = restaurant.get("id").longValue();
        BufferedImage image = new BufferedImage(2, 2, BufferedImage.TYPE_INT_RGB);
        ByteArrayOutputStream imageBytes = new ByteArrayOutputStream();
        assertTrue(ImageIO.write(image, "png", imageBytes));

        HttpResponse<String> uploaded = uploadImage(
                "/api/restaurants/" + restaurantId + "/dishes/image",
                token,
                imageBytes.toByteArray());
        assertEquals(201, uploaded.statusCode(), uploaded.body());
        String imageUrl = objectMapper.readTree(uploaded.body()).get("imageUrl").asText();
        assertTrue(imageUrl.startsWith("/api/dishes/images/"));

        HttpRequest imageRequest = HttpRequest.newBuilder()
                .uri(URI.create(url(imageUrl)))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();
        HttpResponse<byte[]> served = http.send(imageRequest, HttpResponse.BodyHandlers.ofByteArray());
        assertEquals(200, served.statusCode());
        assertEquals("image/png", served.headers().firstValue("Content-Type").orElse(""));
        assertArrayEquals(imageBytes.toByteArray(), served.body());
        assertTrue(served.headers().firstValue("Cache-Control").orElse("").contains("immutable"));
    }

    @Test
    void riderCollectsCodBeforeDeliveryAndPaymentIsVisibleToEveryOrderOwner() throws Exception {
        JsonNode actors = createEvalActors(2, 1, 1, 2, 25.0000, -120.0000);
        JsonNode rider0 = actors.get("riders").get(0);
        JsonNode rider1 = actors.get("riders").get(1);
        JsonNode restaurant = actors.get("restaurants").get(0);
        JsonNode customer = actors.get("customers").get(0);
        String restaurantToken = restaurant.get("token").asText();
        String customerToken = customer.get("token").asText();
        long restaurantId = restaurant.get("id").longValue();
        BigDecimal total = new BigDecimal("399.00");

        HttpResponse<String> created = sendJson("POST", "/api/orders", Map.of(
                "restaurantId", restaurantId,
                "total", total,
                "itemsSummary", "1 x Hyderabad biryani",
                "paymentMethod", "CASH_ON_DELIVERY",
                "dropoffLat", 13.5010,
                "dropoffLng", 77.9010
        ), customerToken, Map.of("Idempotency-Key", "cod-" + UUID.randomUUID()));
        assertEquals(201, created.statusCode(), created.body());
        JsonNode createdOrder = objectMapper.readTree(created.body());
        long orderId = createdOrder.get("id").longValue();
        assertEquals("CASH_ON_DELIVERY", createdOrder.get("paymentMethod").asText());
        assertEquals("PENDING", createdOrder.get("paymentStatus").asText());

        assertEquals(200, sendJson("POST", "/api/orders/" + orderId + "/status",
                Map.of("status", "ACCEPTED"), restaurantToken, null).statusCode());
        HttpResponse<String> ready = sendJson("POST", "/api/orders/" + orderId + "/status",
                Map.of("status", "READY"), restaurantToken, null);
        assertEquals(200, ready.statusCode(), ready.body());

        DispatchOffer offer = waitForPendingOffer(orderId, Duration.ofSeconds(5));
        assertNotNull(offer, "Expected COD order to be dispatched while payment is pending");
        JsonNode rider = offer.getRiderId().equals(rider0.get("id").longValue()) ? rider0 : rider1;
        long riderId = rider.get("id").longValue();
        String riderToken = rider.get("token").asText();
        assertEquals(offer.getRiderId(), riderId, "Offer must belong to one of this test's riders");
        HttpResponse<String> riderAccept = sendJson("POST",
                "/api/riders/" + riderId + "/offers/" + offer.getId() + "/accept",
                Map.of(), riderToken, null);
        assertEquals(200, riderAccept.statusCode(), riderAccept.body());

        HttpResponse<String> riderOrdersBeforePickup = sendJson("GET", "/api/orders", null, riderToken, null);
        assertEquals(200, riderOrdersBeforePickup.statusCode(), riderOrdersBeforePickup.body());
        assertEquals("CASH_ON_DELIVERY",
                objectMapper.readTree(riderOrdersBeforePickup.body()).get(0).get("paymentMethod").asText());

        HttpResponse<String> collectTooEarly = sendJson("POST", "/api/orders/" + orderId + "/cash-payment",
                Map.of("amount", total), riderToken, null);
        assertEquals(409, collectTooEarly.statusCode());
        assertEquals("ORDER_NOT_PICKED_UP",
                objectMapper.readTree(collectTooEarly.body()).get("error").get("code").asText());

        HttpResponse<String> pickedUp = sendJson("POST", "/api/orders/" + orderId + "/status",
                Map.of("status", "PICKED_UP"), riderToken, null);
        assertEquals(200, pickedUp.statusCode(), pickedUp.body());

        JsonNode unassignedRider = riderId == rider0.get("id").longValue() ? rider1 : rider0;
        HttpResponse<String> unassignedCollection = sendJson("POST",
                "/api/orders/" + orderId + "/cash-payment",
                Map.of("amount", total), unassignedRider.get("token").asText(), null);
        assertEquals(403, unassignedCollection.statusCode(), unassignedCollection.body());

        HttpResponse<String> wrongAmount = sendJson("POST", "/api/orders/" + orderId + "/cash-payment",
                Map.of("amount", new BigDecimal("398.99")), riderToken, null);
        assertEquals(400, wrongAmount.statusCode());
        assertEquals("PAYMENT_AMOUNT_MISMATCH",
                objectMapper.readTree(wrongAmount.body()).get("error").get("code").asText());

        HttpResponse<String> collected = sendJson("POST", "/api/orders/" + orderId + "/cash-payment",
                Map.of("amount", total), riderToken, null);
        assertEquals(200, collected.statusCode(), collected.body());
        assertEquals("PAID", objectMapper.readTree(collected.body()).get("paymentStatus").asText());

        for (String token : List.of(customerToken, restaurantToken, riderToken)) {
            HttpResponse<String> visibleOrders = sendJson("GET", "/api/orders", null, token, null);
            assertEquals(200, visibleOrders.statusCode(), visibleOrders.body());
            JsonNode visibleOrder = objectMapper.readTree(visibleOrders.body()).get(0);
            assertEquals(orderId, visibleOrder.get("id").longValue());
            assertEquals("PAID", visibleOrder.get("paymentStatus").asText());
        }

        HttpResponse<String> delivered = sendJson("POST", "/api/orders/" + orderId + "/status",
                Map.of("status", "DELIVERED"), riderToken, null);
        assertEquals(200, delivered.statusCode(), delivered.body());
        assertEquals("DELIVERED", objectMapper.readTree(delivered.body()).get("status").asText());
        HttpResponse<String> riderDeliveryHistory = sendJson("GET", "/api/orders", null, riderToken, null);
        JsonNode riderOrders = objectMapper.readTree(riderDeliveryHistory.body());
        boolean riderSeesCompletedDelivery = false;
        for (JsonNode riderOrder : riderOrders) {
            if (riderOrder.get("id").longValue() == orderId
                    && "DELIVERED".equals(riderOrder.get("status").asText())) {
                riderSeesCompletedDelivery = true;
                break;
            }
        }
        assertTrue(riderSeesCompletedDelivery, "Rider should see the completed delivery in their order list");
    }

    @Test
    void idempotencyPaymentSecurityStateMachineAndAiSupportEndToEnd() throws Exception {
        // Isolate far away from other tests
        JsonNode actors = createEvalActors(2, 1, 1, 2, 13.5000, 77.9000);
        JsonNode rider0 = actors.get("riders").get(0);
        JsonNode rest = actors.get("restaurants").get(0);
        JsonNode cust = actors.get("customers").get(0);

        String custToken = cust.get("token").asText();
        String restToken = rest.get("token").asText();
        String riderToken = rider0.get("token").asText();
        long restId = rest.get("id").longValue();
        long riderId = rider0.get("id").longValue();

        // 1. Idempotent order creation
        String idemKey = "idem-" + UUID.randomUUID();
        long orderId1 = createOrder(custToken, restId, 249.50, idemKey);
        long orderId2 = createOrder(custToken, restId, 249.50, idemKey);
        assertEquals(orderId1, orderId2, "Duplicate Idempotency-Key must return the same order");

        // Verify required fields: id, status, total
        HttpResponse<String> getOrd = sendJson("GET", "/api/orders/" + orderId1, null, custToken, null);
        assertEquals(200, getOrd.statusCode());
        JsonNode ordJson = objectMapper.readTree(getOrd.body());
        assertEquals(orderId1, ordJson.get("id").longValue());
        assertEquals("PLACED", ordJson.get("status").asText());
        assertEquals(0, new BigDecimal("249.50").compareTo(new BigDecimal(ordJson.get("total").asText())));

        // 2. The restaurant cannot skip directly from PLACED to READY.
        HttpResponse<String> illegalReady = sendJson("POST", "/api/orders/" + orderId1 + "/status",
                Map.of("status", "READY"), restToken, null);
        assertEquals(409, illegalReady.statusCode());
        assertEquals("INVALID_STATE_TRANSITION",
                objectMapper.readTree(illegalReady.body()).get("error").get("code").asText());

        // The restaurant may accept before payment, but cannot mark the order ready yet.
        HttpResponse<String> acceptedBeforePayment = sendJson("POST", "/api/orders/" + orderId1 + "/status",
                Map.of("status", "ACCEPTED"), restToken, null);
        assertEquals(200, acceptedBeforePayment.statusCode(), acceptedBeforePayment.body());
        HttpResponse<String> readyBeforePayment = sendJson("POST", "/api/orders/" + orderId1 + "/status",
                Map.of("status", "READY"), restToken, null);
        assertEquals(409, readyBeforePayment.statusCode());
        assertEquals("PAYMENT_REQUIRED",
                objectMapper.readTree(readyBeforePayment.body()).get("error").get("code").asText());

        // 3. Forged signature rejected
        HttpResponse<String> forged = sendSignedWebhook(
                "evt_forged_" + UUID.randomUUID(), "payment.succeeded", orderId1, 249.50,
                "wrong_secret", Instant.now().getEpochSecond());
        assertEquals(401, forged.statusCode());

        // 4. Replayed/expired timestamp rejected
        HttpResponse<String> replayed = sendSignedWebhook(
                "evt_old_" + UUID.randomUUID(), "payment.succeeded", orderId1, 249.50,
                WEBHOOK_SECRET, Instant.now().getEpochSecond() - 600);
        assertEquals(401, replayed.statusCode());

        // 5. Valid webhook succeeds & duplicate event_id is idempotent
        String validEvt = "evt_ok_" + UUID.randomUUID();
        long nowTs = Instant.now().getEpochSecond();
        HttpResponse<String> paid = sendSignedWebhook(validEvt, "payment.succeeded", orderId1, 249.50,
                WEBHOOK_SECRET, nowTs);
        assertEquals(200, paid.statusCode());
        assertEquals("processed", objectMapper.readTree(paid.body()).get("status").asText());

        HttpResponse<String> dup = sendSignedWebhook(validEvt, "payment.succeeded", orderId1, 249.50,
                WEBHOOK_SECRET, nowTs);
        assertEquals(200, dup.statusCode());
        assertEquals("duplicate", objectMapper.readTree(dup.body()).get("status").asText());

        // 6. Payment confirmation enables the restaurant to mark the accepted order ready.
        HttpResponse<String> ready = sendJson("POST", "/api/orders/" + orderId1 + "/status",
                Map.of("status", "READY"), restToken, null);
        assertEquals(200, ready.statusCode());

        // 8. Async dispatch creates offer for a nearby rider
        DispatchOffer offer = waitForPendingOffer(orderId1, Duration.ofSeconds(5));
        assertNotNull(offer, "Expected async dispatch offer to be created");

        HttpResponse<String> pickupWithoutRider = sendJson("POST", "/api/orders/" + orderId1 + "/status",
                Map.of("status", "PICKED_UP"), restToken, null);
        assertEquals(409, pickupWithoutRider.statusCode());
        assertEquals("NO_RIDER_ASSIGNED",
                objectMapper.readTree(pickupWithoutRider.body()).get("error").get("code").asText());

        JsonNode offeredRider = offer.getRiderId().equals(riderId) ? rider0 : actors.get("riders").get(1);
        long chosenRiderId = offeredRider.get("id").longValue();
        String chosenRiderToken = offeredRider.get("token").asText();

        // Check GET /api/riders/:id/offers exact contract
        HttpResponse<String> offersResp = sendJson("GET", "/api/riders/" + chosenRiderId + "/offers",
                null, chosenRiderToken, null);
        assertEquals(200, offersResp.statusCode());
        JsonNode offersArr = objectMapper.readTree(offersResp.body()).get("offers");
        assertTrue(offersArr.isArray() && offersArr.size() >= 1);
        assertTrue(offersArr.get(0).has("offer_id"));
        assertTrue(offersArr.get(0).has("order_id"));

        // Accept offer
        HttpResponse<String> acceptResp = sendJson("POST",
                "/api/riders/" + chosenRiderId + "/offers/" + offer.getId() + "/accept",
                Map.of(), chosenRiderToken, null);
        assertEquals(200, acceptResp.statusCode(), acceptResp.body());

        // 9. AI support answers grounded in real order status via tool calls
        HttpResponse<String> supportResp = sendJson("POST", "/api/support/ask", Map.of(
                "order_id", orderId1,
                "question", "where is my order and why is it late?"
        ), custToken, null);
        assertEquals(200, supportResp.statusCode(), supportResp.body());
        JsonNode sup = objectMapper.readTree(supportResp.body());
        assertEquals("READY", sup.get("status").asText());
        assertTrue(sup.get("grounded").asBoolean());
        assertTrue(sup.get("answer").asText().contains("READY"));
        assertTrue(sup.get("tool_calls").isArray() && sup.get("tool_calls").size() >= 4);

        // The owning restaurant can confirm pickup once a rider is assigned.
        HttpResponse<String> restaurantPickup = sendJson("POST", "/api/orders/" + orderId1 + "/status",
                Map.of("status", "PICKED_UP"), restToken, null);
        assertEquals(200, restaurantPickup.statusCode(), restaurantPickup.body());

        HttpResponse<String> onlineCashCollection = sendJson("POST",
                "/api/orders/" + orderId1 + "/cash-payment",
                Map.of("amount", new BigDecimal("249.50")), chosenRiderToken, null);
        assertEquals(409, onlineCashCollection.statusCode());
        assertEquals("CASH_PAYMENT_NOT_ALLOWED",
                objectMapper.readTree(onlineCashCollection.body()).get("error").get("code").asText());

        // 10. The assigned rider completes delivery after restaurant pickup confirmation.
        assertEquals(200, sendJson("POST", "/api/orders/" + orderId1 + "/status",
                Map.of("status", "DELIVERED"), chosenRiderToken, null).statusCode());

        // Cannot transition DELIVERED -> CANCELLED
        assertEquals(409, sendJson("POST", "/api/orders/" + orderId1 + "/status",
                Map.of("status", "CANCELLED"), restToken, null).statusCode());
    }

    @Test
    void concurrentAcceptRacePreventsDoubleAssignment() throws Exception {
        JsonNode actors = createEvalActors(5, 1, 1, 2, 14.5000, 77.5000);
        String custToken = actors.get("customers").get(0).get("token").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        long restId = actors.get("restaurants").get(0).get("id").longValue();

        long orderId = createOrder(custToken, restId, 300.00, "race-double-" + UUID.randomUUID());
        payAndReadyOrder(restToken, orderId, 300.00);

        // Create 5 competing PENDING offers for the same order to simulate a severe parallel dispatch race
        List<DispatchOffer> competingOffers = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            long riderId = actors.get("riders").get(i).get("id").longValue();
            DispatchOffer offer = new DispatchOffer();
            offer.setOrderId(orderId);
            offer.setRiderId(riderId);
            offer.setStatus(OfferStatus.PENDING);
            offer.setAttemptNumber(i + 1);
            offer.setCreatedAt(LocalDateTime.now());
            offer.setExpiresAt(LocalDateTime.now().plusSeconds(30));
            competingOffers.add(offerRepository.saveAndFlush(offer));
        }

        // Fire all 5 accepts at the exact same instant
        ExecutorService pool = Executors.newFixedThreadPool(5);
        CountDownLatch startGate = new CountDownLatch(1);
        AtomicInteger winners = new AtomicInteger(0);
        AtomicInteger conflicts = new AtomicInteger(0);
        List<Future<?>> futures = new ArrayList<>();

        for (DispatchOffer offer : competingOffers) {
            futures.add(pool.submit(() -> {
                try {
                    startGate.await();
                    dispatchOfferService.acceptOffer(offer.getId(), offer.getRiderId());
                    winners.incrementAndGet();
                } catch (ApiException ex) {
                    if (ex.getStatus() == HttpStatus.CONFLICT) {
                        conflicts.incrementAndGet();
                    }
                } catch (Exception ignored) {
                    conflicts.incrementAndGet();
                }
            }));
        }

        startGate.countDown();
        for (Future<?> f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();

        assertEquals(1, winners.get(), "Exactly ONE rider must win a concurrent race for an order");
        assertEquals(4, conflicts.get(), "All other 4 competing accepts must be rejected");

        Order finalOrder = orderRepository.findById(orderId).orElseThrow();
        assertNotNull(finalOrder.getRiderId());
        long acceptedCount = offerRepository.findByOrderId(orderId).stream()
                .filter(o -> o.getStatus() == OfferStatus.ACCEPTED)
                .count();
        assertEquals(1, acceptedCount);
    }

    @Test
    void concurrentAcceptRespectsRiderCapacityLimit() throws Exception {
        // One rider with capacity = 2 competing for 5 simultaneous orders
        JsonNode actors = createEvalActors(1, 1, 1, 2, 15.5000, 77.5000);
        long riderId = actors.get("riders").get(0).get("id").longValue();
        String custToken = actors.get("customers").get(0).get("token").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        long restId = actors.get("restaurants").get(0).get("id").longValue();

        List<DispatchOffer> offers = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            long orderId = createOrder(custToken, restId, 150.00 + i, "cap-" + i + "-" + UUID.randomUUID());
            payAndReadyOrder(restToken, orderId, 150.00 + i);
            DispatchOffer offer = new DispatchOffer();
            offer.setOrderId(orderId);
            offer.setRiderId(riderId);
            offer.setStatus(OfferStatus.PENDING);
            offer.setAttemptNumber(1);
            offer.setCreatedAt(LocalDateTime.now());
            offer.setExpiresAt(LocalDateTime.now().plusSeconds(30));
            offers.add(offerRepository.saveAndFlush(offer));
        }

        ExecutorService pool = Executors.newFixedThreadPool(5);
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger accepted = new AtomicInteger(0);
        List<Future<?>> futures = new ArrayList<>();

        for (DispatchOffer offer : offers) {
            futures.add(pool.submit(() -> {
                try {
                    gate.await();
                    dispatchOfferService.acceptOffer(offer.getId(), riderId);
                    accepted.incrementAndGet();
                } catch (Exception ignored) {
                }
            }));
        }

        gate.countDown();
        for (Future<?> f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();

        Rider finalRider = riderRepository.findById(riderId).orElseThrow();
        assertEquals(2, accepted.get(), "Rider with capacity 2 must never accept more than 2 orders");
        assertEquals(2, finalRider.getActiveOrderCount());
        assertFalse(finalRider.isAvailable(), "Rider at capacity must be marked unavailable");
    }

    @Test
    void acceptAfterTimeoutExpiresOfferAndRejectsWith409() throws Exception {
        JsonNode actors = createEvalActors(2, 1, 1, 2, 16.5000, 77.5000);
        long rider1 = actors.get("riders").get(0).get("id").longValue();
        String rider1Token = actors.get("riders").get(0).get("token").asText();
        String custToken = actors.get("customers").get(0).get("token").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        long restId = actors.get("restaurants").get(0).get("id").longValue();

        long orderId = createOrder(custToken, restId, 200.00, "timeout-" + UUID.randomUUID());
        payAndReadyOrder(restToken, orderId, 200.00);

        // Insert an already-expired offer for rider1
        DispatchOffer expired = new DispatchOffer();
        expired.setOrderId(orderId);
        expired.setRiderId(rider1);
        expired.setStatus(OfferStatus.PENDING);
        expired.setAttemptNumber(1);
        expired.setCreatedAt(LocalDateTime.now().minusSeconds(45));
        expired.setExpiresAt(LocalDateTime.now().minusSeconds(15));
        expired = offerRepository.saveAndFlush(expired);

        HttpResponse<String> resp = sendJson("POST",
                "/api/riders/" + rider1 + "/offers/" + expired.getId() + "/accept",
                Map.of(), rider1Token, null);
        assertEquals(409, resp.statusCode(), resp.body());
        assertEquals("OFFER_EXPIRED", objectMapper.readTree(resp.body()).get("error").get("code").asText());

        DispatchOffer reloaded = offerRepository.findById(expired.getId()).orElseThrow();
        assertEquals(OfferStatus.EXPIRED, reloaded.getStatus(), "Expired offer status must be persisted");
    }

    @Test
    void sseTrackingStreamsSnapshotAndLiveLocationUpdates() throws Exception {
        JsonNode actors = createEvalActors(1, 1, 1, 2, 17.5000, 77.5000);
        long riderId = actors.get("riders").get(0).get("id").longValue();
        String riderToken = actors.get("riders").get(0).get("token").asText();
        String custToken = actors.get("customers").get(0).get("token").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        long restId = actors.get("restaurants").get(0).get("id").longValue();

        long orderId = createOrder(custToken, restId, 180.00, "sse-" + UUID.randomUUID());
        payAndReadyOrder(restToken, orderId, 180.00);

        DispatchOffer offer = waitForPendingOffer(orderId, Duration.ofSeconds(5));
        assertNotNull(offer);
        assertEquals(200, sendJson("POST", "/api/riders/" + riderId + "/offers/" + offer.getId() + "/accept",
                Map.of(), riderToken, null).statusCode());

        // Subscribe to SSE stream using query ?token= (just like browser EventSource)
        HttpRequest sseReq = HttpRequest.newBuilder()
                .uri(URI.create(url("/api/orders/" + orderId + "/track?token=" + custToken)))
                .timeout(Duration.ofSeconds(10))
                .GET()
                .build();

        HttpResponse<java.io.InputStream> sseResp = http.send(sseReq, HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, sseResp.statusCode());

        StringBuilder captured = new StringBuilder();
        ExecutorService readerPool = Executors.newSingleThreadExecutor();
        Future<Boolean> gotLocation = readerPool.submit(() -> {
            try (BufferedReader br = new BufferedReader(new InputStreamReader(sseResp.body(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) {
                    captured.append(line).append('\n');
                    if (captured.toString().contains("event:location")) {
                        return true;
                    }
                }
            }
            return false;
        });

        // Give SSE subscription a moment to register, then push a rider location ping
        Thread.sleep(300);
        assertEquals(200, sendJson("POST", "/api/riders/" + riderId + "/location",
                Map.of("lat", 17.5030, "lng", 77.5020), riderToken, null).statusCode());

        assertTrue(gotLocation.get(5, TimeUnit.SECONDS),
                "Expected SSE stream to deliver live location event; got:\n" + captured);
        assertTrue(captured.toString().contains("event:snapshot"));
        assertTrue(captured.toString().contains("eta_minutes"));
        sseResp.body().close();
        readerPool.shutdownNow();
    }

    @Test
    void parallelDispatchWorkersNeverCreateDuplicatePendingOffers() throws Exception {
        JsonNode actors = createEvalActors(4, 1, 1, 2, 18.5000, 77.5000);
        String custToken = actors.get("customers").get(0).get("token").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        long restId = actors.get("restaurants").get(0).get("id").longValue();

        long orderId = createOrder(custToken, restId, 220.00, "pdisp-" + UUID.randomUUID());
        // Pay & accept, then transition directly via DB to READY to avoid background worker racing the latch test
        HttpResponse<String> wh = sendSignedWebhook(
                "evt_pd_" + UUID.randomUUID(), "payment.succeeded", orderId, 220.00,
                WEBHOOK_SECRET, Instant.now().getEpochSecond());
        assertEquals(200, wh.statusCode());
        assertEquals(200, sendJson("POST", "/api/orders/" + orderId + "/status",
                Map.of("status", "ACCEPTED"), restToken, null).statusCode());

        Order ord = orderRepository.findById(orderId).orElseThrow();
        ord.setStatus(OrderStatus.READY);
        ord.setReadyAt(LocalDateTime.now());
        orderRepository.saveAndFlush(ord);

        ExecutorService pool = Executors.newFixedThreadPool(8);
        CountDownLatch gate = new CountDownLatch(1);
        AtomicInteger created = new AtomicInteger(0);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            futures.add(pool.submit(() -> {
                try {
                    gate.await();
                    if (dispatchOfferService.dispatchNextRider(orderId).isPresent()) {
                        created.incrementAndGet();
                    }
                } catch (Exception ignored) {
                }
            }));
        }
        gate.countDown();
        for (Future<?> f : futures) {
            f.get(10, TimeUnit.SECONDS);
        }
        pool.shutdown();

        long pendingCount = offerRepository.findByOrderId(orderId).stream()
                .filter(o -> o.getStatus() == OfferStatus.PENDING)
                .count();
        List<DispatchOffer> pendingOffers = offerRepository.findByOrderId(orderId).stream()
                .filter(o -> o.getStatus() == OfferStatus.PENDING)
                .toList();
        assertEquals(4, pendingCount, "Every eligible nearby rider should receive an offer");
        assertEquals(4, pendingOffers.stream().map(DispatchOffer::getRiderId).distinct().count(),
                "Each eligible rider should receive only one offer for the order");
        assertEquals(1, created.get());

        DispatchOffer winningOffer = pendingOffers.get(0);
        JsonNode winningRider = null;
        for (JsonNode candidate : actors.get("riders")) {
            if (candidate.get("id").longValue() == winningOffer.getRiderId()) {
                winningRider = candidate;
                break;
            }
        }
        assertNotNull(winningRider);
        HttpResponse<String> accepted = sendJson("POST",
                "/api/riders/" + winningOffer.getRiderId() + "/offers/" + winningOffer.getId() + "/accept",
                Map.of(), winningRider.get("token").asText(), null);
        assertEquals(200, accepted.statusCode(), accepted.body());

        DispatchOffer competingOffer = pendingOffers.get(1);
        JsonNode competingRider = null;
        for (JsonNode candidate : actors.get("riders")) {
            if (candidate.get("id").longValue() == competingOffer.getRiderId()) {
                competingRider = candidate;
                break;
            }
        }
        assertNotNull(competingRider);
        HttpResponse<String> competingAccept = sendJson("POST",
                "/api/riders/" + competingOffer.getRiderId() + "/offers/" + competingOffer.getId() + "/accept",
                Map.of(), competingRider.get("token").asText(), null);
        assertEquals(409, competingAccept.statusCode(), competingAccept.body());
        assertEquals(1, offerRepository.findByOrderId(orderId).stream()
                .filter(o -> o.getStatus() == OfferStatus.ACCEPTED)
                .count(), "Only one rider may win the broadcast offers");
    }

    @Test
    void dispatchRadiusExpandsForReadyOrdersWithoutInitialCandidates() throws Exception {
        JsonNode actors = createEvalActors(1, 1, 1, 2, 40.0000, -70.0000);
        JsonNode rider = actors.get("riders").get(0);
        long riderId = rider.get("id").longValue();
        String riderToken = rider.get("token").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        long restId = actors.get("restaurants").get(0).get("id").longValue();

        HttpResponse<String> location = sendJson("POST", "/api/riders/" + riderId + "/location",
                Map.of("latitude", 40.1050, "longitude", -70.0000), riderToken, null);
        assertEquals(200, location.statusCode(), location.body());

        long orderId = createOrder(
                actors.get("customers").get(0).get("token").asText(),
                restId, 175.00, "radius-" + UUID.randomUUID());
        payAndReadyOrder(restToken, orderId, 175.00);

        assertTrue(dispatchOfferService.dispatchNextRider(orderId).isEmpty(),
                "A rider beyond the initial radius should not receive the first offer");

        Order order = orderRepository.findById(orderId).orElseThrow();
        order.setReadyAt(LocalDateTime.now().minusSeconds(120));
        orderRepository.saveAndFlush(order);

        DispatchOffer offer = dispatchOfferService.dispatchNextRider(orderId).orElse(null);
        assertNotNull(offer, "The dispatch radius should expand after an order waits without candidates");
        assertEquals(riderId, offer.getRiderId());
        assertTrue(offer.getDistanceKm() > 5.0 && offer.getDistanceKm() < 15.0);
    }

    @Test
    void rejectOfferMovesImmediatelyToNextRider() throws Exception {
        JsonNode actors = createEvalActors(2, 1, 1, 2, 19.5000, 77.5000);
        String custToken = actors.get("customers").get(0).get("token").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        long restId = actors.get("restaurants").get(0).get("id").longValue();

        long orderId = createOrder(custToken, restId, 199.00, "rej-" + UUID.randomUUID());
        payAndReadyOrder(restToken, orderId, 199.00);

        DispatchOffer firstOffer = waitForPendingOffer(orderId, Duration.ofSeconds(5));
        assertNotNull(firstOffer);
        long firstRiderId = firstOffer.getRiderId();
        JsonNode firstRider = actors.get("riders").get(0).get("id").longValue() == firstRiderId
                ? actors.get("riders").get(0) : actors.get("riders").get(1);

        HttpResponse<String> rej = sendJson("POST",
                "/api/riders/" + firstRiderId + "/offers/" + firstOffer.getId() + "/reject",
                Map.of(), firstRider.get("token").asText(), null);
        assertEquals(200, rej.statusCode(), rej.body());

        long deadline = System.currentTimeMillis() + 5000;
        DispatchOffer nextOffer = null;
        while (System.currentTimeMillis() < deadline) {
            nextOffer = offerRepository.findByOrderId(orderId).stream()
                    .filter(o -> o.getStatus() == OfferStatus.PENDING && !o.getRiderId().equals(firstRiderId))
                    .findFirst().orElse(null);
            if (nextOffer != null) {
                break;
            }
            Thread.sleep(100);
        }
        assertNotNull(nextOffer, "After rejection, order must move to the next available rider");
        assertNotEquals(firstRiderId, nextOffer.getRiderId());
    }

    @Test
    void concurrentDuplicateIdempotencyKeyCreatesSingleOrder() throws Exception {
        JsonNode actors = createEvalActors(1, 1, 1, 2, 20.5000, 77.5000);
        String custToken = actors.get("customers").get(0).get("token").asText();
        long restId = actors.get("restaurants").get(0).get("id").longValue();
        String sharedKey = "conc-idem-" + UUID.randomUUID();

        ExecutorService pool = Executors.newFixedThreadPool(5);
        CountDownLatch gate = new CountDownLatch(1);
        List<Future<Long>> futures = new ArrayList<>();
        String payload = objectMapper.writeValueAsString(Map.of(
                "restaurant_id", restId,
                "total", 345.00,
                "items", List.of(Map.of("name", "Biryani", "qty", 1)),
                "dropoff", Map.of("lat", 20.51, "lng", 77.51)
        ));

        for (int i = 0; i < 5; i++) {
            futures.add(pool.submit(() -> {
                gate.await();
                HttpResponse<String> resp = sendJson("POST", "/api/orders", payload, custToken,
                        Map.of("Idempotency-Key", sharedKey));
                assertTrue(resp.statusCode() == 200 || resp.statusCode() == 201, resp.body());
                return objectMapper.readTree(resp.body()).get("id").longValue();
            }));
        }
        gate.countDown();

        Long firstId = futures.get(0).get(10, TimeUnit.SECONDS);
        for (Future<Long> f : futures) {
            assertEquals(firstId, f.get(10, TimeUnit.SECONDS),
                    "All concurrent duplicate Idempotency-Key requests must return the same order ID");
        }
        pool.shutdown();
    }

    @Test
    void cancelledOrderSupersedesPendingOffers() throws Exception {
        JsonNode actors = createEvalActors(1, 1, 1, 2, 21.5000, 77.5000);
        long riderId = actors.get("riders").get(0).get("id").longValue();
        String riderToken = actors.get("riders").get(0).get("token").asText();
        String custToken = actors.get("customers").get(0).get("token").asText();
        String restToken = actors.get("restaurants").get(0).get("token").asText();
        long restId = actors.get("restaurants").get(0).get("id").longValue();

        long orderId = createOrder(custToken, restId, 175.00, "cancel-" + UUID.randomUUID());
        // Customer cancels in PLACED state
        HttpResponse<String> cancelResp = sendJson("POST", "/api/orders/" + orderId + "/status",
                Map.of("status", "CANCELLED", "reason", "Changed my mind"), custToken, null);
        assertEquals(200, cancelResp.statusCode(), cancelResp.body());
        assertEquals("CANCELLED", objectMapper.readTree(cancelResp.body()).get("status").asText());

        // Customer AI support returns CANCELLED grounded status
        HttpResponse<String> sup = sendJson("POST", "/api/support/ask",
                Map.of("order_id", orderId, "question", "where is my order?"), custToken, null);
        assertEquals(200, sup.statusCode());
        assertEquals("CANCELLED", objectMapper.readTree(sup.body()).get("status").asText());
        assertEquals("CANCELLED", objectMapper.readTree(sup.body()).get("delay_reason").asText());

        // Cannot transition CANCELLED -> ACCEPTED
        assertEquals(409, sendJson("POST", "/api/orders/" + orderId + "/status",
                Map.of("status", "ACCEPTED"), restToken, null).statusCode());

        // Also ensure rider cannot accept a pending offer on a cancelled order
        long order2 = createOrder(custToken, restId, 190.00, "cancel2-" + UUID.randomUUID());
        payAndReadyOrder(restToken, order2, 190.00);
        DispatchOffer off = waitForPendingOffer(order2, Duration.ofSeconds(5));
        assertNotNull(off);
        // Directly cancel via DB to simulate admin cancellation mid-offer
        Order o2 = orderRepository.findById(order2).orElseThrow();
        o2.setStatus(OrderStatus.CANCELLED);
        orderRepository.saveAndFlush(o2);
        HttpResponse<String> lateAccept = sendJson("POST",
                "/api/riders/" + riderId + "/offers/" + off.getId() + "/accept",
                Map.of(), riderToken, null);
        assertEquals(409, lateAccept.statusCode());
    }
}
