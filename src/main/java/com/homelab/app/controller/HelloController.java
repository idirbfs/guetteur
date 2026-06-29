package com.homelab.app.controller;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@RestController
@RequestMapping("/api")
public class HelloController {

    @GetMapping("/hello")
    public Map<String, String> hello() {
        return Map.of(
            "message", "Hello from APP0000!",
            "service", "APP0000",
            "status", "running"
        );
    }

    @GetMapping("/health/custom")
    public Map<String, String> health() {
        return Map.of("status", "UP", "service", "APP0000");
    }
}
