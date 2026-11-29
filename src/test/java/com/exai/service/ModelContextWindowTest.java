package com.exai.service;

import com.exai.utils.HttpJsonClient.HttpStatusException;
import com.google.gson.JsonObject;
import com.sun.net.httpserver.HttpServer;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.Assert.*;

public class ModelContextWindowTest {
    private HttpServer server;

    @Before
    public void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.start();
    }

    @After
    public void tearDown() {
        server.stop(0);
    }

    @Test
    public void looksUpExactModelWithSavedCredential() throws IOException {
        AtomicReference<String> request = new AtomicReference<>();
        byte[] body = ("{\"data\":[{\"id\":\"vendor/model-old\",\"context_length\":4096},"
                + "{\"id\":\"vendor/model\",\"context_length\":131072,\"max_input_tokens\":\"122880\","
                + "\"top_provider\":{\"context_length\":65536,\"max_completion_tokens\":8192}}]}")
                .getBytes(StandardCharsets.UTF_8);
        server.createContext("/v1/models", exchange -> {
            try {
                request.set(exchange.getRequestMethod() + " " + exchange.getRequestHeaders().getFirst("Authorization"));
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } finally {
                exchange.close();
            }
        });

        JsonObject result = lookup("vendor/model");

        assertEquals("GET Bearer test-key", request.get());
        assertEquals("vendor/model", result.get("model").getAsString());
        assertEquals("provider", result.get("source").getAsString());
        assertEquals(131072, result.get("contextWindowTokens").getAsInt());
        assertEquals(122880, result.get("maxInputTokens").getAsInt());
        assertEquals(8192, result.get("maxOutputTokens").getAsInt());
    }

    @Test
    public void doesNotInventWindowFromInvalidOrUnrelatedFields() throws IOException {
        respond(200, "{\"data\":[{\"id\":\"qwen-plus\",\"context_length\":1.2,"
                + "\"context_window\":-1,\"max_model_len\":\"9999999999\",\"max_tokens\":32768}]}");

        JsonObject result = lookup("qwen-plus");

        assertEquals("unreported", result.get("source").getAsString());
        assertFalse(result.has("contextWindowTokens"));
        assertFalse(result.has("maxOutputTokens"));
    }

    @Test
    public void readsNestedWindowWhenCatalogOnlyProvidesTopProviderValue() throws IOException {
        respond(200, "{\"data\":[{\"id\":\"vendor/model\",\"top_provider\":{\"context_length\":32768}}]}");

        assertEquals(32768, lookup("vendor/model").get("contextWindowTokens").getAsInt());
    }

    @Test
    public void supportsProvidersWithoutAModelCatalog() throws IOException {
        respond(404, "");

        assertEquals("unreported", lookup("vendor/model").get("source").getAsString());
    }

    @Test
    public void usesCachedWindowForBudgetAndKeepsFallbackForOtherModels() throws IOException {
        respond(200, "{\"data\":[{\"id\":\"small\",\"context_length\":4096},{\"id\":\"unknown\"}]}");
        LLMService small = service("small");
        LLMService unknown = service("unknown");
        assertEquals(100_000, small.contextBudgetChars());
        small.lookupContextWindow();
        unknown.lookupContextWindow();
        server.removeContext("/v1/models");

        assertEquals(3276, small.contextBudgetChars());
        assertEquals(100_000, unknown.contextBudgetChars());
        assertEquals(100_000, service("small").contextBudgetChars());
    }

    @Test
    public void preservesUpstreamAuthFailuresAsSafeStatuses() {
        respond(401, "provider diagnostic body");

        HttpStatusException error = assertThrows(HttpStatusException.class, () -> lookup("vendor/model"));

        assertEquals(401, error.getStatus());
        assertEquals("HTTP 401", error.getMessage());
    }

    @Test
    public void doesNotFollowProviderRedirect() {
        AtomicBoolean followed = new AtomicBoolean();
        server.createContext("/v1/models", exchange -> {
            try {
                exchange.getResponseHeaders().set("Location", "/redirect");
                exchange.sendResponseHeaders(302, -1);
            } finally {
                exchange.close();
            }
        });
        server.createContext("/redirect", exchange -> {
            followed.set(true);
            exchange.close();
        });

        assertEquals(302, assertThrows(HttpStatusException.class, () -> lookup("vendor/model")).getStatus());
        assertFalse(followed.get());
    }

    private JsonObject lookup(String model) throws IOException {
        return service(model).lookupContextWindow();
    }

    private LLMService service(String model) {
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/";
        return new LLMService("test-key", baseUrl, model, 0);
    }

    private void respond(int status, String response) {
        byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
        server.createContext("/v1/models", exchange -> {
            try {
                exchange.sendResponseHeaders(status, bytes.length);
                exchange.getResponseBody().write(bytes);
            } finally {
                exchange.close();
            }
        });
    }
}
