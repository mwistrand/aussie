package aussie.core.model.lifecycle;

import java.net.URI;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/** Lifecycle dates are ISO-8601 datetimes with an explicit UTC offset. */
public record LifecycleConfig(String deprecation, String sunset, String documentation) {
    public static final LifecycleConfig EMPTY = new LifecycleConfig(null, null, null);
    private static final DateTimeFormatter HTTP_DATE = DateTimeFormatter.ofPattern(
                    "EEE, dd MMM uuuu HH:mm:ss 'GMT'", Locale.US)
            .withZone(ZoneOffset.UTC);

    public LifecycleConfig {
        final var deprecatedAt = parse(deprecation);
        final var sunsetAt = parse(sunset);
        if (deprecatedAt != null && sunsetAt != null && sunsetAt.isBefore(deprecatedAt)) {
            throw new IllegalArgumentException("lifecycle.sunset must not precede lifecycle.deprecation");
        }
        if (documentation != null) {
            final var uri = URI.create(documentation);
            if ((!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme()))
                    || uri.getHost() == null
                    || uri.getRawUserInfo() != null
                    || documentation.chars().anyMatch(c -> c <= 32 || c == 127 || c == '<' || c == '>' || c == '"')) {
                throw new IllegalArgumentException("lifecycle.documentation must be an absolute HTTP(S) URL");
            }
            documentation = uri.toASCIIString();
        }
    }

    private static Instant parse(String value) {
        if (value == null) {
            return null;
        }
        try {
            return OffsetDateTime.parse(value).toInstant();
        } catch (java.time.DateTimeException e) {
            throw new IllegalArgumentException("Lifecycle dates must be ISO-8601 datetimes with a UTC offset", e);
        }
    }

    public LifecycleConfig inherit(LifecycleConfig service) {
        return new LifecycleConfig(
                deprecation != null ? deprecation : service.deprecation,
                sunset != null ? sunset : service.sunset,
                documentation != null ? documentation : service.documentation);
    }

    public void validateWithin(LifecycleConfig service) {
        validateDeadline(deprecation, service.deprecation, "deprecation");
        validateDeadline(sunset, service.sunset, "sunset");
        validateDeadline(deprecation, service.sunset, "deprecation");
    }

    private static void validateDeadline(String endpoint, String service, String field) {
        if (endpoint != null && service != null && parse(endpoint).isAfter(parse(service))) {
            throw new IllegalArgumentException(
                    "Endpoint lifecycle." + field + " must not be after the service lifecycle deadline");
        }
    }

    public boolean isSunset(Instant now) {
        return sunset != null && !now.isBefore(parse(sunset));
    }

    /** RFC 9745 structured date, RFC 8594 HTTP date, and RFC 8288 links. */
    public Map<String, String> headers() {
        final var headers = new LinkedHashMap<String, String>();
        if (deprecation != null) {
            headers.put("Deprecation", "@" + parse(deprecation).getEpochSecond());
        }
        if (sunset != null) {
            headers.put("Sunset", HTTP_DATE.format(parse(sunset)));
        }
        if (documentation != null) {
            final var relation = deprecation != null && sunset != null
                    ? "deprecation sunset"
                    : sunset != null ? "sunset" : "deprecation";
            headers.put("Link", "<" + documentation + ">; rel=\"" + relation + "\"");
        }
        return headers;
    }
}
