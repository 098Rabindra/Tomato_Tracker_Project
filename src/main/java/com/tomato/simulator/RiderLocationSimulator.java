
package com.tomato.simulator;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

public class RiderLocationSimulator {

    private static final String BASE_URL =
            "http://localhost:8080/api/riders/";

    private static final double LATITUDE = 12.9716;
    private static final double LONGITUDE = 77.5946;

    public static void main(String[] args) throws Exception {

        // Read rider JWT
        String token = System.getenv("RIDER_JWT");

        // Read rider ID
        String riderId = System.getenv("RIDER_ID");

        if (token == null || token.isBlank()) {
            System.out.println("RIDER_JWT environment variable is missing.");
            return;
        }

        if (riderId == null || riderId.isBlank()) {
            System.out.println("RIDER_ID environment variable is missing.");
            return;
        }

        String locationUrl = BASE_URL + riderId + "/location";

        HttpClient client = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(10))
                .build();

        System.out.println("Rider location simulator started.");
        System.out.println("Rider ID: " + riderId);
        System.out.println("Updating location every 5 seconds.");
        System.out.println("Press Ctrl + C to stop.");

        while (true) {

            String json = """
                    {
                        "latitude": %s,
                        "longitude": %s
                    }
                    """.formatted(LATITUDE, LONGITUDE);

            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(locationUrl))
                    .header("Content-Type", "application/json")
                    .header("Authorization", "Bearer " + token)
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();

            try {
                HttpResponse<String> response = client.send(
                        request,
                        HttpResponse.BodyHandlers.ofString()
                );

                System.out.println(
                        "Rider " + riderId
                                + " location update status: "
                                + response.statusCode()
                );

                System.out.println(response.body());

            } catch (Exception e) {
                System.out.println(
                        "Location update failed: " + e.getMessage()
                );
            }

            Thread.sleep(5000);
        }
    }
}
