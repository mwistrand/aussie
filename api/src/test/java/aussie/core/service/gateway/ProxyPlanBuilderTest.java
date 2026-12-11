package aussie.core.service.gateway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import aussie.core.model.gateway.GatewayRequest;
import aussie.core.model.gateway.GatewayResult;
import aussie.core.model.gateway.PreparedProxyRequest;
import aussie.core.model.gateway.ProxyPlan;
import aussie.core.model.gateway.RouteAuthResult;
import aussie.core.model.routing.EndpointConfig;
import aussie.core.model.routing.RouteMatch;
import aussie.core.model.service.ServiceRegistration;

class ProxyPlanBuilderTest {

    @ParameterizedTest
    @ValueSource(strings = {"GET", "POST"})
    void rejectsForwardedMethodMissingFromResolvedEndpoint(String declaredMethod) {
        final var preparer = mock(ProxyRequestPreparer.class);
        final var request = request();
        final var route = route(declaredMethod);
        when(preparer.prepare(request, route))
                .thenReturn(
                        new PreparedProxyRequest("OPTIONS", URI.create("http://backend/published"), Map.of(), null));
        final var plan = new ProxyPlanBuilder(preparer).build(request, route, new RouteAuthResult.NotRequired());

        final var rejected = assertInstanceOf(ProxyPlan.Rejected.class, plan);
        assertInstanceOf(GatewayResult.RouteNotFound.class, rejected.result());
        assertEquals("strict", rejected.serviceId());
        verifyNoInteractions(preparer);
    }

    @ParameterizedTest
    @ValueSource(strings = {"OPTIONS", "*"})
    void allowsDeclaredAndWildcardMethods(String declaredMethod) {
        final var preparer = mock(ProxyRequestPreparer.class);
        final var request = request();
        final var route = route(declaredMethod);
        final var prepared =
                new PreparedProxyRequest("OPTIONS", URI.create("http://backend/published"), Map.of(), null);
        when(preparer.prepare(request, route)).thenReturn(prepared);

        final var plan = new ProxyPlanBuilder(preparer).build(request, route, new RouteAuthResult.NotRequired());

        assertEquals(prepared, assertInstanceOf(ProxyPlan.Ready.class, plan).request());
    }

    private GatewayRequest request() {
        return new GatewayRequest(
                "OPTIONS",
                "/published",
                Map.of("Access-Control-Request-Method", List.of("GET")),
                URI.create("http://gateway/strict/published"),
                null,
                "127.0.0.1");
    }

    private RouteMatch route(String declaredMethod) {
        final var service = ServiceRegistration.builder("strict")
                .baseUrl("http://backend")
                .requireEndpointMatch(true)
                .build();
        return new RouteMatch(
                service, EndpointConfig.publicEndpoint("/published", Set.of(declaredMethod)), "/published", Map.of());
    }
}
