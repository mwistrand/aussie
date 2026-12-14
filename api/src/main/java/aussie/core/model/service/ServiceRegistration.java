package aussie.core.model.service;

import java.net.URI;
import java.util.List;
import java.util.Optional;

import aussie.core.model.auth.ServiceAccessConfig;
import aussie.core.model.auth.ServicePermissionPolicy;
import aussie.core.model.auth.VisibilityRule;
import aussie.core.model.common.CorsConfig;
import aussie.core.model.common.ServiceSecurityHeadersConfig;
import aussie.core.model.lifecycle.LifecycleConfig;
import aussie.core.model.ratelimit.ServiceRateLimitConfig;
import aussie.core.model.routing.EndpointConfig;
import aussie.core.model.routing.EndpointVisibility;
import aussie.core.model.routing.RouteIndex;
import aussie.core.model.routing.RouteMatch;
import aussie.core.model.sampling.ServiceSamplingConfig;
import aussie.core.model.timeout.ServiceTimeoutConfig;

/**
 * Represents a registered backend service in the gateway.
 *
 * <p>A service registration defines how the gateway routes requests to a backend
 * service, including:
 * <ul>
 *   <li>The service identifier used in gateway paths</li>
 *   <li>The backend base URL to proxy requests to</li>
 *   <li>Endpoint configurations with visibility and authentication settings</li>
 *   <li>Rate limiting configuration (optional)</li>
 *   <li>CORS configuration (optional)</li>
 *   <li>Permission policies for service-level access control</li>
 * </ul>
 *
 * <p>Gateway paths follow the format {@code /{serviceId}/{path}}, where the service ID
 * determines which backend service handles the request.
 *
 * @param serviceId the unique identifier for this service (used in gateway paths)
 * @param displayName human-readable name for display purposes
 * @param baseUrl the backend service URL to proxy requests to
 * @param routePrefix the prefix used in gateway paths (defaults to /{serviceId})
 * @param defaultVisibility default visibility for endpoints without explicit config
 * @param defaultAuthRequired whether authentication is required by default
 * @param visibilityRules pattern-based visibility rules for endpoints
 * @param endpoints explicit endpoint configurations
 * @param accessConfig access control configuration for IP/client filtering
 * @param corsConfig CORS configuration for cross-origin requests
 * @param permissionPolicy permission policy for authorization
 * @param rateLimitConfig service-level rate limit configuration
 * @param samplingConfig service-level OTel sampling configuration
 * @param securityHeadersConfig per-service security header overrides
 * @param timeoutConfig service-level timeout configuration
 * @param version optimistic locking version for concurrent updates
 * @param requireEndpointMatch whether service-ID requests must match a declared endpoint path and method
 */
public record ServiceRegistration(
        String serviceId,
        String displayName,
        URI baseUrl,
        String routePrefix,
        EndpointVisibility defaultVisibility,
        boolean defaultAuthRequired,
        List<VisibilityRule> visibilityRules,
        List<EndpointConfig> endpoints,
        Optional<ServiceAccessConfig> accessConfig,
        Optional<CorsConfig> corsConfig,
        Optional<ServicePermissionPolicy> permissionPolicy,
        Optional<ServiceRateLimitConfig> rateLimitConfig,
        Optional<ServiceSamplingConfig> samplingConfig,
        Optional<ServiceSecurityHeadersConfig> securityHeadersConfig,
        Optional<ServiceTimeoutConfig> timeoutConfig,
        long version,
        boolean requireEndpointMatch,
        Optional<LifecycleConfig> lifecycle) {
    public ServiceRegistration(
            String serviceId,
            String displayName,
            URI baseUrl,
            String routePrefix,
            EndpointVisibility defaultVisibility,
            boolean defaultAuthRequired,
            List<VisibilityRule> visibilityRules,
            List<EndpointConfig> endpoints,
            Optional<ServiceAccessConfig> accessConfig,
            Optional<CorsConfig> corsConfig,
            Optional<ServicePermissionPolicy> permissionPolicy,
            Optional<ServiceRateLimitConfig> rateLimitConfig,
            Optional<ServiceSamplingConfig> samplingConfig,
            Optional<ServiceSecurityHeadersConfig> securityHeadersConfig,
            Optional<ServiceTimeoutConfig> timeoutConfig,
            long version,
            boolean requireEndpointMatch) {
        this(
                serviceId,
                displayName,
                baseUrl,
                routePrefix,
                defaultVisibility,
                defaultAuthRequired,
                visibilityRules,
                endpoints,
                accessConfig,
                corsConfig,
                permissionPolicy,
                rateLimitConfig,
                samplingConfig,
                securityHeadersConfig,
                timeoutConfig,
                version,
                requireEndpointMatch,
                Optional.empty());
    }

    public ServiceRegistration {
        lifecycle = lifecycle == null ? Optional.empty() : lifecycle;
        if (serviceId == null || serviceId.isBlank()) {
            throw new IllegalArgumentException("Service ID cannot be null or blank");
        }
        if (displayName == null || displayName.isBlank()) {
            throw new IllegalArgumentException("Display name cannot be null or blank");
        }
        if (baseUrl == null) {
            throw new IllegalArgumentException("Base URL cannot be null");
        }
        if (routePrefix == null || routePrefix.isBlank()) {
            routePrefix = "/" + serviceId;
        }
        if (defaultVisibility == null) {
            defaultVisibility = EndpointVisibility.PRIVATE;
        }
        if (visibilityRules == null) {
            visibilityRules = List.of();
        }
        if (endpoints == null) {
            endpoints = List.of();
        }
        if (accessConfig == null) {
            accessConfig = Optional.empty();
        }
        if (corsConfig == null) {
            corsConfig = Optional.empty();
        }
        if (permissionPolicy == null) {
            permissionPolicy = Optional.empty();
        }
        if (rateLimitConfig == null) {
            rateLimitConfig = Optional.empty();
        }
        if (samplingConfig == null) {
            samplingConfig = Optional.empty();
        }
        if (securityHeadersConfig == null) {
            securityHeadersConfig = Optional.empty();
        }
        if (timeoutConfig == null) {
            timeoutConfig = Optional.empty();
        }
        final var serviceLifecycle = lifecycle.orElse(LifecycleConfig.EMPTY);
        for (final var endpoint : endpoints) {
            final var endpointLifecycle = endpoint.lifecycle().orElse(LifecycleConfig.EMPTY);
            endpointLifecycle.validateWithin(serviceLifecycle);
            endpointLifecycle.inherit(serviceLifecycle);
        }
        if (version < 0) {
            version = 1;
        }
    }

    /**
     * Create a new ServiceRegistration with an incremented version.
     */
    public ServiceRegistration withIncrementedVersion() {
        return new ServiceRegistration(
                serviceId,
                displayName,
                baseUrl,
                routePrefix,
                defaultVisibility,
                defaultAuthRequired,
                visibilityRules,
                endpoints,
                accessConfig,
                corsConfig,
                permissionPolicy,
                rateLimitConfig,
                samplingConfig,
                securityHeadersConfig,
                timeoutConfig,
                version + 1,
                requireEndpointMatch,
                lifecycle);
    }

    /**
     * Create a new ServiceRegistration with the given permission policy.
     */
    public ServiceRegistration withPermissionPolicy(ServicePermissionPolicy policy) {
        return new ServiceRegistration(
                serviceId,
                displayName,
                baseUrl,
                routePrefix,
                defaultVisibility,
                defaultAuthRequired,
                visibilityRules,
                endpoints,
                accessConfig,
                corsConfig,
                Optional.ofNullable(policy),
                rateLimitConfig,
                samplingConfig,
                securityHeadersConfig,
                timeoutConfig,
                version,
                requireEndpointMatch,
                lifecycle);
    }

    /**
     * Create a new ServiceRegistration with the given rate limit config.
     */
    public ServiceRegistration withRateLimitConfig(ServiceRateLimitConfig config) {
        return new ServiceRegistration(
                serviceId,
                displayName,
                baseUrl,
                routePrefix,
                defaultVisibility,
                defaultAuthRequired,
                visibilityRules,
                endpoints,
                accessConfig,
                corsConfig,
                permissionPolicy,
                Optional.ofNullable(config),
                samplingConfig,
                securityHeadersConfig,
                timeoutConfig,
                version,
                requireEndpointMatch,
                lifecycle);
    }

    /**
     * Create a new ServiceRegistration with the given sampling config.
     */
    public ServiceRegistration withSamplingConfig(ServiceSamplingConfig config) {
        return new ServiceRegistration(
                serviceId,
                displayName,
                baseUrl,
                routePrefix,
                defaultVisibility,
                defaultAuthRequired,
                visibilityRules,
                endpoints,
                accessConfig,
                corsConfig,
                permissionPolicy,
                rateLimitConfig,
                Optional.ofNullable(config),
                securityHeadersConfig,
                timeoutConfig,
                version,
                requireEndpointMatch,
                lifecycle);
    }

    /**
     * Create a new ServiceRegistration with the given security headers config.
     */
    public ServiceRegistration withSecurityHeadersConfig(ServiceSecurityHeadersConfig config) {
        return new ServiceRegistration(
                serviceId,
                displayName,
                baseUrl,
                routePrefix,
                defaultVisibility,
                defaultAuthRequired,
                visibilityRules,
                endpoints,
                accessConfig,
                corsConfig,
                permissionPolicy,
                rateLimitConfig,
                samplingConfig,
                Optional.ofNullable(config),
                timeoutConfig,
                version,
                requireEndpointMatch,
                lifecycle);
    }

    /**
     * Create a new ServiceRegistration with the given timeout config.
     */
    public ServiceRegistration withTimeoutConfig(ServiceTimeoutConfig config) {
        return new ServiceRegistration(
                serviceId,
                displayName,
                baseUrl,
                routePrefix,
                defaultVisibility,
                defaultAuthRequired,
                visibilityRules,
                endpoints,
                accessConfig,
                corsConfig,
                permissionPolicy,
                rateLimitConfig,
                samplingConfig,
                securityHeadersConfig,
                Optional.ofNullable(config),
                version,
                requireEndpointMatch,
                lifecycle);
    }

    /**
     * Find a route matching the given path and method within this service's
     * endpoints.
     *
     * @param path   the request path to match
     * @param method the HTTP method
     * @return Optional containing the RouteMatch if found
     */
    public Optional<RouteMatch> findRoute(String path, String method) {
        final var normalizedPath = normalizePath(path);
        final var upperMethod = method.toUpperCase();
        return routeIndex().findMatch(this, normalizedPath, upperMethod);
    }

    private String normalizePath(String path) {
        if (path == null || path.isEmpty()) {
            return "/";
        }
        if (!path.startsWith("/")) {
            return "/" + path;
        }
        return path;
    }

    private RouteIndex routeIndex() {
        return RouteIndex.build(endpoints);
    }

    public static Builder builder(String serviceId) {
        return new Builder(serviceId);
    }

    public static class Builder {
        private final String serviceId;
        private String displayName;
        private URI baseUrl;
        private String routePrefix;
        private EndpointVisibility defaultVisibility;
        private boolean defaultAuthRequired = true;
        private List<VisibilityRule> visibilityRules = List.of();
        private List<EndpointConfig> endpoints = List.of();
        private ServiceAccessConfig accessConfig;
        private CorsConfig corsConfig;
        private ServicePermissionPolicy permissionPolicy;
        private ServiceRateLimitConfig rateLimitConfig;
        private ServiceSamplingConfig samplingConfig;
        private ServiceSecurityHeadersConfig securityHeadersConfig;
        private ServiceTimeoutConfig timeoutConfig;
        private long version = 1;
        private boolean requireEndpointMatch;
        private LifecycleConfig lifecycle;

        private Builder(String serviceId) {
            this.serviceId = serviceId;
        }

        public Builder displayName(String displayName) {
            this.displayName = displayName;
            return this;
        }

        public Builder baseUrl(URI baseUrl) {
            this.baseUrl = baseUrl;
            return this;
        }

        public Builder baseUrl(String baseUrl) {
            this.baseUrl = URI.create(baseUrl);
            return this;
        }

        public Builder routePrefix(String routePrefix) {
            this.routePrefix = routePrefix;
            return this;
        }

        public Builder defaultVisibility(EndpointVisibility defaultVisibility) {
            this.defaultVisibility = defaultVisibility;
            return this;
        }

        public Builder defaultAuthRequired(boolean defaultAuthRequired) {
            this.defaultAuthRequired = defaultAuthRequired;
            return this;
        }

        public Builder visibilityRules(List<VisibilityRule> visibilityRules) {
            this.visibilityRules = visibilityRules;
            return this;
        }

        public Builder endpoints(List<EndpointConfig> endpoints) {
            this.endpoints = endpoints;
            return this;
        }

        public Builder accessConfig(ServiceAccessConfig accessConfig) {
            this.accessConfig = accessConfig;
            return this;
        }

        public Builder corsConfig(CorsConfig corsConfig) {
            this.corsConfig = corsConfig;
            return this;
        }

        public Builder permissionPolicy(ServicePermissionPolicy permissionPolicy) {
            this.permissionPolicy = permissionPolicy;
            return this;
        }

        public Builder rateLimitConfig(ServiceRateLimitConfig rateLimitConfig) {
            this.rateLimitConfig = rateLimitConfig;
            return this;
        }

        public Builder samplingConfig(ServiceSamplingConfig samplingConfig) {
            this.samplingConfig = samplingConfig;
            return this;
        }

        public Builder securityHeadersConfig(ServiceSecurityHeadersConfig securityHeadersConfig) {
            this.securityHeadersConfig = securityHeadersConfig;
            return this;
        }

        public Builder timeoutConfig(ServiceTimeoutConfig timeoutConfig) {
            this.timeoutConfig = timeoutConfig;
            return this;
        }

        public Builder requireEndpointMatch(boolean requireEndpointMatch) {
            this.requireEndpointMatch = requireEndpointMatch;
            return this;
        }

        public Builder lifecycle(LifecycleConfig lifecycle) {
            this.lifecycle = lifecycle;
            return this;
        }

        public Builder version(long version) {
            this.version = version;
            return this;
        }

        public ServiceRegistration build() {
            return new ServiceRegistration(
                    serviceId,
                    displayName != null ? displayName : serviceId,
                    baseUrl,
                    routePrefix,
                    defaultVisibility,
                    defaultAuthRequired,
                    visibilityRules,
                    endpoints,
                    Optional.ofNullable(accessConfig),
                    Optional.ofNullable(corsConfig),
                    Optional.ofNullable(permissionPolicy),
                    Optional.ofNullable(rateLimitConfig),
                    Optional.ofNullable(samplingConfig),
                    Optional.ofNullable(securityHeadersConfig),
                    Optional.ofNullable(timeoutConfig),
                    version,
                    requireEndpointMatch,
                    Optional.ofNullable(lifecycle));
        }
    }
}
