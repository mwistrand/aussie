package aussie.adapter.in.dto;

import java.util.List;

import aussie.core.model.lifecycle.LifecycleConfig;
import aussie.core.model.service.ServiceRegistration;

public record ServiceRegistrationResponse(
        String serviceId,
        String displayName,
        String baseUrl,
        String routePrefix,
        String defaultVisibility,
        Boolean defaultAuthRequired,
        List<VisibilityRuleDto> visibilityRules,
        List<EndpointConfigDto> endpoints,
        ServiceAccessConfigDto accessConfig,
        CorsConfigDto cors,
        ServicePermissionPolicyDto permissionPolicy,
        ServiceRateLimitConfigDto rateLimitConfig,
        ServiceTimeoutConfigDto timeoutConfig,
        Long version,
        boolean requireEndpointMatch,
        LifecycleConfig lifecycle) {
    public ServiceRegistrationResponse(
            String serviceId,
            String displayName,
            String baseUrl,
            String routePrefix,
            String defaultVisibility,
            Boolean defaultAuthRequired,
            List<VisibilityRuleDto> visibilityRules,
            List<EndpointConfigDto> endpoints,
            ServiceAccessConfigDto accessConfig,
            CorsConfigDto cors,
            ServicePermissionPolicyDto permissionPolicy,
            ServiceRateLimitConfigDto rateLimitConfig,
            ServiceTimeoutConfigDto timeoutConfig,
            Long version,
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
                cors,
                permissionPolicy,
                rateLimitConfig,
                timeoutConfig,
                version,
                requireEndpointMatch,
                null);
    }

    public static ServiceRegistrationResponse fromModel(ServiceRegistration model) {
        var visibilityRuleDtos = model.visibilityRules().isEmpty()
                ? null
                : model.visibilityRules().stream()
                        .map(VisibilityRuleDto::fromModel)
                        .toList();

        var endpointDtos = model.endpoints().isEmpty()
                ? null
                : model.endpoints().stream().map(EndpointConfigDto::fromModel).toList();

        var accessConfigDto =
                model.accessConfig().map(ServiceAccessConfigDto::fromModel).orElse(null);

        var corsConfigDto = model.corsConfig().map(CorsConfigDto::fromModel).orElse(null);

        var permissionPolicyDto = model.permissionPolicy()
                .map(ServicePermissionPolicyDto::fromModel)
                .orElse(null);

        var rateLimitConfigDto = model.rateLimitConfig()
                .map(ServiceRateLimitConfigDto::fromModel)
                .orElse(null);

        var timeoutConfigDto =
                model.timeoutConfig().map(ServiceTimeoutConfigDto::fromModel).orElse(null);

        return new ServiceRegistrationResponse(
                model.serviceId(),
                model.displayName(),
                model.baseUrl().toString(),
                model.routePrefix(),
                model.defaultVisibility().name(),
                model.defaultAuthRequired(),
                visibilityRuleDtos,
                endpointDtos,
                accessConfigDto,
                corsConfigDto,
                permissionPolicyDto,
                rateLimitConfigDto,
                timeoutConfigDto,
                model.version(),
                model.requireEndpointMatch(),
                model.lifecycle().orElse(null));
    }
}
