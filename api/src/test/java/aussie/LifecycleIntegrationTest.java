package aussie;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import jakarta.inject.Inject;

import com.github.tomakehurst.wiremock.WireMockServer;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import aussie.core.model.common.CorsConfig;
import aussie.core.model.common.ValidationResult;
import aussie.core.model.lifecycle.LifecycleConfig;
import aussie.core.model.routing.EndpointConfig;
import aussie.core.model.routing.EndpointVisibility;
import aussie.core.model.service.ServiceRegistration;
import aussie.core.service.routing.ServiceRegistrationValidator;
import aussie.core.service.routing.ServiceRegistry;

@QuarkusTest
@DisplayName("Gateway Integration Tests")
class LifecycleIntegrationTest {

    @BeforeAll
    static void allowLoopbackTestBackends() {
        var validator = mock(ServiceRegistrationValidator.class);
        when(validator.validate(any())).thenReturn(ValidationResult.valid());
        QuarkusMock.installMockForType(validator, ServiceRegistrationValidator.class);
    }

    @Inject
    ServiceRegistry serviceRegistry;

    private WireMockServer backendServer;

    @BeforeEach
    void setUp() {
        backendServer = new WireMockServer(WireMockConfiguration.options().dynamicPort());
        backendServer.start();
    }

    @AfterEach
    void tearDown() {
        if (backendServer != null) {
            backendServer.stop();
        }
        // Clear all registered services
        serviceRegistry
                .getAllServices()
                .await()
                .atMost(Duration.ofSeconds(5))
                .forEach(s -> serviceRegistry.unregister(s.serviceId()).await().atMost(Duration.ofSeconds(5)));
    }

    @Test
    void lifecycleHeadersPreserveLinks() {
        backendServer.stubFor(get(urlEqualTo("/api/lifecycle"))
                .willReturn(aResponse()
                        .withStatus(200)
                        .withBody("ok")
                        .withHeader("Deprecation", "@1")
                        .withHeader("Link", "<https://example.com/next>; rel=\"next\"")));
        final var lifecycle =
                new LifecycleConfig("2098-01-01T00:00:00Z", "2099-07-01T00:00:00Z", "https://example.com/migrate");
        register("lifecycle", lifecycle, EndpointConfig.publicEndpoint("/api/lifecycle", Set.of("GET")));
        for (final var path : List.of("/gateway/api/lifecycle", "/lifecycle/api/lifecycle")) {
            final var response = given().get(path);
            assertEquals(200, response.statusCode());
            assertEquals(lifecycle.headers().get("Deprecation"), response.header("Deprecation"));
            assertEquals(lifecycle.headers().get("Sunset"), response.header("Sunset"));
            assertTrue(response.headers().getValues("Link").toString().contains("rel=\"next\""));
            assertTrue(response.headers().getValues("Link").toString().contains("deprecation sunset"));
        }
    }

    @Test
    void sunsetRejectsHttpAndWebSocketWithoutContactingBackend() {
        register(
                "retired",
                new LifecycleConfig(null, "2000-01-01T00:00:00Z", null),
                EndpointConfig.publicEndpoint("/api/retired", Set.of("GET", "HEAD", "OPTIONS")),
                EndpointConfig.publicWebSocket("/api/retired-ws", false));
        for (final var path : List.of("/gateway/api/retired", "/retired/api/retired", "/retired/undeclared")) {
            for (final var method : List.of("GET", "HEAD", "OPTIONS")) {
                final var response = given().request(method, path);
                assertEquals(410, response.statusCode(), method + " " + path);
                assertEquals("Sat, 01 Jan 2000 00:00:00 GMT", response.header("Sunset"));
            }
        }
        final var upgrade = given().header("Connection", "Upgrade")
                .header("Upgrade", "websocket")
                .header("Sec-WebSocket-Version", "13")
                .header("Sec-WebSocket-Key", "dGhlIHNhbXBsZSBub25jZQ==")
                .get("/retired/api/retired-ws");
        assertEquals(410, upgrade.statusCode());
        assertEquals(0, backendServer.getAllServeEvents().size());
    }

    @Test
    void sunsetResponsesUseServiceCorsPolicyIncludingPreflight() {
        final var lifecycle =
                new LifecycleConfig("1999-01-01T00:00:00Z", "2000-01-01T00:00:00Z", "https://example.com/migrate");
        final var origin = "https://retired.example.com";
        final var exposed = Set.of("Deprecation", "Sunset", "Link");
        serviceRegistry
                .register(ServiceRegistration.builder("retired-cors")
                        .baseUrl("http://localhost:" + backendServer.port())
                        .defaultAuthRequired(false)
                        .defaultVisibility(EndpointVisibility.PUBLIC)
                        .corsConfig(new CorsConfig(
                                List.of(origin),
                                Set.of("GET", "HEAD", "OPTIONS"),
                                Set.of("Content-Type"),
                                exposed,
                                true,
                                Optional.of(3600L)))
                        .lifecycle(lifecycle)
                        .endpoints(List.of(
                                EndpointConfig.publicEndpoint("/api/retired-cors", Set.of("GET", "HEAD", "OPTIONS"))))
                        .build())
                .await()
                .atMost(Duration.ofSeconds(5));
        for (final var path : List.of("/gateway/api/retired-cors", "/retired-cors/api/retired-cors")) {
            for (final var method : List.of("GET", "HEAD", "OPTIONS")) {
                final var response = given().header("Origin", origin)
                        .header("Access-Control-Request-Method", "GET")
                        .request(method, path);
                assertEquals(410, response.statusCode(), method + " " + path);
                assertEquals(origin, response.header("Access-Control-Allow-Origin"));
                assertEquals("true", response.header("Access-Control-Allow-Credentials"));
                assertTrue(response.header("Vary").contains("Origin"));
                assertEquals(
                        exposed,
                        Set.of(response.header("Access-Control-Expose-Headers").split(",\\s*")));
                lifecycle.headers().forEach((name, value) -> assertEquals(value, response.header(name)));
                if (!method.equals("HEAD")) {
                    assertEquals(410, response.jsonPath().getInt("status"));
                }
            }
            // The service policy also excludes origins allowed by the global policy.
            for (final var originDenied : List.of("https://untrusted.example.com", "https://example.com")) {
                final var response = given().header("Origin", originDenied).get(path);
                assertEquals(410, response.statusCode());
                assertNull(response.header("Access-Control-Allow-Origin"));
                assertNull(response.header("Access-Control-Allow-Credentials"));
                assertNull(response.header("Access-Control-Expose-Headers"));
            }
        }
        assertEquals(0, backendServer.getAllServeEvents().size());
    }

    @Test
    void sunsetResponsesFallBackToGlobalCorsPolicy() {
        register(
                "global-cors",
                new LifecycleConfig(null, "2000-01-01T00:00:00Z", null),
                EndpointConfig.publicEndpoint("/api/global-cors", Set.of("GET", "OPTIONS")));
        for (final var method : List.of("GET", "OPTIONS")) {
            final var response = given().header("Origin", "https://example.com")
                    .header("Access-Control-Request-Method", "GET")
                    .request(method, "/global-cors/api/global-cors");
            assertEquals(410, response.statusCode());
            assertEquals("https://example.com", response.header("Access-Control-Allow-Origin"));
            assertEquals("true", response.header("Access-Control-Allow-Credentials"));
        }
        assertEquals(0, backendServer.getAllServeEvents().size());
    }

    @Test
    void endpointCanRetireBeforeService() {
        final var endpoint = new EndpointConfig(
                "/api/early",
                Set.of("GET"),
                EndpointVisibility.PUBLIC,
                Optional.empty(),
                false,
                null,
                null,
                null,
                null,
                null,
                Optional.of(new LifecycleConfig(null, "2000-01-01T00:00:00Z", null)));
        register("early", new LifecycleConfig(null, "2099-01-01T00:00:00Z", null), endpoint);
        assertEquals(410, given().get("/gateway/api/early").statusCode());
        assertEquals(410, given().get("/early/api/early").statusCode());
        assertEquals(0, backendServer.getAllServeEvents().size());
    }

    private void register(String id, LifecycleConfig lifecycle, EndpointConfig... endpoints) {
        serviceRegistry
                .register(ServiceRegistration.builder(id)
                        .baseUrl("http://localhost:" + backendServer.port())
                        .defaultAuthRequired(false)
                        .defaultVisibility(EndpointVisibility.PUBLIC)
                        .lifecycle(lifecycle)
                        .endpoints(List.of(endpoints))
                        .build())
                .await()
                .atMost(Duration.ofSeconds(5));
    }
}
