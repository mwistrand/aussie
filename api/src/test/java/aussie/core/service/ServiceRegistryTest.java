package aussie.core.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import io.smallrye.mutiny.Multi;
import io.smallrye.mutiny.Uni;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import aussie.adapter.out.storage.NoOpConfigurationCache;
import aussie.adapter.out.storage.memory.InMemoryServiceConfigEventPublisher;
import aussie.adapter.out.storage.memory.InMemoryServiceRegistrationRepository;
import aussie.core.cache.LocalCacheConfig;
import aussie.core.model.auth.GatewaySecurityConfig;
import aussie.core.model.auth.OperationPermission;
import aussie.core.model.auth.Permission;
import aussie.core.model.auth.ServicePermissionPolicy;
import aussie.core.model.routing.EndpointConfig;
import aussie.core.model.routing.EndpointVisibility;
import aussie.core.model.routing.RouteMatch;
import aussie.core.model.routing.RoutingSnapshotStatus;
import aussie.core.model.routing.ServiceOnlyMatch;
import aussie.core.model.service.RegistrationResult;
import aussie.core.model.service.ServiceRegistration;
import aussie.core.port.out.ServiceConfigEventPublisher;
import aussie.core.port.out.ServiceRegistrationRepository;
import aussie.core.service.auth.*;
import aussie.core.service.routing.*;

@DisplayName("ServiceRegistry")
class ServiceRegistryTest {

    private static final Duration TIMEOUT = Duration.ofSeconds(5);
    private ServiceRegistry registry;
    private ServiceAuthorizationService authService;
    private ServiceRegistrationRepository repository;

    // Permissive security config for testing
    private static final GatewaySecurityConfig PERMISSIVE_CONFIG = TestGatewaySecurityConfig.permissive();
    private static final aussie.core.config.RateLimitingConfig PERMISSIVE_RATE_LIMIT_CONFIG =
            TestRateLimitingConfig.permissive();
    private static final aussie.core.config.ResiliencyConfig PERMISSIVE_RESILIENCY_CONFIG =
            TestResiliencyConfig.permissive();

    // Test cache config with short TTL for fast tests
    private static final LocalCacheConfig TEST_CACHE_CONFIG = new LocalCacheConfig() {
        @Override
        public Duration serviceRoutesTtl() {
            return Duration.ofMinutes(5);
        }

        @Override
        public Duration rateLimitConfigTtl() {
            return Duration.ofMinutes(5);
        }

        @Override
        public Duration samplingConfigTtl() {
            return Duration.ofMinutes(5);
        }

        @Override
        public long maxEntries() {
            return 1000;
        }

        @Override
        public double jitterFactor() {
            return 0.0; // No jitter in tests for predictable behavior
        }
    };

    @BeforeEach
    void setUp() {
        repository = new InMemoryServiceRegistrationRepository();
        var validator = new ServiceRegistrationValidator(
                PERMISSIVE_CONFIG, PERMISSIVE_RATE_LIMIT_CONFIG, PERMISSIVE_RESILIENCY_CONFIG);
        var defaultPolicy = new DefaultPermissionPolicy();
        authService = new ServiceAuthorizationService(defaultPolicy);
        registry = new ServiceRegistry(
                repository,
                NoOpConfigurationCache.INSTANCE,
                validator,
                authService,
                new InMemoryServiceConfigEventPublisher(),
                TEST_CACHE_CONFIG);
    }

    @ParameterizedTest
    @ValueSource(longs = {127, 128, 10_000})
    @DisplayName("Should accept a stable generation regardless of boxed Long identity")
    void shouldAcceptStableGenerationByValue(long generation) {
        var repository = mock(ServiceRegistrationRepository.class);
        when(repository.currentGeneration())
                .thenReturn(
                        Uni.createFrom().item(Long.valueOf(generation)),
                        Uni.createFrom().item(Long.valueOf(generation)));
        when(repository.findAll()).thenReturn(Uni.createFrom().item(List.of()));

        var registry = new ServiceRegistry(
                repository,
                NoOpConfigurationCache.INSTANCE,
                new ServiceRegistrationValidator(
                        PERMISSIVE_CONFIG, PERMISSIVE_RATE_LIMIT_CONFIG, PERMISSIVE_RESILIENCY_CONFIG),
                new ServiceAuthorizationService(new DefaultPermissionPolicy()),
                new InMemoryServiceConfigEventPublisher(),
                TEST_CACHE_CONFIG);

        registry.initialize().await().atMost(TIMEOUT);

        assertEquals(
                generation, registry.routingStatus().await().atMost(TIMEOUT).activeGeneration());
    }

    @Test
    @DisplayName("Should retry when the generation changes during a refresh")
    void shouldRetryWhenGenerationChangesDuringRefresh() {
        var repository = mock(ServiceRegistrationRepository.class);
        when(repository.currentGeneration())
                .thenReturn(
                        Uni.createFrom().item(Long.valueOf(1)),
                        Uni.createFrom().item(Long.valueOf(2)),
                        Uni.createFrom().item(Long.valueOf(2)),
                        Uni.createFrom().item(Long.valueOf(2)));
        when(repository.findAll())
                .thenReturn(Uni.createFrom().item(List.of()), Uni.createFrom().item(List.of()));

        var registry = new ServiceRegistry(
                repository,
                NoOpConfigurationCache.INSTANCE,
                new ServiceRegistrationValidator(
                        PERMISSIVE_CONFIG, PERMISSIVE_RATE_LIMIT_CONFIG, PERMISSIVE_RESILIENCY_CONFIG),
                new ServiceAuthorizationService(new DefaultPermissionPolicy()),
                new InMemoryServiceConfigEventPublisher(),
                TEST_CACHE_CONFIG);

        registry.initialize().await().atMost(TIMEOUT);

        assertEquals(2L, registry.routingStatus().await().atMost(TIMEOUT).activeGeneration());
        verify(repository, times(5)).currentGeneration();
    }

    @Nested
    @DisplayName("Service Registration")
    class RegistrationTests {

        @Test
        @DisplayName("Should quarantine a stored service whose upstream is no longer allowlisted")
        void shouldQuarantineStoredServiceOutsideAllowlist() {
            var service = createService("blocked-service", "https://blocked.invalid");
            repository.save(service).await().atMost(TIMEOUT);

            registry.initialize().await().atMost(TIMEOUT);

            assertTrue(registry.getService("blocked-service")
                    .await()
                    .atMost(TIMEOUT)
                    .isEmpty());
            assertTrue(registry.findRoute("/blocked-service/path", "GET").isEmpty());
        }

        @Test
        @DisplayName("Should register a service")
        void shouldRegisterService() {
            var service = createService("test-service", "http://192.0.2.10:8080");
            var result = registry.register(service).await().atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Success.class, result);
            var retrieved = registry.getService("test-service").await().atMost(TIMEOUT);
            assertTrue(retrieved.isPresent());
            assertEquals("test-service", retrieved.get().serviceId());
        }

        @Test
        @DisplayName("Should replace existing service on re-registration with correct version")
        void shouldReplaceExistingService() {
            var service1 = createServiceWithVersion("test-service", "http://192.0.2.10:8080", 1);
            var service2 = createServiceWithVersion("test-service", "http://192.0.2.10:9090", 2);

            registry.register(service1).await().atMost(TIMEOUT);
            registry.register(service2).await().atMost(TIMEOUT);

            var result = registry.getService("test-service").await().atMost(TIMEOUT);
            assertTrue(result.isPresent());
            assertEquals(URI.create("http://192.0.2.10:9090"), result.get().baseUrl());
        }

        @Test
        @DisplayName("Should unregister a service")
        void shouldUnregisterService() {
            var service = createService("test-service", "http://192.0.2.10:8080");
            registry.register(service).await().atMost(TIMEOUT);
            registry.unregister("test-service").await().atMost(TIMEOUT);

            var result = registry.getService("test-service").await().atMost(TIMEOUT);
            assertFalse(result.isPresent());
        }

        @Test
        @DisplayName("Should handle unregistering non-existent service")
        void shouldHandleUnregisteringNonExistent() {
            registry.unregister("non-existent").await().atMost(TIMEOUT);
            // Should not throw
            assertFalse(
                    registry.getService("non-existent").await().atMost(TIMEOUT).isPresent());
        }

        @Test
        @DisplayName("Should list all registered services")
        void shouldListAllServices() {
            registry.register(createService("service-1", "http://192.0.2.10:8081"))
                    .await()
                    .atMost(TIMEOUT);
            registry.register(createService("service-2", "http://192.0.2.10:8082"))
                    .await()
                    .atMost(TIMEOUT);
            registry.register(createService("service-3", "http://192.0.2.10:8083"))
                    .await()
                    .atMost(TIMEOUT);

            var services = registry.getAllServices().await().atMost(TIMEOUT);
            assertEquals(3, services.size());
        }

        @Test
        @DisplayName("Should return empty list when no services registered")
        void shouldReturnEmptyListWhenNoServices() {
            var services = registry.getAllServices().await().atMost(TIMEOUT);
            assertTrue(services.isEmpty());
        }

        @Test
        @DisplayName("Should filter service pages before applying offset")
        void shouldFilterServicePagesBeforeApplyingOffset() {
            var policy = new ServicePermissionPolicy(Map.of(
                    Permission.CONFIG_READ.value(), new OperationPermission(Set.of("owned-service.config.read"))));
            registry.register(ServiceRegistration.builder("owned-service")
                            .baseUrl("http://192.0.2.10:8080")
                            .permissionPolicy(policy)
                            .build())
                    .await()
                    .atMost(TIMEOUT);
            registry.register(createService("hidden-service", "http://192.0.2.10:8081"))
                    .await()
                    .atMost(TIMEOUT);

            var services = registry.getServicesAuthorized(1, 0, Set.of("owned-service.config.read"))
                    .await()
                    .atMost(TIMEOUT);

            assertEquals(
                    List.of("owned-service"),
                    services.stream().map(ServiceRegistration::serviceId).toList());
        }
    }

    @Nested
    @DisplayName("Version Validation")
    class VersionValidationTests {

        @Test
        @DisplayName("Should succeed for new service with version 1")
        void shouldSucceedForNewServiceWithVersion1() {
            var service = createServiceWithVersion("test-service", "http://192.0.2.10:8080", 1);
            var result = registry.register(service).await().atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Success.class, result);
        }

        @Test
        @DisplayName("Should reject If-Match when the service does not exist")
        void shouldRejectIfMatchForNewService() {
            var service = createServiceWithVersion("test-service", "http://192.0.2.10:8080", 1);

            var result = registry.register(service, Set.of("*"), 1L).await().atMost(TIMEOUT);

            assertEquals(
                    412,
                    assertInstanceOf(RegistrationResult.Failure.class, result).statusCode());
            assertTrue(
                    repository.findById("test-service").await().atMost(TIMEOUT).isEmpty());
        }

        @Test
        @DisplayName("Should fail for new service with version 0")
        void shouldFailForNewServiceWithVersion0() {
            var service = createServiceWithVersion("test-service", "http://192.0.2.10:8080", 0);
            var result = registry.register(service).await().atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Failure.class, result);
            var failure = (RegistrationResult.Failure) result;
            assertTrue(failure.reason().contains("must have version 1"));
            assertEquals(409, failure.statusCode());
        }

        @Test
        @DisplayName("Should fail for new service with version 2")
        void shouldFailForNewServiceWithVersion2() {
            var service = createServiceWithVersion("test-service", "http://192.0.2.10:8080", 2);
            var result = registry.register(service).await().atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Failure.class, result);
            var failure = (RegistrationResult.Failure) result;
            assertTrue(failure.reason().contains("must have version 1"));
            assertEquals(409, failure.statusCode());
        }

        @Test
        @DisplayName("Should succeed for update with version current+1")
        void shouldSucceedForUpdateWithCorrectVersion() {
            // Register initial service with version 1
            var service1 = createServiceWithVersion("test-service", "http://192.0.2.10:8080", 1);
            registry.register(service1).await().atMost(TIMEOUT);

            // Update with version 2 (current + 1)
            var service2 = createServiceWithVersion("test-service", "http://192.0.2.10:9090", 2);
            var result = registry.register(service2).await().atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Success.class, result);
            var retrieved = registry.getService("test-service").await().atMost(TIMEOUT);
            assertTrue(retrieved.isPresent());
            assertEquals(URI.create("http://192.0.2.10:9090"), retrieved.get().baseUrl());
            assertEquals(2, retrieved.get().version());
        }

        @Test
        @DisplayName("Should fail for update with same version")
        void shouldFailForUpdateWithSameVersion() {
            // Register initial service with version 1
            var service1 = createServiceWithVersion("test-service", "http://192.0.2.10:8080", 1);
            registry.register(service1).await().atMost(TIMEOUT);

            // Try to update with version 1 (same as current)
            var service2 = createServiceWithVersion("test-service", "http://192.0.2.10:9090", 1);
            var result = registry.register(service2).await().atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Failure.class, result);
            var failure = (RegistrationResult.Failure) result;
            assertTrue(failure.reason().contains("Version conflict"));
            assertTrue(failure.reason().contains("expected version 2"));
            assertEquals(409, failure.statusCode());
        }

        @Test
        @DisplayName("Should fail for update with version too high")
        void shouldFailForUpdateWithVersionTooHigh() {
            // Register initial service with version 1
            var service1 = createServiceWithVersion("test-service", "http://192.0.2.10:8080", 1);
            registry.register(service1).await().atMost(TIMEOUT);

            // Try to update with version 3 (skipping version 2)
            var service2 = createServiceWithVersion("test-service", "http://192.0.2.10:9090", 3);
            var result = registry.register(service2).await().atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Failure.class, result);
            var failure = (RegistrationResult.Failure) result;
            assertTrue(failure.reason().contains("Version conflict"));
            assertTrue(failure.reason().contains("expected version 2"));
            assertEquals(409, failure.statusCode());
        }

        @Test
        @DisplayName("Should fail for update with version 0")
        void shouldFailForUpdateWithVersion0() {
            // Register initial service with version 1
            var service1 = createServiceWithVersion("test-service", "http://192.0.2.10:8080", 1);
            registry.register(service1).await().atMost(TIMEOUT);

            // Try to update with version 0
            var service2 = createServiceWithVersion("test-service", "http://192.0.2.10:9090", 0);
            var result = registry.register(service2).await().atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Failure.class, result);
            var failure = (RegistrationResult.Failure) result;
            assertTrue(failure.reason().contains("Version conflict"));
            assertEquals(409, failure.statusCode());
        }

        @Test
        @DisplayName("Should fail for update with negative version")
        void shouldFailForUpdateWithNegativeVersion() {
            // Register initial service with version 1
            var service1 = createServiceWithVersion("test-service", "http://192.0.2.10:8080", 1);
            registry.register(service1).await().atMost(TIMEOUT);

            // Try to update with version -5
            var service2 = createServiceWithVersion("test-service", "http://192.0.2.10:9090", -5);
            var result = registry.register(service2).await().atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Failure.class, result);
            assertEquals(409, ((RegistrationResult.Failure) result).statusCode());
        }

        @Test
        @DisplayName("Should allow sequential version updates")
        void shouldAllowSequentialVersionUpdates() {
            // Version 1
            var v1 = createServiceWithVersion("test-service", "http://192.0.2.10:8080", 1);
            assertInstanceOf(
                    RegistrationResult.Success.class,
                    registry.register(v1).await().atMost(TIMEOUT));

            // Version 2
            var v2 = createServiceWithVersion("test-service", "http://192.0.2.10:8080", 2);
            assertInstanceOf(
                    RegistrationResult.Success.class,
                    registry.register(v2).await().atMost(TIMEOUT));

            // Version 3
            var v3 = createServiceWithVersion("test-service", "http://192.0.2.10:8080", 3);
            assertInstanceOf(
                    RegistrationResult.Success.class,
                    registry.register(v3).await().atMost(TIMEOUT));

            var retrieved = registry.getService("test-service").await().atMost(TIMEOUT);
            assertTrue(retrieved.isPresent());
            assertEquals(3, retrieved.get().version());
        }
    }

    @Nested
    @DisplayName("Route Matching")
    class RouteMatchingTests {

        @Test
        @DisplayName("Should match exact path")
        void shouldMatchExactPath() {
            var endpoint = new EndpointConfig("/api/users", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty());
            var service = ServiceRegistration.builder("user-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            var result = registry.findRoute("/api/users", "GET");
            assertTrue(result.isPresent());
            assertInstanceOf(RouteMatch.class, result.get());
            assertEquals("/api/users", ((RouteMatch) result.get()).targetPath());
        }

        @Test
        @DisplayName("Should match path with path variables")
        void shouldMatchPathWithVariables() {
            var endpoint = new EndpointConfig(
                    "/api/users/{userId}", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty());
            var service = ServiceRegistration.builder("user-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            var result = registry.findRoute("/api/users/123", "GET");
            assertTrue(result.isPresent());
            assertInstanceOf(RouteMatch.class, result.get());
            assertEquals("123", ((RouteMatch) result.get()).pathVariables().get("userId"));
        }

        @Test
        @DisplayName("Should match path with multiple path variables")
        void shouldMatchPathWithMultipleVariables() {
            var endpoint = new EndpointConfig(
                    "/api/users/{userId}/posts/{postId}", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty());
            var service = ServiceRegistration.builder("user-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            var result = registry.findRoute("/api/users/123/posts/456", "GET");
            assertTrue(result.isPresent());
            assertInstanceOf(RouteMatch.class, result.get());
            var routeMatch = (RouteMatch) result.get();
            assertEquals("123", routeMatch.pathVariables().get("userId"));
            assertEquals("456", routeMatch.pathVariables().get("postId"));
        }

        @Test
        @DisplayName("Should match wildcard path with **")
        void shouldMatchWildcardPath() {
            var endpoint = new EndpointConfig("/api/**", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty());
            var service = ServiceRegistration.builder("api-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            assertTrue(registry.findRoute("/api/users", "GET").isPresent());
            assertTrue(registry.findRoute("/api/users/123/posts", "GET").isPresent());
            assertTrue(registry.findRoute("/api/deeply/nested/path/here", "GET").isPresent());
        }

        @Test
        @DisplayName("Should match single segment wildcard with *")
        void shouldMatchSingleSegmentWildcard() {
            var endpoint =
                    new EndpointConfig("/api/*/info", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty());
            var service = ServiceRegistration.builder("api-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            assertTrue(registry.findRoute("/api/users/info", "GET").isPresent());
            assertTrue(registry.findRoute("/api/products/info", "GET").isPresent());
            var extra = registry.findRoute("/api/users/extra/info", "GET");
            assertTrue(extra.isEmpty());
        }

        @Test
        @DisplayName("Should not match wrong HTTP method")
        void shouldNotMatchWrongMethod() {
            var endpoint = new EndpointConfig("/api/users", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty());
            var service = ServiceRegistration.builder("user-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            var result = registry.findRoute("/api/users", "POST");
            assertTrue(result.isEmpty());
        }

        @Test
        @DisplayName("Should match any method with wildcard")
        void shouldMatchAnyMethodWithWildcard() {
            var endpoint = new EndpointConfig("/api/data", Set.of("*"), EndpointVisibility.PUBLIC, Optional.empty());
            var service = ServiceRegistration.builder("data-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            assertTrue(registry.findRoute("/api/data", "GET").isPresent());
            assertTrue(registry.findRoute("/api/data", "POST").isPresent());
            assertTrue(registry.findRoute("/api/data", "DELETE").isPresent());
        }

        @Test
        @DisplayName("Should match case-insensitive HTTP methods")
        void shouldMatchCaseInsensitiveMethods() {
            var endpoint = new EndpointConfig("/api/users", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty());
            var service = ServiceRegistration.builder("user-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            assertTrue(registry.findRoute("/api/users", "get").isPresent());
            assertTrue(registry.findRoute("/api/users", "Get").isPresent());
            assertTrue(registry.findRoute("/api/users", "GET").isPresent());
        }

        @Test
        @DisplayName("Should not select an arbitrary service when no gateway endpoint matches")
        void shouldReturnEmptyWhenNoGatewayEndpointMatches() {
            var endpoint = new EndpointConfig("/api/users", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty());
            var service = ServiceRegistration.builder("user-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            var result = registry.findRoute("/api/products", "GET");
            assertTrue(result.isEmpty());
        }

        @Test
        @DisplayName("Should reject conflicting routes owned by different services")
        void shouldRejectCrossServiceRouteConflict() {
            var exact = ServiceRegistration.builder("exact-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(new EndpointConfig(
                            "/api/users/me", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty())))
                    .build();
            var parameter = ServiceRegistration.builder("parameter-service")
                    .baseUrl("http://192.0.2.10:8081")
                    .endpoints(List.of(new EndpointConfig(
                            "/api/users/{id}", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty())))
                    .build();

            assertInstanceOf(
                    RegistrationResult.Success.class,
                    registry.register(exact).await().atMost(TIMEOUT));
            var result = registry.register(parameter).await().atMost(TIMEOUT);

            var failure = assertInstanceOf(RegistrationResult.Failure.class, result);
            assertEquals(409, failure.statusCode());
            assertTrue(repository
                    .findById("parameter-service")
                    .await()
                    .atMost(TIMEOUT)
                    .isEmpty());
        }

        @Test
        @DisplayName("Should return ServiceOnlyMatch in pass-through mode when serviceId matches but endpoint does not")
        void shouldReturnServiceOnlyMatchInPassThroughMode() {
            var endpoint = new EndpointConfig("/api/users", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty());
            var service = ServiceRegistration.builder("user-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            // /{registeredServiceId}/<unmatched-endpoint> -> service resolves but endpoint does not
            var result = registry.findRoute("/user-service/api/unknown", "GET");

            assertTrue(result.isPresent());
            assertInstanceOf(ServiceOnlyMatch.class, result.get());
            assertEquals("user-service", result.get().service().serviceId());
        }

        @Test
        void strictPublicationAppliesToBothRegistryLookupPaths() {
            final var service = ServiceRegistration.builder("strict")
                    .baseUrl("http://192.0.2.10:8080")
                    .requireEndpointMatch(true)
                    .endpoints(List.of(EndpointConfig.publicEndpoint("/orders/{id}", Set.of("GET"))))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);
            for (final var request : List.of(List.of("/new-operation", "GET"), List.of("/orders/42", "POST"))) {
                assertTrue(registry.findRouteAsync("/strict" + request.get(0), request.get(1))
                        .await()
                        .atMost(TIMEOUT)
                        .isEmpty());
                assertTrue(registry.findServiceRouteAsync("strict", request.get(0), request.get(1))
                        .await()
                        .atMost(TIMEOUT)
                        .isEmpty());
            }
            assertInstanceOf(
                    RouteMatch.class,
                    registry.findRoute("/strict/orders/42", "GET").orElseThrow());
        }

        @Test
        @DisplayName("Should normalize paths without leading slash")
        void shouldNormalizePathsWithoutLeadingSlash() {
            var endpoint = new EndpointConfig("/api/users", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty());
            var service = ServiceRegistration.builder("user-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            var result = registry.findRoute("api/users", "GET");
            assertTrue(result.isPresent());
        }

        @Test
        @DisplayName("Should preserve pass-through endpoint policy for equivalent paths")
        void shouldPreservePassThroughEndpointPolicyForEquivalentPaths() {
            var endpoint =
                    new EndpointConfig("/api/users", Set.of("GET"), EndpointVisibility.PRIVATE, Optional.empty(), true);
            var service = ServiceRegistration.builder("user-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .defaultVisibility(EndpointVisibility.PUBLIC)
                    .defaultAuthRequired(false)
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            var filteredRoute = registry.findRoute("/user-service/api//users/", "GET");
            var directRoute = registry.findServiceRouteAsync("user-service", "/api//users/", "GET")
                    .await()
                    .atMost(TIMEOUT);

            assertEquals(
                    endpoint,
                    assertInstanceOf(RouteMatch.class, filteredRoute.orElseThrow())
                            .endpointConfig());
            assertEquals(
                    endpoint,
                    assertInstanceOf(RouteMatch.class, directRoute.orElseThrow())
                            .endpointConfig());
        }

        @Test
        @DisplayName("Should handle null path")
        void shouldHandleNullPath() {
            var endpoint = new EndpointConfig("/", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty());
            var service = ServiceRegistration.builder("root-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            var result = registry.findRoute(null, "GET");
            assertTrue(result.isPresent());
        }

        @Test
        @DisplayName("Should handle empty path")
        void shouldHandleEmptyPath() {
            var endpoint = new EndpointConfig("/", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty());
            var service = ServiceRegistration.builder("root-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            var result = registry.findRoute("", "GET");
            assertTrue(result.isPresent());
        }
    }

    @Nested
    @DisplayName("Path Rewriting")
    class PathRewritingTests {

        @Test
        @DisplayName("Should apply path rewrite")
        void shouldApplyPathRewrite() {
            var endpoint = new EndpointConfig(
                    "/api/v1/users/{userId}", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.of("/users/{userId}"));
            var service = ServiceRegistration.builder("user-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            var result = registry.findRoute("/api/v1/users/123", "GET");
            assertTrue(result.isPresent());
            assertInstanceOf(RouteMatch.class, result.get());
            assertEquals("/users/123", ((RouteMatch) result.get()).targetPath());
        }

        @Test
        @DisplayName("Should apply path rewrite with multiple variables")
        void shouldApplyPathRewriteWithMultipleVariables() {
            var endpoint = new EndpointConfig(
                    "/api/v2/{org}/users/{userId}",
                    Set.of("GET"),
                    EndpointVisibility.PUBLIC,
                    Optional.of("/orgs/{org}/members/{userId}"));
            var service = ServiceRegistration.builder("user-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            var result = registry.findRoute("/api/v2/acme/users/456", "GET");
            assertTrue(result.isPresent());
            assertInstanceOf(RouteMatch.class, result.get());
            assertEquals("/orgs/acme/members/456", ((RouteMatch) result.get()).targetPath());
        }
    }

    @Nested
    @DisplayName("Route Cleanup")
    class RouteCleanupTests {

        @Test
        @DisplayName("Should remove routes when service is unregistered")
        void shouldRemoveRoutesOnUnregister() {
            var endpoint = new EndpointConfig("/api/users", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty());
            var service = ServiceRegistration.builder("user-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            assertTrue(registry.findRoute("/api/users", "GET").isPresent());

            registry.unregister("user-service").await().atMost(TIMEOUT);

            assertFalse(registry.findRoute("/api/users", "GET").isPresent());
        }
    }

    @Nested
    @DisplayName("Authorization")
    class AuthorizationTests {

        private static final Set<String> ADMIN_PERMISSIONS = Set.of("*");
        private static final Set<String> LEAD_PERMISSIONS = Set.of("test-service.lead");
        private static final Set<String> READONLY_PERMISSIONS = Set.of("test-service.readonly");
        private static final Set<String> NO_PERMISSIONS = Set.of();

        @Test
        @DisplayName("Should allow admin to create service")
        void shouldAllowAdminToCreateService() {
            var service = createService("test-service", "http://192.0.2.10:8080");
            var result = registry.register(service, ADMIN_PERMISSIONS).await().atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Success.class, result);
        }

        @Test
        @DisplayName("Should deny unauthorized user from creating service")
        void shouldDenyUnauthorizedUserFromCreatingService() {
            var service = createService("test-service", "http://192.0.2.10:8080");
            var result = registry.register(service, NO_PERMISSIONS).await().atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Failure.class, result);
            var failure = (RegistrationResult.Failure) result;
            assertEquals(403, failure.statusCode());
            assertTrue(failure.reason().contains("Not authorized to create"));
        }

        @Test
        @DisplayName("Should allow update when permission matches service policy")
        void shouldAllowUpdateWhenPermissionMatchesPolicy() {
            // Create service with permission policy
            var policy = new ServicePermissionPolicy(
                    Map.of("service.config.update", new OperationPermission(Set.of("test-service.lead"))));
            var service = ServiceRegistration.builder("test-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of())
                    .permissionPolicy(policy)
                    .build();
            registry.register(service, ADMIN_PERMISSIONS).await().atMost(TIMEOUT);

            // Update with lead permissions
            var updatedService = ServiceRegistration.builder("test-service")
                    .baseUrl("http://192.0.2.10:9090")
                    .endpoints(List.of())
                    .permissionPolicy(policy)
                    .version(2)
                    .build();
            var result =
                    registry.register(updatedService, LEAD_PERMISSIONS).await().atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Success.class, result);
        }

        @Test
        @DisplayName("Should deny update when permission does not match service policy")
        void shouldDenyUpdateWhenPermissionDoesNotMatchPolicy() {
            // Create service with permission policy
            var policy = new ServicePermissionPolicy(
                    Map.of("service.config.update", new OperationPermission(Set.of("test-service.lead"))));
            var service = ServiceRegistration.builder("test-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of())
                    .permissionPolicy(policy)
                    .build();
            registry.register(service, ADMIN_PERMISSIONS).await().atMost(TIMEOUT);

            // Try to update with readonly permissions
            var updatedService = ServiceRegistration.builder("test-service")
                    .baseUrl("http://192.0.2.10:9090")
                    .endpoints(List.of())
                    .permissionPolicy(policy)
                    .version(2)
                    .build();
            var result = registry.register(updatedService, READONLY_PERMISSIONS, 0L)
                    .await()
                    .atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Failure.class, result);
            var failure = (RegistrationResult.Failure) result;
            assertEquals(403, failure.statusCode());
            assertTrue(failure.reason().contains("Not authorized to update"));
        }

        @Test
        @DisplayName("Should allow permission policy change with same policy")
        void shouldAllowSamePermissionPolicy() {
            // Create service with permission policy
            var policy = new ServicePermissionPolicy(
                    Map.of("service.config.update", new OperationPermission(Set.of("test-service.lead"))));
            var service = ServiceRegistration.builder("test-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of())
                    .permissionPolicy(policy)
                    .build();
            registry.register(service, ADMIN_PERMISSIONS).await().atMost(TIMEOUT);

            // Update with same policy (should not require permissions.write)
            var updatedService = ServiceRegistration.builder("test-service")
                    .baseUrl("http://192.0.2.10:9090")
                    .endpoints(List.of())
                    .permissionPolicy(policy) // Same policy
                    .version(2)
                    .build();
            var result =
                    registry.register(updatedService, LEAD_PERMISSIONS).await().atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Success.class, result);
        }

        @Test
        @DisplayName("Should require permissions.write when policy changes")
        void shouldRequirePermissionsWriteWhenPolicyChanges() {
            // Create service with permission policy
            var initialPolicy = new ServicePermissionPolicy(
                    Map.of("service.config.update", new OperationPermission(Set.of("test-service.lead"))));
            var service = ServiceRegistration.builder("test-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of())
                    .permissionPolicy(initialPolicy)
                    .build();
            registry.register(service, ADMIN_PERMISSIONS).await().atMost(TIMEOUT);

            // Try to update with different policy (should require permissions.write)
            var newPolicy = new ServicePermissionPolicy(Map.of(
                    "service.config.update",
                    new OperationPermission(Set.of("test-service.lead", "test-service.admin"))));
            var updatedService = ServiceRegistration.builder("test-service")
                    .baseUrl("http://192.0.2.10:9090")
                    .endpoints(List.of())
                    .permissionPolicy(newPolicy) // Different policy
                    .version(2)
                    .build();
            var result =
                    registry.register(updatedService, LEAD_PERMISSIONS).await().atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Failure.class, result);
            var failure = (RegistrationResult.Failure) result;
            assertEquals(403, failure.statusCode());
            assertTrue(failure.reason().contains("Not authorized to update permissions"));
        }

        @Test
        @DisplayName("Should allow admin to change permission policy")
        void shouldAllowAdminToChangePermissionPolicy() {
            // Create service with permission policy
            var initialPolicy = new ServicePermissionPolicy(
                    Map.of("service.config.update", new OperationPermission(Set.of("test-service.lead"))));
            var service = ServiceRegistration.builder("test-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of())
                    .permissionPolicy(initialPolicy)
                    .build();
            registry.register(service, ADMIN_PERMISSIONS).await().atMost(TIMEOUT);

            // Update with different policy using admin permissions
            var newPolicy = new ServicePermissionPolicy(Map.of(
                    "service.config.update",
                    new OperationPermission(Set.of("test-service.lead", "test-service.admin"))));
            var updatedService = ServiceRegistration.builder("test-service")
                    .baseUrl("http://192.0.2.10:9090")
                    .endpoints(List.of())
                    .permissionPolicy(newPolicy)
                    .version(2)
                    .build();
            var result =
                    registry.register(updatedService, ADMIN_PERMISSIONS).await().atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Success.class, result);
        }

        @Test
        @DisplayName("Should deny unauthorized delete")
        void shouldDenyUnauthorizedDelete() {
            // Create service
            var service = createService("test-service", "http://192.0.2.10:8080");
            registry.register(service, ADMIN_PERMISSIONS).await().atMost(TIMEOUT);

            // Try to delete with readonly permissions
            var result = registry.unregisterAuthorized("test-service", READONLY_PERMISSIONS, 0L)
                    .await()
                    .atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Failure.class, result);
            var failure = (RegistrationResult.Failure) result;
            assertEquals(403, failure.statusCode());
        }

        @Test
        @DisplayName("Should allow admin to delete")
        void shouldAllowAdminToDelete() {
            // Create service
            var service = createService("test-service", "http://192.0.2.10:8080");
            registry.register(service, ADMIN_PERMISSIONS).await().atMost(TIMEOUT);

            // Delete with admin permissions
            var result = registry.unregisterAuthorized("test-service", ADMIN_PERMISSIONS)
                    .await()
                    .atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Success.class, result);
        }

        @Test
        @DisplayName("Should deny unauthorized read")
        void shouldDenyUnauthorizedRead() {
            // Create service with permission policy requiring readonly permission
            var policy = new ServicePermissionPolicy(
                    Map.of("service.config.read", new OperationPermission(Set.of("test-service.readonly"))));
            var service = ServiceRegistration.builder("test-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of())
                    .permissionPolicy(policy)
                    .build();
            registry.register(service, ADMIN_PERMISSIONS).await().atMost(TIMEOUT);

            // Try to read with different permissions
            var result = registry.getServiceAuthorized("test-service", Set.of("other-service.readonly"))
                    .await()
                    .atMost(TIMEOUT);

            assertInstanceOf(RegistrationResult.Failure.class, result);
            var failure = (RegistrationResult.Failure) result;
            assertEquals(403, failure.statusCode());
        }
    }

    @Nested
    @DisplayName("Local cache lookup")
    class LocalCacheLookupTests {

        @Test
        @DisplayName("Should return empty for null serviceId")
        void shouldReturnEmptyForNull() {
            assertTrue(registry.getServiceFromLocalCache(null).isEmpty());
        }

        @Test
        @DisplayName("Should return empty for unknown service sentinel")
        void shouldReturnEmptyForUnknownSentinel() {
            assertTrue(registry.getServiceFromLocalCache("unknown").isEmpty());
        }

        @Test
        @DisplayName("Should return empty when service not registered")
        void shouldReturnEmptyWhenNotRegistered() {
            assertTrue(registry.getServiceFromLocalCache("no-such-service").isEmpty());
        }

        @Test
        @DisplayName("Should return service after registration")
        void shouldReturnServiceAfterRegistration() {
            var endpoint = new EndpointConfig("/api/data", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty());
            var service = ServiceRegistration.builder("lookup-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);

            var result = registry.getServiceFromLocalCache("lookup-service");

            assertTrue(result.isPresent());
            assertEquals("lookup-service", result.get().serviceId());
        }

        @Test
        @DisplayName("Should return empty after service is unregistered")
        void shouldReturnEmptyAfterUnregister() {
            var endpoint = new EndpointConfig("/api/data", Set.of("GET"), EndpointVisibility.PUBLIC, Optional.empty());
            var service = ServiceRegistration.builder("lookup-service")
                    .baseUrl("http://192.0.2.10:8080")
                    .endpoints(List.of(endpoint))
                    .build();
            registry.register(service).await().atMost(TIMEOUT);
            registry.unregister("lookup-service").await().atMost(TIMEOUT);

            assertTrue(registry.getServiceFromLocalCache("lookup-service").isEmpty());
        }
    }

    @Test
    @DisplayName("Committed registration remains successful when propagation fails")
    void committedRegistrationDoesNotBecomeFailureWhenPropagationFails() {
        var failingPublisher = new ServiceConfigEventPublisher() {
            @Override
            public Uni<Void> publishServiceChanged(String serviceId) {
                return Uni.createFrom().failure(new IllegalStateException("pub/sub unavailable"));
            }

            @Override
            public Uni<Void> publishServiceRemoved(String serviceId) {
                return Uni.createFrom().failure(new IllegalStateException("pub/sub unavailable"));
            }

            @Override
            public Multi<aussie.core.model.service.ServiceConfigEvent> subscribe() {
                return Multi.createFrom().empty();
            }
        };
        var validator = new ServiceRegistrationValidator(
                PERMISSIVE_CONFIG, PERMISSIVE_RATE_LIMIT_CONFIG, PERMISSIVE_RESILIENCY_CONFIG);
        var propagationRegistry = new ServiceRegistry(
                repository,
                NoOpConfigurationCache.INSTANCE,
                validator,
                authService,
                failingPublisher,
                TEST_CACHE_CONFIG);

        var result = propagationRegistry
                .register(createService("propagation-service", "http://192.0.2.10:8080"))
                .await()
                .atMost(TIMEOUT);

        assertInstanceOf(RegistrationResult.Success.class, result);
        assertTrue(repository
                .findById("propagation-service")
                .await()
                .atMost(TIMEOUT)
                .isPresent());
        var status = propagationRegistry.routingStatus().await().atMost(TIMEOUT);
        assertEquals(Optional.of("IllegalStateException"), status.lastPropagationErrorClass());
        assertEquals(1, status.reconciliationBacklog());
        assertEquals(
                List.of(new RoutingSnapshotStatus.PendingPropagation("propagation-service", 1L)),
                status.pendingPropagations());
    }

    @Test
    @DisplayName("Retries failed propagation independently of route traffic")
    void retriesFailedPropagationWithoutAnotherRouteRequest() throws Exception {
        final var publishAttempts = new AtomicInteger();
        var recoveringPublisher = new ServiceConfigEventPublisher() {
            @Override
            public Uni<Void> publishServiceChanged(String serviceId) {
                return publishAttempts.incrementAndGet() == 1
                        ? Uni.createFrom().failure(new IllegalStateException("pub/sub unavailable"))
                        : Uni.createFrom().voidItem();
            }

            @Override
            public Uni<Void> publishServiceRemoved(String serviceId) {
                return Uni.createFrom().voidItem();
            }

            @Override
            public Multi<aussie.core.model.service.ServiceConfigEvent> subscribe() {
                return Multi.createFrom().empty();
            }
        };
        var propagationRegistry = new ServiceRegistry(
                repository,
                NoOpConfigurationCache.INSTANCE,
                new ServiceRegistrationValidator(
                        PERMISSIVE_CONFIG, PERMISSIVE_RATE_LIMIT_CONFIG, PERMISSIVE_RESILIENCY_CONFIG),
                authService,
                recoveringPublisher,
                TEST_CACHE_CONFIG);

        assertInstanceOf(
                RegistrationResult.Success.class,
                propagationRegistry
                        .register(createService("retry-service", "http://192.0.2.10:8080"))
                        .await()
                        .atMost(TIMEOUT));
        assertEquals(1, publishAttempts.get());

        propagationRegistry.getService("retry-service").await().atMost(TIMEOUT);
        assertEquals(1, publishAttempts.get());

        var reconcile = ServiceRegistry.class.getDeclaredMethod("reconcilePendingPropagations");
        reconcile.setAccessible(true);
        org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(3)).untilAsserted(() -> {
            reconcile.invoke(propagationRegistry);
            assertEquals(2, publishAttempts.get());
        });
    }

    @Test
    @DisplayName("Does not starve later pending propagations behind failed entries")
    void retriesPendingPropagationsFairly() throws Exception {
        var schedule = ServiceRegistry.class.getDeclaredMethod(
                "schedulePropagation", String.class, long.class, Supplier.class);
        schedule.setAccessible(true);
        var reconcile = ServiceRegistry.class.getDeclaredMethod("reconcilePendingPropagations");
        reconcile.setAccessible(true);

        Supplier<Uni<Void>> failedPropagation =
                () -> Uni.createFrom().failure(new IllegalStateException("temporary failure"));
        for (var index = 0; index < 31; index++) {
            schedule.invoke(registry, "early-%02d".formatted(index), 1L, failedPropagation);
        }

        var blocker = new CompletableFuture<Void>();
        schedule.invoke(registry, "blocker", 1L, (Supplier<Uni<Void>>)
                () -> Uni.createFrom().completionStage(blocker));

        var laterAttempts = new AtomicInteger();
        schedule.invoke(registry, "later-service", 1L, (Supplier<Uni<Void>>) () -> {
            laterAttempts.incrementAndGet();
            return Uni.createFrom().voidItem();
        });
        blocker.complete(null);

        org.awaitility.Awaitility.await()
                .pollDelay(Duration.ofMillis(1_100))
                .atMost(Duration.ofSeconds(3))
                .untilAsserted(() -> {
                    reconcile.invoke(registry);
                    assertEquals(1, laterAttempts.get());
                });
    }

    private ServiceRegistration createService(String serviceId, String baseUrl) {
        return ServiceRegistration.builder(serviceId)
                .baseUrl(baseUrl)
                .endpoints(List.of())
                .build();
    }

    private ServiceRegistration createServiceWithVersion(String serviceId, String baseUrl, long version) {
        return ServiceRegistration.builder(serviceId)
                .baseUrl(baseUrl)
                .endpoints(List.of())
                .version(version)
                .build();
    }
}
