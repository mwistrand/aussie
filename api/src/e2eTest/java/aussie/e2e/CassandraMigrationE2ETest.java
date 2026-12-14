package aussie.e2e;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.time.Duration;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import com.datastax.oss.driver.api.core.CqlSession;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jdk8.Jdk8Module;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import aussie.adapter.out.storage.cassandra.CassandraMigrationRunner;
import aussie.adapter.out.storage.cassandra.CassandraServiceRegistrationRepository;
import aussie.core.model.service.ServiceRegistration;
import aussie.e2e.support.SuiteContext;

@DisplayName("Cassandra migration compatibility")
final class CassandraMigrationE2ETest {

    @Test
    void publicationBoundaryPersistsAcrossCreatesUpdatesAndLegacyRows() {
        final var ctx = SuiteContext.get();
        final var id = "publication-" + UUID.randomUUID();
        final var timeout = Duration.ofSeconds(10);
        try (var session = session(ctx, "aussie")) {
            final var repository = new CassandraServiceRegistrationRepository(
                    new ObjectMapper().registerModule(new Jdk8Module()), session);
            final var strict = ServiceRegistration.builder(id)
                    .baseUrl("http://demo:3000")
                    .requireEndpointMatch(true)
                    .build();
            try {
                assertTrue(repository
                        .createIfAbsent(strict)
                        .await()
                        .atMost(timeout)
                        .applied());
                assertTrue(repository
                        .findById(id)
                        .await()
                        .atMost(timeout)
                        .orElseThrow()
                        .requireEndpointMatch());
                final var transparent = ServiceRegistration.builder(id)
                        .baseUrl(strict.baseUrl())
                        .version(2)
                        .build();
                assertTrue(repository
                        .replaceIfVersion(transparent, 1)
                        .await()
                        .atMost(timeout)
                        .applied());
                assertFalse(repository
                        .findById(id)
                        .await()
                        .atMost(timeout)
                        .orElseThrow()
                        .requireEndpointMatch());
                assertTrue(repository
                        .replaceIfVersion(strict.withIncrementedVersion().withIncrementedVersion(), 2)
                        .await()
                        .atMost(timeout)
                        .applied());
                assertTrue(repository
                        .findById(id)
                        .await()
                        .atMost(timeout)
                        .orElseThrow()
                        .requireEndpointMatch());
                session.execute(
                        "UPDATE service_registrations SET require_endpoint_match = null WHERE service_id = ?", id);
                assertFalse(repository
                        .findById(id)
                        .await()
                        .atMost(timeout)
                        .orElseThrow()
                        .requireEndpointMatch());
                repository.save(strict).await().atMost(timeout);
                assertTrue(repository
                        .findById(id)
                        .await()
                        .atMost(timeout)
                        .orElseThrow()
                        .requireEndpointMatch());
            } finally {
                repository.delete(id).await().atMost(timeout);
            }
        }
    }

    @Test
    @DisplayName("packaged artifact applies the latest checksummed schema and reruns cleanly")
    void packagedArtifactAppliesLatestSchema() {
        final var ctx = SuiteContext.get();
        try (var session = session(ctx, "aussie")) {
            final var rows = session.execute("SELECT version, status, checksum FROM schema_migrations")
                    .all();
            final var expectedVersions = IntStream.rangeClosed(2, 22).boxed().collect(Collectors.toSet());

            assertEquals(
                    expectedVersions,
                    rows.stream().map(row -> row.getInt("version")).collect(Collectors.toSet()));
            rows.forEach(row -> {
                assertEquals("COMPLETED", row.getString("status"));
                assertNotNull(row.getString("checksum"));
            });
            assertNotNull(session.getMetadata()
                    .getKeyspace("aussie")
                    .orElseThrow()
                    .getTable("service_registrations")
                    .orElseThrow()
                    .getColumn("lifecycle")
                    .orElseThrow());
            assertEquals(0, new CassandraMigrationRunner(session, "aussie").runMigrations());
        }
    }

    @Test
    @DisplayName("the full manifest works with a non-default keyspace")
    void supportsCustomKeyspace() {
        final var ctx = SuiteContext.get();
        final var keyspace = "aussie_e2e_" + UUID.randomUUID().toString().replace("-", "");
        try (var clusterSession = session(ctx, null)) {
            new CassandraMigrationRunner(clusterSession, keyspace).runKeyspaceMigration();
            try (var keyspaceSession = session(ctx, keyspace)) {
                assertEquals(21, new CassandraMigrationRunner(keyspaceSession, keyspace).runMigrations());
                final var versions = keyspaceSession.execute("SELECT version FROM schema_migrations").all().stream()
                        .map(row -> row.getInt("version"))
                        .collect(Collectors.toSet());
                assertEquals(IntStream.rangeClosed(2, 22).boxed().collect(Collectors.toSet()), versions);
            }
        } finally {
            try (var clusterSession = session(ctx, null)) {
                clusterSession.execute("DROP KEYSPACE IF EXISTS " + keyspace);
            }
        }
    }

    private static CqlSession session(SuiteContext ctx, String keyspace) {
        final var builder = CqlSession.builder()
                .addContactPoint(new InetSocketAddress(ctx.cassandraHost(), ctx.cassandraPort()))
                .withLocalDatacenter("datacenter1");
        if (keyspace != null) {
            builder.withKeyspace(keyspace);
        }
        return builder.build();
    }
}
