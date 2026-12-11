package aussie;

import static com.github.tomakehurst.wiremock.client.WireMock.aResponse;
import static com.github.tomakehurst.wiremock.client.WireMock.containing;
import static com.github.tomakehurst.wiremock.client.WireMock.delete;
import static com.github.tomakehurst.wiremock.client.WireMock.deleteRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.get;
import static com.github.tomakehurst.wiremock.client.WireMock.getRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.options;
import static com.github.tomakehurst.wiremock.client.WireMock.post;
import static com.github.tomakehurst.wiremock.client.WireMock.postRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.put;
import static com.github.tomakehurst.wiremock.client.WireMock.putRequestedFor;
import static com.github.tomakehurst.wiremock.client.WireMock.urlEqualTo;
import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.is;
import static org.junit.jupiter.api.Assertions.assertEquals;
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
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.core.WireMockConfiguration;
import io.quarkus.test.junit.QuarkusMock;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.http.ContentType;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

import aussie.core.model.auth.ServiceAccessConfig;
import aussie.core.model.common.ValidationResult;
import aussie.core.model.routing.EndpointConfig;
import aussie.core.model.routing.EndpointVisibility;
import aussie.core.model.service.ServiceRegistration;
import aussie.core.model.timeout.ServiceTimeoutConfig;
import aussie.core.service.routing.ServiceRegistrationValidator;
import aussie.core.service.routing.ServiceRegistry;

@QuarkusTest
@DisplayName("Pass-Through Integration Tests")
class PassThroughIntegrationTest {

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
        backendServer =
                new WireMockServer(WireMockConfiguration.options().dynamicPort().gzipDisabled(true));
        backendServer.start();
    }

    @AfterEach
    void tearDown() {
        if (backendServer != null) {
            backendServer.stop();
        }
        serviceRegistry
                .getAllServices()
                .await()
                .atMost(java.time.Duration.ofSeconds(5))
                .forEach(
                        s -> serviceRegistry.unregister(s.serviceId()).await().atMost(java.time.Duration.ofSeconds(5)));
    }

    @Nested
    @DisplayName("Basic Pass-Through Functionality")
    class BasicPassThroughTests {

        @Test
        @DisplayName("Should pass through GET request to registered service")
        void shouldPassThroughGetRequest() {
            backendServer.stubFor(get(urlEqualTo("/api/health"))
                    .willReturn(aResponse()
                            .withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withBody("{\"status\": \"healthy\"}")));

            registerService("my-service");

            given().when()
                    .get("/my-service/api/health")
                    .then()
                    .statusCode(200)
                    .contentType(ContentType.JSON)
                    .body("status", is("healthy"));

            backendServer.verify(getRequestedFor(urlEqualTo("/api/health")));
        }

        @Test
        @DisplayName("Should pass through POST request with body")
        void shouldPassThroughPostRequest() {
            backendServer.stubFor(post(urlEqualTo("/api/users"))
                    .willReturn(aResponse()
                            .withStatus(201)
                            .withHeader("Content-Type", "application/json")
                            .withBody("{\"id\": 1, \"name\": \"alice\"}")));

            registerService("user-service");

            given().contentType(ContentType.JSON)
                    .body("{\"name\": \"alice\"}")
                    .when()
                    .post("/user-service/api/users")
                    .then()
                    .statusCode(201)
                    .body("id", is(1))
                    .body("name", is("alice"));

            backendServer.verify(postRequestedFor(urlEqualTo("/api/users")).withRequestBody(containing("alice")));
        }

        @Test
        @DisplayName("Should pass through PUT request")
        void shouldPassThroughPutRequest() {
            backendServer.stubFor(put(urlEqualTo("/api/users/1"))
                    .willReturn(aResponse().withStatus(200).withBody("{\"id\": 1, \"name\": \"bob\"}")));

            registerService("user-service");

            given().contentType(ContentType.JSON)
                    .body("{\"name\": \"bob\"}")
                    .when()
                    .put("/user-service/api/users/1")
                    .then()
                    .statusCode(200);

            backendServer.verify(putRequestedFor(urlEqualTo("/api/users/1")));
        }

        @Test
        @DisplayName("Should pass through DELETE request")
        void shouldPassThroughDeleteRequest() {
            backendServer.stubFor(
                    delete(urlEqualTo("/api/users/1")).willReturn(aResponse().withStatus(204)));

            registerService("user-service");

            given().when().delete("/user-service/api/users/1").then().statusCode(204);

            backendServer.verify(deleteRequestedFor(urlEqualTo("/api/users/1")));
        }

        @Test
        @DisplayName("Should pass through deeply nested paths")
        void shouldPassThroughDeeplyNestedPaths() {
            backendServer.stubFor(get(urlEqualTo("/api/v1/users/123/posts/456/comments"))
                    .willReturn(aResponse()
                            .withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withBody("{\"comments\": []}")));

            registerService("blog-service");

            given().when()
                    .get("/blog-service/api/v1/users/123/posts/456/comments")
                    .then()
                    .statusCode(200)
                    .contentType(ContentType.JSON)
                    .body("comments", is(java.util.Collections.emptyList()));

            backendServer.verify(getRequestedFor(urlEqualTo("/api/v1/users/123/posts/456/comments")));
        }

        @Test
        @DisplayName("Should forward custom headers to backend")
        void shouldForwardCustomHeaders() {
            backendServer.stubFor(get(urlEqualTo("/api/data"))
                    .willReturn(aResponse().withStatus(200).withBody("OK")));

            registerService("data-service");

            // Note: Authorization headers are consumed by auth mechanism,
            // so we test with other custom headers
            given().header("X-Custom-Header", "custom-value")
                    .header("X-Request-Id", "req-12345")
                    .when()
                    .get("/data-service/api/data")
                    .then()
                    .statusCode(200);

            backendServer.verify(getRequestedFor(urlEqualTo("/api/data"))
                    .withHeader("X-Custom-Header", WireMock.equalTo("custom-value"))
                    .withHeader("X-Request-Id", WireMock.equalTo("req-12345")));
        }

        @Test
        @DisplayName("Should include RFC 7239 Forwarded header")
        void shouldIncludeForwardedHeader() {
            backendServer.stubFor(get(urlEqualTo("/api/check"))
                    .willReturn(aResponse().withStatus(200).withBody("OK")));

            registerService("check-service");

            given().when().get("/check-service/api/check").then().statusCode(200);

            backendServer.verify(
                    getRequestedFor(urlEqualTo("/api/check")).withHeader("Forwarded", containing("proto=")));
        }

        @Test
        @DisplayName("Should return response headers from backend")
        void shouldReturnResponseHeaders() {
            backendServer.stubFor(get(urlEqualTo("/api/headers"))
                    .willReturn(aResponse()
                            .withStatus(200)
                            .withHeader("X-Backend-Header", "backend-value")
                            .withHeader("X-Request-Id", "req-123")
                            .withBody("OK")));

            registerService("header-service");

            given().when()
                    .get("/header-service/api/headers")
                    .then()
                    .statusCode(200)
                    .header("X-Backend-Header", "backend-value")
                    .header("X-Request-Id", "req-123");
        }
    }

    @Nested
    @DisplayName("Service Not Found")
    class ServiceNotFoundTests {

        @Test
        @DisplayName("Should return 404 for unregistered service")
        void shouldReturn404ForUnregisteredService() {
            given().when()
                    .get("/nonexistent-service/api/health")
                    .then()
                    .statusCode(404)
                    .contentType("application/problem+json")
                    .body("title", containsString("Service Not Found"))
                    .body("detail", containsString("is not registered"));
        }

        @Test
        @DisplayName("Should not conflict with admin path")
        void shouldNotConflictWithAdminPath() {
            given().when().get("/admin/services").then().statusCode(200);
        }

        @Test
        @DisplayName("Should not conflict with gateway path")
        void shouldNotConflictWithGatewayPath() {
            given().when()
                    .get("/gateway/some/path")
                    .then()
                    .statusCode(404)
                    .contentType("application/problem+json")
                    .body("title", containsString("Not Found"));
        }
    }

    @Nested
    @DisplayName("Backend Errors")
    class BackendErrorTests {

        @Test
        @DisplayName("Should forward 500 error from backend")
        void shouldForward500Error() {
            backendServer.stubFor(get(urlEqualTo("/api/error"))
                    .willReturn(aResponse().withStatus(500).withBody("Internal Server Error")));

            registerService("error-service");

            given().when().get("/error-service/api/error").then().statusCode(500);
        }

        @Test
        @DisplayName("Should forward 404 from backend")
        void shouldForward404FromBackend() {
            backendServer.stubFor(get(urlEqualTo("/api/missing"))
                    .willReturn(aResponse().withStatus(404).withBody("Not Found")));

            registerService("missing-service");

            given().when().get("/missing-service/api/missing").then().statusCode(404);
        }

        @Test
        @DisplayName("Should return 502 when backend is unreachable")
        void shouldReturn502WhenBackendUnreachable() {
            var service = ServiceRegistration.builder("unreachable-service")
                    .displayName("Unreachable Service")
                    .baseUrl("http://localhost:59999")
                    .defaultVisibility(EndpointVisibility.PUBLIC)
                    .defaultAuthRequired(false)
                    .endpoints(List.of())
                    .build();
            serviceRegistry.register(service).await().atMost(java.time.Duration.ofSeconds(5));

            given().when()
                    .get("/unreachable-service/api/health")
                    .then()
                    .statusCode(502)
                    .contentType("application/problem+json")
                    .body("title", containsString("Bad Gateway"));
        }

        @Test
        @DisplayName("Should return 504 when the backend exceeds its request timeout")
        void shouldReturn504WhenBackendTimesOut() {
            backendServer.stubFor(get(urlEqualTo("/api/slow"))
                    .willReturn(aResponse().withStatus(200).withFixedDelay(200).withBody("late")));
            var service = ServiceRegistration.builder("slow-service")
                    .displayName("Slow Service")
                    .baseUrl("http://localhost:" + backendServer.port())
                    .defaultVisibility(EndpointVisibility.PUBLIC)
                    .defaultAuthRequired(false)
                    .endpoints(List.of())
                    .timeoutConfig(ServiceTimeoutConfig.of(Duration.ofMillis(50)))
                    .build();
            serviceRegistry.register(service).await().atMost(Duration.ofSeconds(5));

            given().when()
                    .get("/slow-service/api/slow")
                    .then()
                    .statusCode(504)
                    .contentType("application/problem+json")
                    .body("title", containsString("Gateway Timeout"));
        }

        @Test
        @DisplayName("Should reject a known oversized backend response before streaming it")
        void shouldRejectKnownOversizedBackendResponse() {
            backendServer.stubFor(get(urlEqualTo("/api/large"))
                    .willReturn(aResponse()
                            .withStatus(200)
                            .withHeader("Content-Length", "1048577")
                            .withBody("x".repeat(1_048_577))));
            registerService("large-service");

            given().when()
                    .get("/large-service/api/large")
                    .then()
                    .statusCode(413)
                    .contentType("application/problem+json")
                    .body("title", containsString("Payload Too Large"));
        }
    }

    @Nested
    @DisplayName("Access Control for Pass-Through")
    class AccessControlTests {

        @Test
        @DisplayName("Should allow pass-through for service without access config")
        void shouldAllowPassThroughWithoutAccessConfig() {
            backendServer.stubFor(get(urlEqualTo("/api/data"))
                    .willReturn(aResponse().withStatus(200).withBody("public data")));

            registerService("public-service");

            given().header("X-Forwarded-For", "203.0.113.50")
                    .when()
                    .get("/public-service/api/data")
                    .then()
                    .statusCode(200)
                    .body(containsString("public data"));
        }

        @Test
        @DisplayName("Should deny pass-through for service with access config from unauthorized IP")
        void shouldDenyPassThroughWithAccessConfigFromUnauthorizedIp() {
            backendServer.stubFor(get(urlEqualTo("/api/secret"))
                    .willReturn(aResponse().withStatus(200).withBody("secret data")));

            var accessConfig =
                    new ServiceAccessConfig(Optional.of(List.of("10.10.0.0/16")), Optional.empty(), Optional.empty());

            var service = ServiceRegistration.builder("restricted-service")
                    .displayName("Restricted Service")
                    .baseUrl("http://localhost:" + backendServer.port())
                    .defaultAuthRequired(false)
                    .endpoints(List.of())
                    .accessConfig(accessConfig)
                    .build();
            serviceRegistry.register(service).await().atMost(java.time.Duration.ofSeconds(5));

            given().header("X-Forwarded-For", "203.0.113.50")
                    .when()
                    .get("/restricted-service/api/secret")
                    .then()
                    .statusCode(404)
                    .body(containsString("Not found"));
        }

        @Test
        @DisplayName("Should allow pass-through for service with access config from authorized IP")
        void shouldAllowPassThroughWithAccessConfigFromAuthorizedIp() {
            backendServer.stubFor(get(urlEqualTo("/api/secret"))
                    .willReturn(aResponse().withStatus(200).withBody("secret data")));

            var accessConfig =
                    new ServiceAccessConfig(Optional.of(List.of("10.10.0.0/16")), Optional.empty(), Optional.empty());

            var service = ServiceRegistration.builder("restricted-service")
                    .displayName("Restricted Service")
                    .baseUrl("http://localhost:" + backendServer.port())
                    .defaultAuthRequired(false)
                    .endpoints(List.of())
                    .accessConfig(accessConfig)
                    .build();
            serviceRegistry.register(service).await().atMost(java.time.Duration.ofSeconds(5));

            given().header("X-Forwarded-For", "10.10.1.1")
                    .when()
                    .get("/restricted-service/api/secret")
                    .then()
                    .statusCode(200)
                    .body(containsString("secret data"));
        }
    }

    @Nested
    @DisplayName("Pass-Through with Registered Endpoints")
    class PassThroughWithEndpointsTests {

        @Test
        @DisplayName("Should pass through paths not matching registered endpoints")
        void shouldPassThroughUnregisteredPaths() {
            backendServer.stubFor(get(urlEqualTo("/api/health"))
                    .willReturn(aResponse()
                            .withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withBody("{\"status\": \"healthy\"}")));

            backendServer.stubFor(get(urlEqualTo("/api/other"))
                    .willReturn(aResponse()
                            .withStatus(200)
                            .withHeader("Content-Type", "application/json")
                            .withBody("{\"data\": \"other\"}")));

            var endpoint =
                    new EndpointConfig("/api/health", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty());
            var service = ServiceRegistration.builder("mixed-service")
                    .displayName("Mixed Service")
                    .baseUrl("http://localhost:" + backendServer.port())
                    .defaultVisibility(EndpointVisibility.PUBLIC)
                    .defaultAuthRequired(false)
                    .endpoints(List.of(endpoint))
                    .build();
            serviceRegistry.register(service).await().atMost(java.time.Duration.ofSeconds(5));

            given().when()
                    .get("/mixed-service/api/health")
                    .then()
                    .statusCode(200)
                    .contentType(ContentType.JSON)
                    .body("status", is("healthy"));

            given().when()
                    .get("/mixed-service/api/other")
                    .then()
                    .statusCode(200)
                    .contentType(ContentType.JSON)
                    .body("data", is("other"));
        }
    }

    @Test
    void strictRegistrationBlocksNewBackendOperationsUntilPublished() {
        backendServer.stubFor(
                get(urlEqualTo("/published")).willReturn(aResponse().withStatus(200)));
        final var registration = ServiceRegistration.builder("strict")
                .baseUrl("http://localhost:" + backendServer.port())
                .defaultVisibility(EndpointVisibility.PUBLIC)
                .defaultAuthRequired(false)
                .requireEndpointMatch(true)
                .endpoints(List.of(EndpointConfig.publicEndpoint("/published", Set.of("GET"))))
                .build();
        serviceRegistry.register(registration).await().atMost(Duration.ofSeconds(5));
        await().atMost(Duration.ofSeconds(5))
                .until(() ->
                        serviceRegistry.findRoute("/strict/published", "GET").isPresent());
        backendServer.stubFor(
                get(urlEqualTo("/new-operation")).willReturn(aResponse().withStatus(200)));
        backendServer.stubFor(
                post(urlEqualTo("/published")).willReturn(aResponse().withStatus(200)));
        backendServer.stubFor(
                options(urlEqualTo("/published")).willReturn(aResponse().withStatus(200)));
        assertTrue(given().get("/admin/services/strict").jsonPath().getBoolean("requireEndpointMatch"));

        for (final var prefix : List.of("/strict", "/gateway")) {
            assertEquals(200, given().get(prefix + "/published").statusCode());
            assertEquals(404, given().get(prefix + "/new-operation").statusCode());
            assertEquals(404, given().post(prefix + "/published").statusCode());
            assertEquals(404, given().head(prefix + "/published").statusCode());
            assertEquals(404, given().options(prefix + "/published").statusCode());
            assertEquals(
                    404,
                    given().header("Access-Control-Request-Method", "GET")
                            .options(prefix + "/published")
                            .statusCode());
            assertEquals(
                    404,
                    given().header("Origin", "")
                            .header("Access-Control-Request-Method", "GET")
                            .options(prefix + "/published")
                            .statusCode());
            assertEquals(
                    200,
                    given().header("Origin", "https://example.com")
                            .header("Access-Control-Request-Method", "GET")
                            .options(prefix + "/published")
                            .statusCode());
        }
        backendServer.verify(0, getRequestedFor(urlEqualTo("/new-operation")));
        backendServer.verify(0, postRequestedFor(urlEqualTo("/published")));
        assertEquals(2, backendServer.getAllServeEvents().size());

        final var update = ServiceRegistration.builder("strict")
                .baseUrl(registration.baseUrl())
                .defaultVisibility(EndpointVisibility.PUBLIC)
                .defaultAuthRequired(false)
                .requireEndpointMatch(true)
                .version(2)
                .endpoints(List.of(
                        EndpointConfig.publicEndpoint("/published", Set.of("GET", "POST", "OPTIONS")),
                        EndpointConfig.publicEndpoint("/new-operation", Set.of("GET"))))
                .build();
        serviceRegistry.register(update).await().atMost(Duration.ofSeconds(5));
        await().atMost(Duration.ofSeconds(5)).until(() -> serviceRegistry
                .findRoute("/strict/new-operation", "GET")
                .isPresent());
        for (final var prefix : List.of("/strict", "/gateway")) {
            assertEquals(200, given().get(prefix + "/new-operation").statusCode());
            assertEquals(200, given().post(prefix + "/published").statusCode());
            assertEquals(
                    200,
                    given().header("Access-Control-Request-Method", "GET")
                            .options(prefix + "/published")
                            .statusCode());
        }
    }

    private void registerService(String serviceId) {
        var service = ServiceRegistration.builder(serviceId)
                .displayName(serviceId)
                .baseUrl("http://localhost:" + backendServer.port())
                .defaultVisibility(EndpointVisibility.PUBLIC)
                .defaultAuthRequired(false)
                .endpoints(List.of())
                .build();
        serviceRegistry.register(service).await().atMost(java.time.Duration.ofSeconds(5));
        await().atMost(Duration.ofSeconds(5))
                .until(() ->
                        serviceRegistry.findRoute("/" + serviceId + "/", "GET").isPresent());
    }
}
