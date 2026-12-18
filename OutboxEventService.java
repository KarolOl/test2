import jakarta.persistence.EntityManager;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.search.mapper.orm.Search;
import org.springframework.jdbc.core.namedparam.MapSqlParameterSource;
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Collection;
import java.util.HashSet;
import java.util.Objects;
import java.util.Set;

/**
 * SQL Server, single tenant. Match the physical table and column names to your schema.
 * The JDBC template and transaction manager must use the same DataSource.
 * Run only for a full purge and rebuild of the specified types. If the job fails
 * after any batch commits, retry the full rebuild even if the outbox is empty.
 */
@Slf4j
@Service
public class OutboxEventService {
    private static final int BATCH_SIZE = 2_000;
    private static final String COUNT = """
            SELECT COUNT_BIG(*) FROM HSEARCH_OUTBOX_EVENT
            WHERE entityName IN (:names)
            """;
    private static final String DELETE_BATCH = """
            DELETE TOP (:limit) FROM HSEARCH_OUTBOX_EVENT
            WHERE entityName IN (:names)
            """;

    private final EntityManager entityManager;
    private final NamedParameterJdbcTemplate jdbc;
    private final TransactionTemplate transaction;

    public OutboxEventService(EntityManager entityManager, NamedParameterJdbcTemplate jdbc,
                              PlatformTransactionManager transactionManager) {
        this.entityManager = entityManager;
        this.jdbc = jdbc;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    @FunctionalInterface
    public interface ReindexTask {
        void run() throws InterruptedException;
    }

    // Invoke through the Spring proxy. Validate the rebuild plan before calling.
    @Transactional(propagation = Propagation.NEVER)
    public long cleanThenReindex(Collection<String> classNames, ReindexTask reindex)
            throws InterruptedException {
        Objects.requireNonNull(reindex);
        if (classNames == null || classNames.isEmpty()) {
            throw new IllegalArgumentException("Specify the types to reindex");
        }

        var params = new MapSqlParameterSource("names", resolveEntityNames(classNames));
        // Bound the loop under concurrent writes. This count does not identify individual events.
        long budget = Objects.requireNonNull(jdbc.queryForObject(COUNT, params, Long.class));
        long deleted = 0;
        try {
            while (deleted < budget) {
                if (Thread.currentThread().isInterrupted()) {
                    throw new InterruptedException("Outbox cleanup interrupted");
                }
                int limit = (int) Math.min(BATCH_SIZE, budget - deleted);
                params.addValue("limit", limit);
                int rows = Objects.requireNonNull(transaction.execute(
                        status -> jdbc.update(DELETE_BATCH, params)));
                deleted += rows;
                if (rows < limit) {
                    break;
                }
                if (deleted % 100_000 == 0) {
                    log.info("Deleted {} of up to {} outbox events", deleted, budget);
                }
            }
            log.info("Deleted {} outbox events, starting full rebuild", deleted);
            reindex.run();
            return deleted;
        } catch (RuntimeException | InterruptedException failure) {
            log.error("Outbox cleanup or rebuild failed. Retry the full rebuild for {}", classNames, failure);
            throw failure;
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
