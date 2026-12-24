package com.tomato.simulator;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Pure Java 25 Fleet & Order Load Simulator (zero external dependencies).
 *
 * Defaults match G2 (200 orders, 100 moving riders).
 * Pass --orders 300 --riders 100 --duration 120 for the evaluation benchmark profile.
 *
 * Usage:
 *   mvn -q compile exec:java -Dexec.mainClass="com.tomato.simulator.LoadSimulator"
 *   java src/main/java/com/tomato/simulator/LoadSimulator.java --base-url http://localhost:8080 --orders 200 --riders 100
 *   java src/main/java/com/tomato/simulator/LoadSimulator.java --base-url http://localhost:8080 --orders 300 --riders 100 --duration 120
 */
public class LoadSimulator {

    private static final HexFormat HEX = HexFormat.of();
    private static final Pattern OFFER_PATTERN = Pattern.compile(
            "\"offer_id\"\\s*:\\s*(\\d+).*?\"order_id\"\\s*:\\s*(\\d+)");
    private static final Pattern ID_PATTERN = Pattern.compile("\"id\"\\s*:\\s*(\\d+)");
    private static final Pattern RIDER_ACTOR_PATTERN = Pattern.compile(
            "\\{\\s*\"id\"\\s*:\\s*(\\d+)\\s*,\\s*\"token\"\\s*:\\s*\"([^\"]+)\"\\s*,\\s*\"capacity\"\\s*:\\s*(\\d+)\\s*}");
    private static final Pattern SIMPLE_ACTOR_PATTERN = Pattern.compile(
            "\\{\\s*\"id\"\\s*:\\s*(\\d+)\\s*,\\s*\"token\"\\s*:\\s*\"([^\"]+)\"\\s*}");

    private final String baseUrl;
    private final int numRiders;
    private final int numRestaurants;
    private final int numCustomers;
    private final int numOrders;
    private final int capacity;
    private final int durationSeconds;
    private final String webhookSecret;
    private final double centerLat;
    private final double centerLng;

    private final HttpClient http = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private final AtomicBoolean stop = new AtomicBoolean(false);
    private final AtomicInteger locationPings = new AtomicInteger();
    private final AtomicInteger locationErrors = new AtomicInteger();
    private final AtomicInteger ordersCreated = new AtomicInteger();
    private final AtomicInteger ordersPaid = new AtomicInteger();
    private final AtomicInteger ordersReady = new AtomicInteger();
    private final AtomicInteger offersAccepted = new AtomicInteger();
    private final AtomicInteger ordersDelivered = new AtomicInteger();
    private final AtomicInteger doubleAssignments = new AtomicInteger();
    private final AtomicInteger capacityViolations = new AtomicInteger();
    private final AtomicInteger errors = new AtomicInteger();

    private final ConcurrentHashMap<Long, Long> orderToRider = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Set<Long>> riderActive = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Long, Long> readyTimeMillis = new ConcurrentHashMap<>();
    private final List<Double> dispatchLatenciesSec = Collections.synchronizedList(new ArrayList<>());

    public LoadSimulator(String baseUrl, int numRiders, int numRestaurants, int numCustomers,
                         int numOrders, int capacity, int durationSeconds, String webhookSecret,
                         double centerLat, double centerLng) {
        this.baseUrl = baseUrl.replaceAll("/+$", "");
        this.numRiders = numRiders;
        this.numRestaurants = numRestaurants;
        this.numCustomers = numCustomers;
        this.numOrders = numOrders;
        this.capacity = capacity;
        this.durationSeconds = durationSeconds;
        this.webhookSecret = webhookSecret;
        this.centerLat = centerLat;
        this.centerLng = centerLng;
    }

    public static void main(String[] args) throws Exception {
        String baseUrl = "http://localhost:8080";
        int riders = 100;
        int restaurants = 10;
        int customers = 50;
        int orders = 200;
        int capacity = 2;
        int duration = 60;
        String webhookSecret = "whsec_aiopen_r2_test";
        double lat = 12.9716;
        double lng = 77.5946;

        for (int i = 0; i < args.length - 1; i++) {
            switch (args[i]) {
                case "--base-url" -> baseUrl = args[++i];
                case "--riders" -> riders = Integer.parseInt(args[++i]);
                case "--restaurants" -> restaurants = Integer.parseInt(args[++i]);
                case "--customers" -> customers = Integer.parseInt(args[++i]);
                case "--orders" -> orders = Integer.parseInt(args[++i]);
                case "--capacity" -> capacity = Integer.parseInt(args[++i]);
                case "--duration" -> duration = Integer.parseInt(args[++i]);
                case "--webhook-secret" -> webhookSecret = args[++i];
                case "--lat" -> lat = Double.parseDouble(args[++i]);
                case "--lng" -> lng = Double.parseDouble(args[++i]);
                default -> {
                }
            }
        }

        LoadSimulator sim = new LoadSimulator(
                baseUrl, riders, restaurants, customers, orders, capacity, duration, webhookSecret, lat, lng);
        sim.run();
    }

    public void run() throws Exception {
        System.out.printf("[sim] Provisioning %d riders, %d restaurants, %d customers...%n",
                numRiders, numRestaurants, numCustomers);

        String actorsPayload = """
                {
                  "riders": %d,
                  "restaurants": %d,
                  "customers": %d,
                  "rider_capacity": %d,
                  "near": { "lat": %s, "lng": %s }
                }
                """.formatted(numRiders, numRestaurants, numCustomers, capacity, centerLat, centerLng);

        HttpResponse<String> actorsResp = send("POST", "/api/eval/actors", actorsPayload, null, Map.of());
        if (actorsResp.statusCode() != 200) {
            throw new IllegalStateException("Failed to create eval actors (" + actorsResp.statusCode()
                    + "): " + actorsResp.body());
        }

        String actorsBody = actorsResp.body();
        List<Actor> riders = parseRiders(extractArray(actorsBody, "riders"));
        List<Actor> restaurants = parseSimpleActors(extractArray(actorsBody, "restaurants"));
        List<Actor> customers = parseSimpleActors(extractArray(actorsBody, "customers"));

        if (riders.isEmpty() || restaurants.isEmpty() || customers.isEmpty()) {
            throw new IllegalStateException("Unexpected eval/actors response: " + actorsBody);
        }

        System.out.printf("[sim] Starting %d moving rider threads...%n", riders.size());
        List<Thread> riderThreads = new ArrayList<>();
        for (Actor rider : riders) {
            riderActive.put(rider.id(), ConcurrentHashMap.newKeySet());
            Thread t = new Thread(() -> runRiderLoop(rider), "sim-rider-" + rider.id());
            t.setDaemon(true);
            t.start();
            riderThreads.add(t);
        }

        long spacingMs = Math.max(10L, (durationSeconds * 1000L) / Math.max(1, numOrders));
        long startMs = System.currentTimeMillis();
        System.out.printf("[sim] Submitting %d orders over ~%ds (spacing %dms)...%n",
                numOrders, durationSeconds, spacingMs);

        ExecutorService orderPool = Executors.newFixedThreadPool(16);
        List<Future<?>> futures = new ArrayList<>();
        for (int i = 1; i <= numOrders; i++) {
            final int idx = i;
            futures.add(orderPool.submit(() -> createAndReadyOrder(idx, customers, restaurants)));
            Thread.sleep(spacingMs);
        }
        for (Future<?> f : futures) {
            try {
                f.get(30, TimeUnit.SECONDS);
            } catch (Exception ignored) {
                errors.incrementAndGet();
            }
        }
        orderPool.shutdown();

        long deadline = System.currentTimeMillis() + 45_000L;
        while (System.currentTimeMillis() < deadline) {
            if (ordersDelivered.get() >= ordersReady.get()) {
                break;
            }
            Thread.sleep(500);
        }

        stop.set(true);
        double elapsedSec = (System.currentTimeMillis() - startMs) / 1000.0;

        double avgLatency = 0.0;
        double p95Latency = 0.0;
        synchronized (dispatchLatenciesSec) {
            if (!dispatchLatenciesSec.isEmpty()) {
                List<Double> sorted = new ArrayList<>(dispatchLatenciesSec);
                Collections.sort(sorted);
                avgLatency = sorted.stream().mapToDouble(Double::doubleValue).average().orElse(0.0);
                int p95Idx = Math.min(sorted.size() - 1, (int) (sorted.size() * 0.95));
                p95Latency = sorted.get(p95Idx);
            }
        }

        System.out.println("\n================ SIMULATION SUMMARY ================");
        System.out.printf("Elapsed time:          %.1fs%n", elapsedSec);
        System.out.printf("Location pings sent:   %d (errors: %d)%n", locationPings.get(), locationErrors.get());
        System.out.printf("Orders created:        %d / %d%n", ordersCreated.get(), numOrders);
        System.out.printf("Orders paid:           %d%n", ordersPaid.get());
        System.out.printf("Orders ready:          %d%n", ordersReady.get());
        System.out.printf("Offers accepted:       %d%n", offersAccepted.get());
        System.out.printf("Orders delivered:      %d%n", ordersDelivered.get());
        System.out.printf("Dispatch latency avg:  %.2fs  |  p95: %.2fs%n", avgLatency, p95Latency);
        System.out.printf("Double assignments:    %d%n", doubleAssignments.get());
        System.out.printf("Capacity violations:   %d%n", capacityViolations.get());
        System.out.printf("HTTP/workflow errors:  %d%n", errors.get());
        System.out.println("====================================================");

        if (doubleAssignments.get() > 0 || capacityViolations.get() > 0) {
            System.exit(1);
        }
    }

    private void runRiderLoop(Actor rider) {
        double lat = centerLat + ThreadLocalRandom.current().nextDouble(-0.008, 0.008);
        double lng = centerLng + ThreadLocalRandom.current().nextDouble(-0.008, 0.008);
        long nextPingMs = System.currentTimeMillis() + ThreadLocalRandom.current().nextLong(0, 1500);

        while (!stop.get()) {
            try {
                long now = System.currentTimeMillis();
                if (now >= nextPingMs) {
                    lat += ThreadLocalRandom.current().nextDouble(-0.0008, 0.0008);
                    lng += ThreadLocalRandom.current().nextDouble(-0.0008, 0.0008);
                    String locBody = "{\"lat\":" + lat + ",\"lng\":" + lng + "}";
                    HttpResponse<String> pingResp = send(
                            "POST", "/api/riders/" + rider.id() + "/location", locBody, rider.token(), Map.of());
                    if (pingResp.statusCode() == 200) {
                        locationPings.incrementAndGet();
                    } else {
                        locationErrors.incrementAndGet();
                    }
                    nextPingMs = now + 5000L;
                }

                HttpResponse<String> offersResp = send(
                        "GET", "/api/riders/" + rider.id() + "/offers", null, rider.token(), Map.of());
                if (offersResp.statusCode() == 200 && offersResp.body() != null) {
                    Matcher m = OFFER_PATTERN.matcher(offersResp.body());
                    while (m.find()) {
                        long offerId = Long.parseLong(m.group(1));
                        long orderId = Long.parseLong(m.group(2));

                        HttpResponse<String> acceptResp = send(
                                "POST", "/api/riders/" + rider.id() + "/offers/" + offerId + "/accept",
                                "{}", rider.token(), Map.of());
                        if (acceptResp.statusCode() == 200) {
                            offersAccepted.incrementAndGet();
                            Long prev = orderToRider.putIfAbsent(orderId, rider.id());
                            if (prev != null && !prev.equals(rider.id())) {
                                doubleAssignments.incrementAndGet();
                                System.err.printf("[ERROR] DOUBLE ASSIGNMENT order=%d riders=(%d, %d)%n",
                                        orderId, prev, rider.id());
                            }
                            Set<Long> active = riderActive.get(rider.id());
                            active.add(orderId);
                            if (active.size() > rider.capacity()) {
                                capacityViolations.incrementAndGet();
                                System.err.printf("[ERROR] CAPACITY VIOLATION rider=%d load=%d/%d%n",
                                        rider.id(), active.size(), rider.capacity());
                            }
                            Long readyAt = readyTimeMillis.get(orderId);
                            if (readyAt != null) {
                                dispatchLatenciesSec.add((System.currentTimeMillis() - readyAt) / 1000.0);
                            }

                            HttpResponse<String> pickupResp = send(
                                    "POST", "/api/orders/" + orderId + "/status",
                                    "{\"status\":\"PICKED_UP\"}", rider.token(), Map.of());
                            if (pickupResp.statusCode() == 200) {
                                HttpResponse<String> deliverResp = send(
                                        "POST", "/api/orders/" + orderId + "/status",
                                        "{\"status\":\"DELIVERED\"}", rider.token(), Map.of());
                                if (deliverResp.statusCode() == 200) {
                                    ordersDelivered.incrementAndGet();
                                    active.remove(orderId);
                                }
                            }
                        }
                    }
                }
                Thread.sleep(350);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                break;
            } catch (Exception ignored) {
                errors.incrementAndGet();
            }
        }
    }

    private void createAndReadyOrder(int idx, List<Actor> customers, List<Actor> restaurants) {
        try {
            Actor cust = customers.get(ThreadLocalRandom.current().nextInt(customers.size()));
            Actor rest = restaurants.get(ThreadLocalRandom.current().nextInt(restaurants.size()));
            double total = Math.round(ThreadLocalRandom.current().nextDouble(120.0, 650.0) * 100.0) / 100.0;
            double dropLat = centerLat + ThreadLocalRandom.current().nextDouble(-0.015, 0.015);
            double dropLng = centerLng + ThreadLocalRandom.current().nextDouble(-0.015, 0.015);
            String idem = "sim-" + UUID.randomUUID();

            String orderPayload = """
                    {"restaurantId":%d,"total":%.2f,"dropoffLat":%s,"dropoffLng":%s,"itemsSummary":"Sim Order #%d"}
                    """.formatted(rest.id(), total, dropLat, dropLng, idx).trim();

            HttpResponse<String> createResp = send(
                    "POST", "/api/orders", orderPayload, cust.token(), Map.of("Idempotency-Key", idem));
            if (createResp.statusCode() != 200 && createResp.statusCode() != 201) {
                errors.incrementAndGet();
                return;
            }
            Long orderId = extractLongId(createResp.body());
            if (orderId == null) {
                errors.incrementAndGet();
                return;
            }
            ordersCreated.incrementAndGet();

            String eventId = "evt_sim_" + orderId + "_" + UUID.randomUUID().toString().substring(0, 6);
            String webhookBody = """
                    {"id":"%s","type":"payment.succeeded","data":{"order_id":%d,"amount":%.2f}}
                    """.formatted(eventId, orderId, total).trim();
            long ts = Instant.now().getEpochSecond();
            String sig = "t=" + ts + ",v1=" + hmacSha256Hex(webhookSecret, ts + "." + webhookBody);

            HttpResponse<String> whResp = send(
                    "POST", "/api/payments/webhook", webhookBody, null, Map.of("X-Signature", sig));
            if (whResp.statusCode() != 200) {
                errors.incrementAndGet();
                return;
            }
            ordersPaid.incrementAndGet();

            HttpResponse<String> acceptResp = send(
                    "POST", "/api/orders/" + orderId + "/status",
                    "{\"status\":\"ACCEPTED\"}", rest.token(), Map.of());
            if (acceptResp.statusCode() != 200) {
                errors.incrementAndGet();
                return;
            }

            HttpResponse<String> readyResp = send(
                    "POST", "/api/orders/" + orderId + "/status",
                    "{\"status\":\"READY\"}", rest.token(), Map.of());
            if (readyResp.statusCode() == 200) {
                ordersReady.incrementAndGet();
                readyTimeMillis.put(orderId, System.currentTimeMillis());
            } else {
                errors.incrementAndGet();
            }
        } catch (Exception ex) {
            errors.incrementAndGet();
        }
    }

    private HttpResponse<String> send(String method, String path, String body, String token,
                                      Map<String, String> headers) throws Exception {
        HttpRequest.Builder b = HttpRequest.newBuilder()
                .uri(URI.create(baseUrl + path))
                .timeout(Duration.ofSeconds(15))
                .header("Accept", "application/json");
        if (token != null) {
            b.header("Authorization", "Bearer " + token);
        }
        headers.forEach(b::header);
        if (body != null) {
            b.header("Content-Type", "application/json");
            b.method(method, HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8));
        } else {
            b.method(method, HttpRequest.BodyPublishers.noBody());
        }
        return http.send(b.build(), HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
    }

    private static String hmacSha256Hex(String secret, String payload) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return HEX.formatHex(mac.doFinal(payload.getBytes(StandardCharsets.UTF_8)));
    }

    private static String extractArray(String json, String fieldName) {
        int keyIdx = json.indexOf("\"" + fieldName + "\"");
        if (keyIdx < 0) {
            return "";
        }
        int start = json.indexOf('[', keyIdx);
        int end = json.indexOf(']', start);
        return (start >= 0 && end > start) ? json.substring(start, end + 1) : "";
    }

    private static List<Actor> parseRiders(String arrayJson) {
        List<Actor> list = new ArrayList<>();
        Matcher m = RIDER_ACTOR_PATTERN.matcher(arrayJson);
        while (m.find()) {
            list.add(new Actor(Long.parseLong(m.group(1)), m.group(2), Integer.parseInt(m.group(3))));
        }
        return list;
    }

    private static List<Actor> parseSimpleActors(String arrayJson) {
        List<Actor> list = new ArrayList<>();
        Matcher m = SIMPLE_ACTOR_PATTERN.matcher(arrayJson);
        while (m.find()) {
            list.add(new Actor(Long.parseLong(m.group(1)), m.group(2), 0));
        }
        return list;
    }

    private static Long extractLongId(String json) {
        Matcher m = ID_PATTERN.matcher(json);
        return m.find() ? Long.parseLong(m.group(1)) : null;
    }

    private record Actor(long id, String token, int capacity) {
    }
}
