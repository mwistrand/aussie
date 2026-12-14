package aussie.adapter.in.http;

import java.time.Instant;
import java.util.Optional;

import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import io.quarkus.vertx.web.RouteFilter;
import io.vertx.ext.web.RoutingContext;

import aussie.adapter.in.problem.ProblemDetail;
import aussie.adapter.in.vertx.ProxyErrorWriter;
import aussie.common.context.RouteContextAttributes;
import aussie.core.model.lifecycle.LifecycleConfig;
import aussie.core.model.routing.RouteLookupResult;
import aussie.core.model.routing.RouteMatch;

/** Applies lifecycle policy to resolved HTTP routes and WebSocket handshakes. */
@ApplicationScoped
public class LifecycleFilter {
    private final ProxyErrorWriter errorWriter;
    private final CorsFilter corsFilter;

    @Inject
    public LifecycleFilter(ProxyErrorWriter errorWriter, CorsFilter corsFilter) {
        this.errorWriter = errorWriter;
        this.corsFilter = corsFilter;
    }

    @RouteFilter(103)
    void apply(RoutingContext context) {
        final var lookup = context.get(RouteContextAttributes.LOOKUP);
        if (!(lookup instanceof Optional<?> optional)
                || optional.isEmpty()
                || !(optional.get() instanceof RouteLookupResult route)) {
            context.next();
            return;
        }
        final var service = route.service().lifecycle().orElse(LifecycleConfig.EMPTY);
        final var lifecycle = route instanceof RouteMatch match
                ? match.endpointConfig()
                        .lifecycle()
                        .orElse(LifecycleConfig.EMPTY)
                        .inherit(service)
                : service;
        if (lifecycle.equals(LifecycleConfig.EMPTY)) {
            context.next();
            return;
        }
        final var headers = lifecycle.headers();
        // Apply at commit so upstream headers cannot overwrite configured lifecycle dates.
        context.addHeadersEndHandler(ignored -> headers.forEach((name, value) -> {
            if (name.equals("Link")) {
                context.response().headers().add(name, value);
            } else {
                context.response().putHeader(name, value);
            }
        }));
        if (lifecycle.isSunset(Instant.now())) {
            corsFilter.decorateResponse(context);
            errorWriter.write(
                    context,
                    new ProblemDetail("Gone", 410, "This resource has been sunset"),
                    route.service().serviceId());
            return;
        }
        context.next();
    }
}
