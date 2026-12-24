package com.tomato.rider;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class RiderScheduler {

    private final RiderService riderService;

    public RiderScheduler(RiderService riderService) {
        this.riderService = riderService;
    }

    // Runs every 10 seconds to mark silent (>60s) riders offline
    @Scheduled(fixedRate = 10000)
    public void checkOfflineRiders() {
        riderService.markOfflineRiders();
    }
}
