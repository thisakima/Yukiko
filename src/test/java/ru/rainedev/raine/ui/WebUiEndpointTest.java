package ru.rainedev.raine.ui;

import static org.junit.jupiter.api.Assertions.*;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class WebUiEndpointTest {

    private static int freePort() throws IOException {
        try (java.net.ServerSocket socket = new java.net.ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    @Test
    void allApiEndpointsReturnValidJson(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("raine.log");
        Files.writeString(log, "2026-11-14 14:00:00 INFO  r.r.RaineApp - старт\n");
        Path gallery = dir.resolve("gallery");
        Files.createDirectories(gallery);
        
        try (WebUi ui = WebUi.start(freePort(), log, gallery)) {
            HttpClient c = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
            String base = "http://127.0.0.1:" + ui.port();
            
            // Test all panel API endpoints
            String[] endpoints = {"/api/mood", "/api/schedule", "/api/thoughts", 
                                  "/api/interests", "/api/stats", "/api/relationships",
                                  "/api/queue", "/api/working-memory", "/api/diary"};
            
            for (String ep : endpoints) {
                String body = c.send(HttpRequest.newBuilder(URI.create(base + ep)).build(),
                        HttpResponse.BodyHandlers.ofString()).body();
                assertTrue(body.startsWith("{") || body.startsWith("["), 
                    ep + " should return JSON object/array, got: " + body.substring(0, Math.min(200, body.length())));
            }
        }
    }
    
    @Test
    void moodEndpointHasExpectedFields(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("raine.log");
        Files.writeString(log, "");
        Path gallery = dir.resolve("gallery");
        Files.createDirectories(gallery);
        
        try (WebUi ui = WebUi.start(freePort(), log, gallery)) {
            HttpClient c = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
            String base = "http://127.0.0.1:" + ui.port();
            
            String body = c.send(HttpRequest.newBuilder(URI.create(base + "/api/mood")).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
            
            assertTrue(body.contains("energy"), "mood should have energy: " + body);
            assertTrue(body.contains("\"energy\":null"), "unknown energy must not be invented: " + body);
            assertTrue(body.contains("activity"), "mood should have activity: " + body);
        }
    }
    
    @Test
    void scheduleEndpointHasExpectedFields(@TempDir Path dir) throws Exception {
        Path log = dir.resolve("raine.log");
        Files.writeString(log, "");
        Path gallery = dir.resolve("gallery");
        Files.createDirectories(gallery);
        
        try (WebUi ui = WebUi.start(freePort(), log, gallery)) {
            HttpClient c = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(2)).build();
            String base = "http://127.0.0.1:" + ui.port();
            
            String body = c.send(HttpRequest.newBuilder(URI.create(base + "/api/schedule")).build(),
                    HttpResponse.BodyHandlers.ofString()).body();
            
            assertTrue(body.contains("schedule"), "schedule should have schedule: " + body);
            assertFalse(body.contains("moodLine"), "no synthetic mood history: " + body);
        }
    }

    @Test
    void reportedSceneOverridesWeekdayRoutineAndLogsPreserveStackTraces(@TempDir Path dir) throws Exception {
        var now = java.time.Instant.parse("2026-11-24T10:20:00Z");
        var clock = java.time.Clock.fixed(now, java.time.ZoneOffset.UTC);
        var around = new ru.rainedev.raine.core.Surroundings(true, 0, 0);
        around.reportScene("библиотека", "читает", now, Duration.ofMinutes(30));
        Path log = dir.resolve("raine.log");
        Files.writeString(log, "2026-11-24 10:18:00 INFO Worker - started\n"
                + "2026-11-24 10:19:00 ERROR Worker - task failed\n\tat Worker.run(Worker.java:42)\n");
        try (WebUi ui = WebUi.localPreview(log, dir, clock).surroundings(around)) {
            HttpClient client = HttpClient.newHttpClient();
            var state = get(client, ui, "/api/mood");
            assertEquals("библиотека", state.path("location").asText());
            assertEquals("читает", state.path("activity").asText());
            var slots = get(client, ui, "/api/schedule").path("schedule");
            var current = slots.valueStream().filter(s -> s.path("current").asBoolean()).findFirst().orElseThrow();
            assertEquals(540, current.path("startMinute").asInt());
            assertEquals(930, current.path("endMinute").asInt());
            var events = get(client, ui, "/api/logs").path("events");
            assertEquals("ERROR", events.get(0).path("level").asText());
            assertTrue(events.get(0).path("message").asText().contains("Worker.java:42"));
            assertFalse(get(client, ui, "/api/stats").has("tokens"));
        }
    }

    private static com.fasterxml.jackson.databind.JsonNode get(HttpClient client, WebUi ui, String path) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + ui.port() + path)).build();
        var response = client.send(request, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        return new com.fasterxml.jackson.databind.ObjectMapper().readTree(response.body());
    }
}
