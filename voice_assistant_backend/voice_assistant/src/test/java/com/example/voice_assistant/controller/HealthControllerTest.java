package com.example.voice_assistant.controller;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class HealthControllerTest {

    @Test
    void healthReturnsUp() {
        HealthController controller = new HealthController();
        assertEquals(Map.of("status", "UP"), controller.health());
    }
}
