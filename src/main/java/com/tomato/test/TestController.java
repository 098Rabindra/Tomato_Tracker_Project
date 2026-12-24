package com.tomato.test;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api/test")
public class TestController {

    @GetMapping("/profile")
    public Map<String, String> profile() {

        return Map.of(
                "message", "JWT authentication successful!",
                "access", "Protected API"
        );
    }
}