import jakarta.persistence.EntityManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.search.mapper.orm.Search;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * SQL Server, single tenant. Use the same database as Hibernate Search.
 * Adjust the physical outbox table and column names to your naming strategy.
 * One dedicated connection stays open throughout the rebuild for the local
 * temporary table. Reserve additional pool capacity for the mass indexer.
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class OutboxEventService {

    private static final int BATCH_SIZE = 2_000;

    // Create in session scope, outside the prepared statement used to populate it.
    // Copy the actual ID column type, including binary UUID mappings.
    private static final String CREATE_SNAPSHOT = """
            SELECT TOP (0) CAST(0 AS bigint) AS seq, e.id AS event_id
            INTO #outbox_snapshot
            FROM HSEARCH_OUTBOX_EVENT AS e
            """;

    private static final String CAPTURE_IDS = """
            INSERT INTO #outbox_snapshot (seq, event_id)
            SELECT ROW_NUMBER() OVER (ORDER BY e.id), e.id
            FROM HSEARCH_OUTBOX_EVENT AS e
            WHERE e.entityName IN (%s)
            """;

    private static final String DELETE_BATCH = """
            DELETE e
            FROM HSEARCH_OUTBOX_EVENT AS e
            JOIN #outbox_snapshot AS s ON s.event_id = e.id
            WHERE s.seq > ? AND s.seq <= ?
            """;

    private final DataSource dataSource;
    private final EntityManager entityManager;

    @FunctionalInterface
    public interface ReindexTask {
        // Wait for completion and throw on any failure, including reported indexing errors.
        void run() throws InterruptedException;
    }

    /**
     * Call through the Spring proxy. The task must fully rebuild the specified types.
     * Each DELETE commits independently via JDBC auto-commit.
     */
    @Transactional(propagation = Propagation.NEVER)
    public long reindexAndClean(Collection<String> classNames, ReindexTask reindex)
            throws SQLException, InterruptedException {
        Objects.requireNonNull(reindex);
        if (classNames == null || classNames.isEmpty()) {
            throw new IllegalArgumentException("Specify the types to reindex");
        }

        Set<String> names = resolveEntityNames(classNames);
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            // This is a dedicated connection outside any Spring transaction.
            if (!connection.getAutoCommit()) {
                connection.setAutoCommit(true);
            }
            statement.execute(CREATE_SNAPSHOT);
            try (Snapshot snapshot = new Snapshot(statement)) {
                long count = captureIds(connection, names);
                log.info("Captured {} outbox IDs before reindexing", count);
                reindex.run();
                return deleteOutboxEvents(connection, count);
            }
        }
    }

    private long captureIds(Connection connection, Set<String> names) throws SQLException {
        String placeholders = String.join(", ", Collections.nCopies(names.size(), "?"));
        try (PreparedStatement insert = connection.prepareStatement(CAPTURE_IDS.formatted(placeholders))) {
            int index = 1;
            for (String name : names) {
                insert.setString(index++, name);
            }
            insert.execute();
        }

        try (Statement statement = connection.createStatement()) {
            statement.execute("CREATE UNIQUE CLUSTERED INDEX ix_snapshot_seq ON #outbox_snapshot(seq)");
            try (var result = statement.executeQuery("SELECT COUNT_BIG(*) FROM #outbox_snapshot")) {
                result.next();
                return result.getLong(1);
            }
        }
    }

    private long deleteOutboxEvents(Connection connection, long total)
            throws SQLException, InterruptedException {
        long startTime = System.nanoTime();
        long deleted = 0;
        try (PreparedStatement delete = connection.prepareStatement(DELETE_BATCH)) {
            for (long offset = 0; offset < total; offset += BATCH_SIZE) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Outbox cleanup interrupted");
                }
                long end = Math.min(offset + BATCH_SIZE, total);
                delete.setLong(1, offset);
                delete.setLong(2, end);
                deleted += delete.executeUpdate();

                // Agents may already have processed every ID in a given range.
                if (end % 100_000 == 0 || end == total) {
                    log.info("Outbox cleanup: {}/{} IDs processed, {} deleted", end, total, deleted);
                }
            }
        }
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startTime);
        log.info("Deleted {} outbox events in {} ms", deleted, elapsed);
        return deleted;
    }

    private record Snapshot(Statement statement) implements AutoCloseable {
        @Override
        public void close() throws SQLException {
            statement.execute("DROP TABLE #outbox_snapshot");
        }
    }

    private Set<String> resolveEntityNames(Collection<String> classNames) {
        var indexedEntities = Search.mapping(
                entityManager.getEntityManagerFactory()
        ).allIndexedEntities();

        Set<String> entityNames = new HashSet<>();

        for (String className : classNames) {
            var matches = indexedEntities.stream()
                    .filter(entity ->
                            entity.javaClass().getName().equals(className)
                            || entity.javaClass().getSimpleName().equals(className))
                    .toList();

            if (matches.size() != 1) {
                throw new IllegalArgumentException(
                        "Unknown or ambiguous indexed class: " + className
                );
            }

            entityNames.add(matches.get(0).jpaName());
        }

        return entityNames;
    }
}
