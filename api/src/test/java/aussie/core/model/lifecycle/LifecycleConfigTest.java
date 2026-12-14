package aussie.core.model.lifecycle;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.Set;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import aussie.adapter.in.dto.ServiceRegistrationRequest;
import aussie.adapter.in.dto.ServiceRegistrationResponse;
import aussie.core.model.routing.EndpointConfig;
import aussie.core.model.routing.EndpointVisibility;
import aussie.core.model.service.ServiceRegistration;

class LifecycleConfigTest {
    private final LifecycleConfig service =
            new LifecycleConfig("2027-01-01T00:00:00Z", "2027-07-01T00:00:00Z", "https://docs.example.com/migrate-v2");

    @Test
    void formatsRfcHeadersAndSunsetBoundary() {
        assertEquals("@1798761600", service.headers().get("Deprecation"));
        assertEquals("Thu, 01 Jul 2027 00:00:00 GMT", service.headers().get("Sunset"));
        assertEquals(
                "<https://docs.example.com/migrate-v2>; rel=\"deprecation sunset\"",
                service.headers().get("Link"));
        final var deadline = Instant.parse(service.sunset());
        assertFalse(service.isSunset(deadline.minusNanos(1)));
        assertTrue(service.isSunset(deadline));
        assertTrue(service.isSunset(deadline.plusNanos(1)));
        assertFalse(LifecycleConfig.EMPTY.isSunset(deadline));
        assertTrue(LifecycleConfig.EMPTY.headers().isEmpty());
    }

    @Test
    void acceptsOffsetsAndIndependentDates() {
        assertEquals(
                service.headers().get("Deprecation"),
                new LifecycleConfig("2027-01-01T01:00:00+01:00", null, null)
                        .headers()
                        .get("Deprecation"));
        assertEquals(
                "<https://example.com>; rel=\"sunset\"",
                new LifecycleConfig(null, service.sunset(), "https://example.com")
                        .headers()
                        .get("Link"));
    }

    @Test
    void rejectsInvalidDatesOrderingAndUnsafeLinks() {
        for (final var date : List.of("tomorrow", "2027-01-01", "2027-01-01T00:00:00")) {
            assertThrows(IllegalArgumentException.class, () -> new LifecycleConfig(date, null, null));
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> new LifecycleConfig(service.sunset(), service.deprecation(), null));
        for (final var url :
                List.of("/relative", "javascript:alert(1)", "https://example.com/\r\nX:bad", "https://example.com/>")) {
            assertThrows(IllegalArgumentException.class, () -> new LifecycleConfig(null, null, url));
        }
    }

    @Test
    void inheritsFieldsAndRejectsEndpointDeadlinesAtRegistration() {
        final var endpoint = new LifecycleConfig(null, "2027-04-01T00:00:00Z", null);
        assertEquals(service.deprecation(), endpoint.inherit(service).deprecation());
        assertEquals(service.documentation(), endpoint.inherit(service).documentation());
        assertEquals(endpoint.sunset(), endpoint.inherit(service).sunset());
        final var late = new LifecycleConfig(null, "2027-08-01T00:00:00Z", null);
        assertThrows(IllegalArgumentException.class, () -> registration(late));
        assertThrows(
                IllegalArgumentException.class,
                () -> registration(new LifecycleConfig("2027-02-01T00:00:00Z", null, null)));
        // Inherited deprecation cannot fall after an endpoint's earlier sunset.
        assertThrows(
                IllegalArgumentException.class,
                () -> registration(new LifecycleConfig(null, "2026-12-01T00:00:00Z", null)));
        final var model = registration(endpoint);
        assertEquals(Optional.of(service), model.withIncrementedVersion().lifecycle());
        assertEquals(Optional.of(service), model.withPermissionPolicy(null).lifecycle());
    }

    private ServiceRegistration registration(LifecycleConfig endpoint) {
        return ServiceRegistration.builder("lifecycle")
                .baseUrl("https://backend.example.com")
                .lifecycle(service)
                .endpoints(List.of(new EndpointConfig(
                        "/test",
                        Set.of("GET"),
                        EndpointVisibility.PUBLIC,
                        Optional.empty(),
                        false,
                        null,
                        null,
                        null,
                        null,
                        null,
                        Optional.of(endpoint))))
                .build();
    }

    @Test
    void registrationDtoAndStoredModelRoundTrip() throws Exception {
        final var mapper =
                new ObjectMapper().findAndRegisterModules().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
        final var request = mapper.readValue("""
                {"serviceId":"lifecycle","baseUrl":"https://example.com",
                 "lifecycle":{"deprecation":"2027-01-01T00:00:00Z","sunset":"2027-07-01T00:00:00Z"},
                 "endpoints":[{"path":"/test","methods":["GET"],"lifecycle":{"sunset":"2027-04-01T00:00:00Z"}}]}
                """, ServiceRegistrationRequest.class);
        final var model = request.toModel(false);
        final var restored = mapper.readValue(mapper.writeValueAsBytes(model), ServiceRegistration.class);
        assertEquals(model.lifecycle(), restored.lifecycle());
        assertEquals(
                model.endpoints().getFirst().lifecycle(),
                restored.endpoints().getFirst().lifecycle());
        final var response = ServiceRegistrationResponse.fromModel(restored);
        assertEquals(request.lifecycle(), response.lifecycle());
        assertEquals(
                request.endpoints().getFirst().lifecycle(),
                response.endpoints().getFirst().lifecycle());
    }
}
