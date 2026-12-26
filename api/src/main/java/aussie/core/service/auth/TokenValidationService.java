package aussie.core.service.auth;

import java.net.URI;
import java.time.DateTimeException;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.inject.Instance;

import io.smallrye.mutiny.Uni;
import org.jboss.logging.Logger;

import aussie.core.config.RouteAuthConfig;
import aussie.core.model.auth.TokenProviderConfig;
import aussie.core.model.auth.TokenValidationResult;
import aussie.core.util.SafeLogging;
import aussie.spi.TokenValidatorProvider;

/**
 * Service that orchestrates token validation across configured providers.
 *
 * <p>
 * Loads provider configurations from application properties and delegates
 * validation to the appropriate {@link TokenValidatorProvider} implementation.
 *
 * <p>
 * After successful signature verification, tokens are checked against
 * the revocation list via {@link TokenRevocationService}.
 */
@ApplicationScoped
public class TokenValidationService {

    private static final Logger LOG = Logger.getLogger(TokenValidationService.class);
    private static final long ALLOWED_ISSUED_AT_SKEW_SECONDS = 30;

    private final List<TokenValidatorProvider> validators;
    private final Map<String, TokenProviderConfig> providerConfigs;
    private final TokenRevocationService revocationService;
    private final boolean enabled;

    public TokenValidationService(
            Instance<TokenValidatorProvider> validatorInstances,
            RouteAuthConfig config,
            TokenRevocationService revocationService) {
        this.validators = validatorInstances.stream()
                .sorted((a, b) -> Integer.compare(b.priority(), a.priority()))
                .filter(TokenValidatorProvider::isAvailable)
                .toList();
        this.enabled = config.enabled();
        this.providerConfigs = new ConcurrentHashMap<>();
        this.revocationService = revocationService;

        if (enabled) {
            loadProviderConfigs(config);
            LOG.infov(
                    "TokenValidationService initialized with {0} validators and {1} providers",
                    validators.size(), providerConfigs.size());
        }
    }

    private void loadProviderConfigs(RouteAuthConfig config) {
        for (var entry : config.providers().entrySet()) {
            String providerId = entry.getKey();
            var props = entry.getValue();

            if (props.audiences() == null || props.audiences().isEmpty()) {
                throw new IllegalStateException(String.format(
                        "Token provider '%s' has no audiences configured. Set "
                                + "aussie.auth.route-auth.providers.%s.audiences=<expected-aud> "
                                + "or remove the provider.",
                        providerId, providerId));
            }
            if (props.allowedAlgorithms() == null || props.allowedAlgorithms().isEmpty()) {
                throw new IllegalStateException(String.format(
                        "Token provider '%s' has no allowed algorithms configured. Set "
                                + "aussie.auth.route-auth.providers.%s.allowed-algorithms=<comma-list>.",
                        providerId, providerId));
            }

            var providerConfig = TokenProviderConfig.builder(providerId, props.issuer(), URI.create(props.jwksUri()))
                    .audiences(props.audiences())
                    .allowedAlgorithms(props.allowedAlgorithms())
                    .claimsMapping(props.claimsMapping())
                    .build();

            providerConfigs.put(providerId, providerConfig);
            LOG.infov("Loaded token provider config: {0}", providerId);
        }
    }

    /**
     * Check if route authentication is enabled.
     */
    public boolean isEnabled() {
        return enabled;
    }

    /**
     * Validate a bearer token against all configured providers.
     *
     * @param token the bearer token (without "Bearer " prefix)
     * @return validation result
     */
    public Uni<TokenValidationResult> validate(String token) {
        return validateToken(token).map(result -> {
            if (result instanceof TokenValidationResult.Valid valid
                    && valid.claims().containsKey("cnf")) {
                return new TokenValidationResult.Invalid("Sender-constrained token requires proof of possession");
            }
            return result;
        });
    }

    /**
     * Verify a token submitted for administrative revocation. The token identifies
     * the credential to revoke and does not authenticate the administrator.
     */
    public Uni<TokenValidationResult> validateForRevocation(String token) {
        return validateToken(token);
    }

    private Uni<TokenValidationResult> validateToken(String token) {
        if (!enabled) {
            return Uni.createFrom().item(new TokenValidationResult.NoToken());
        }

        if (token == null || token.isBlank()) {
            return Uni.createFrom().item(new TokenValidationResult.NoToken());
        }

        if (providerConfigs.isEmpty()) {
            LOG.warn("No token providers configured");
            return Uni.createFrom().item(new TokenValidationResult.Invalid("No token providers configured"));
        }

        // Try each provider config with each validator
        return validateWithProviders(token, providerConfigs.values().stream().toList(), 0);
    }

    private Uni<TokenValidationResult> validateWithProviders(
            String token, List<TokenProviderConfig> configs, int index) {
        if (index >= configs.size()) {
            return Uni.createFrom().item(new TokenValidationResult.Invalid("Token not accepted by any provider"));
        }

        var config = configs.get(index);
        return validateWithValidators(token, config, 0).flatMap(result -> {
            if (result instanceof TokenValidationResult.Valid) {
                return Uni.createFrom().item(result);
            }
            // Try next provider
            return validateWithProviders(token, configs, index + 1);
        });
    }

    private Uni<TokenValidationResult> validateWithValidators(String token, TokenProviderConfig config, int index) {
        if (index >= validators.size()) {
            return Uni.createFrom().item(new TokenValidationResult.Invalid("No validator accepted the token"));
        }

        var validator = validators.get(index);
        return validator.validate(token, config).flatMap(result -> {
            if (result instanceof TokenValidationResult.Valid valid) {
                LOG.debugv("Token validated by {0}", validator.name());
                // Check revocation after successful signature validation
                return checkRevocation(valid);
            }
            // Try next validator
            return validateWithValidators(token, config, index + 1);
        });
    }

    /**
     * Check if a validated token has been revoked.
     *
     * @param valid the validated token result
     * @return the original valid result if not revoked, or Invalid if revoked
     */
    private Uni<TokenValidationResult> checkRevocation(TokenValidationResult.Valid valid) {
        if (!revocationService.isEnabled()) {
            return Uni.createFrom().item(valid);
        }

        final var jti = extractStringClaim(valid.claims(), "jti");
        if (jti == null || jti.isBlank()) {
            return Uni.createFrom().item(new TokenValidationResult.Invalid("Token missing required jti claim"));
        }

        final var issuedAt = extractInstantClaim(valid.claims(), "iat");
        if (issuedAt == null) {
            return Uni.createFrom()
                    .item(new TokenValidationResult.Invalid("Token missing or malformed required iat claim"));
        }
        if (issuedAt.isAfter(Instant.now().plusSeconds(ALLOWED_ISSUED_AT_SKEW_SECONDS))) {
            return Uni.createFrom().item(new TokenValidationResult.Invalid("Token issued-at time is in the future"));
        }

        // Use subject as user ID
        final var userId = valid.subject();
        final var expiresAt = valid.expiresAt();
        return revocationService.isRevoked(jti, userId, issuedAt, expiresAt).map(revoked -> {
            if (revoked) {
                LOG.infov(
                        "Token revoked: jti_hash={0}, subject_hash={1}",
                        SafeLogging.identifier(jti), SafeLogging.identifier(userId));
                return new TokenValidationResult.Invalid("Token has been revoked");
            }
            return valid;
        });
    }

    private String extractStringClaim(Map<String, Object> claims, String name) {
        return claims.get(name) instanceof String value ? value : null;
    }

    private Instant extractInstantClaim(Map<String, Object> claims, String name) {
        final var value = claims.get(name);
        if (value == null) {
            return null;
        }
        try {
            if (value instanceof Number num) {
                // JWT iat/exp are typically seconds since epoch
                return Instant.ofEpochSecond(num.longValue());
            }
            if (value instanceof Instant instant) {
                return instant;
            }
            return Instant.ofEpochSecond(Long.parseLong(value.toString()));
        } catch (DateTimeException | NumberFormatException e) {
            LOG.warnv("Failed to parse {0} claim as Instant: error_type={1}", name, SafeLogging.errorType(e));
            return null;
        }
    }

    /**
     * Get a specific provider configuration by ID.
     */
    public TokenProviderConfig getProviderConfig(String providerId) {
        return providerConfigs.get(providerId);
    }
}
