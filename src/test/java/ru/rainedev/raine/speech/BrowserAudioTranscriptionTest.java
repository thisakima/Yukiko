package ru.rainedev.raine.speech;

import static org.junit.jupiter.api.Assertions.*;

import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.config.Config;

class BrowserAudioTranscriptionTest {
    @Test
    void geminiReceivesBase64AudioInChat() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> body = new AtomicReference<>();
        server.createContext("/v1/chat/completions", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] reply = "{\"choices\":[{\"message\":{\"content\":\"a person speaks\"}}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            try (var out = exchange.getResponseBody()) { out.write(reply); }
        });
        server.start();
        try {
            var config = new Config.Hearing(true, "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "key", "google/gemini-3.8-flash", "ru");
            assertEquals("a person speaks", new SpeechToText(config).listen(new byte[]{1, 2, 3}, "browser.wav", "audio/wav").orElseThrow());
            var part = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body.get()).path("messages").get(0).path("content").get(1);
            assertEquals("input_audio", part.path("type").asText());
            assertEquals("AQID", part.path("input_audio").path("data").asText());
            assertEquals("wav", part.path("input_audio").path("format").asText());
        } finally { server.stop(0); }
    }

    @Test
    void qwenOmniReceivesShortAudioAnalysisRequestWithoutThinking() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> body = new AtomicReference<>();
        server.createContext("/v1/chat/completions", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            byte[] reply = "{\"choices\":[{\"message\":{\"content\":\"Музыка, спокойный голос, мягкая интонация\"}}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            try (var out = exchange.getResponseBody()) { out.write(reply); }
        });
        server.start();
        try {
            var config = new Config.Hearing(true, "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "key", "qwen3.8-omni-flash", "ru");
            var result = new SpeechToText(config).listenDetailed(new byte[]{1, 2, 3}, "browser.wav", "audio/wav").orElseThrow();
            assertTrue(result.audioUnderstanding());
            assertEquals("qwen3.8-omni-flash", result.model());
            var root = new com.fasterxml.jackson.databind.ObjectMapper().readTree(body.get());
            assertEquals("none", root.path("reasoning_effort").asText());
            assertEquals(512, root.path("max_tokens").asInt());
            assertEquals("input_audio", root.path("messages").get(0).path("content").get(1).path("type").asText());
            assertEquals("wav", root.path("messages").get(0).path("content").get(1).path("input_audio").path("format").asText());
        } finally { server.stop(0); }
    }
    @Test
    void sendsInMemoryWebmToTranscriptionEndpoint() throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        AtomicReference<String> body = new AtomicReference<>();
        server.createContext("/v1/audio/transcriptions", exchange -> {
            body.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
            byte[] reply = "{\"text\":\"hello from video\"}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, reply.length);
            try (var out = exchange.getResponseBody()) { out.write(reply); }
        });
        server.start();
        try {
            var config = new Config.Hearing(true, "http://127.0.0.1:" + server.getAddress().getPort() + "/v1", "key", "whisper-1", "en");
            var hearing = new SpeechToText(config);
            assertEquals("hello from video", hearing.listen(new byte[]{1, 2, 3}, "browser.webm", "audio/webm").orElseThrow());
            assertTrue(body.get().contains("filename=\"browser.webm\""));
            assertTrue(body.get().contains("Content-Type: audio/webm"));
            assertTrue(body.get().contains("whisper-1"));
        } finally {
            server.stop(0);
        }
    }
}
