package ru.rainedev.raine.llm;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Map;
import java.util.Optional;
import javax.net.ssl.SSLSession;
import org.junit.jupiter.api.Test;
import ru.rainedev.raine.config.Config;

class EmbeddingValidationTest {
    private record Reply(String body, HttpRequest request) implements HttpResponse<String> {
        @Override public int statusCode() { return 200; }
        @Override public Optional<HttpResponse<String>> previousResponse() { return Optional.empty(); }
        @Override public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (a, b) -> true); }
        @Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
        @Override public URI uri() { return request.uri(); }
        @Override public HttpClient.Version version() { return HttpClient.Version.HTTP_1_1; }
    }

    private OpenAiCompatibleClient client(String body) {
        return new OpenAiCompatibleClient(new Config.Llm("http://example.invalid", "test", "", 0),
                new Config.Embedding("http://example.invalid", "", "test"),
                request -> new Reply(body, request), ignored -> {});
    }

    @Test void rejectsMalformedVectorsInsteadOfSavingThemAsMemory() {
        for (String vector : new String[] {"[]", "[1, null]", "[\"bad\"]", "[1e999]"}) {
            assertThrows(IllegalStateException.class,
                    () -> client("{\"data\":[{\"embedding\":" + vector + "}]}").embedding("text"), vector);
        }
        assertArrayEquals(new double[] {1, 0.5},
                client("{\"data\":[{\"embedding\":[1,0.5]}]}").embedding("text"));
    }
}
