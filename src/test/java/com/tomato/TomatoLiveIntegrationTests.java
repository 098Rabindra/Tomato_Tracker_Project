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

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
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

        // 2. Payment gate: cannot ACCEPT before payment succeeds
        HttpResponse<String> prematureAccept = sendJson("POST", "/api/orders/" + orderId1 + "/status",
                Map.of("status", "ACCEPTED"), restToken, null);
        assertEquals(409, prematureAccept.statusCode());
        assertEquals("PAYMENT_REQUIRED",
                objectMapper.readTree(prematureAccept.body()).get("error").get("code").asText());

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

        // 6. Illegal transition PLACED -> READY rejected
        HttpResponse<String> illegal = sendJson("POST", "/api/orders/" + orderId1 + "/status",
                Map.of("status", "READY"), restToken, null);
        assertEquals(409, illegal.statusCode());

        // 7. Legal transitions: PLACED -> ACCEPTED -> READY
        HttpResponse<String> accepted = sendJson("POST", "/api/orders/" + orderId1 + "/status",
                Map.of("status", "ACCEPTED"), restToken, null);
        assertEquals(200, accepted.statusCode());
        HttpResponse<String> ready = sendJson("POST", "/api/orders/" + orderId1 + "/status",
                Map.of("status", "READY"), restToken, null);
        assertEquals(200, ready.statusCode());

        // 8. Async dispatch creates offer for a nearby rider
        DispatchOffer offer = waitForPendingOffer(orderId1, Duration.ofSeconds(5));
        assertNotNull(offer, "Expected async dispatch offer to be created");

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

        // 10. Rider delivers: READY -> PICKED_UP -> DELIVERED
        assertEquals(200, sendJson("POST", "/api/orders/" + orderId1 + "/status",
                Map.of("status", "PICKED_UP"), chosenRiderToken, null).statusCode());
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
        assertEquals(1, pendingCount, "Parallel dispatch workers must never create duplicate pending offers");
        assertEquals(1, created.get());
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
