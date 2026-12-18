import jakarta.persistence.EntityManager;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.search.mapper.orm.Search;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

@Slf4j
@Service
public class OutboxEventService {

    private static final int BATCH_SIZE = 2_000;

    private static final String FIND_EVENTS_QUERY = """
            select e.id
            from org.hibernate.search.mapper.orm.outboxpolling.event.impl.OutboxEvent e
            where e.entityName in :entityNames
            """;

    private static final String DELETE_EVENTS_QUERY = """
            delete from org.hibernate.search.mapper.orm.outboxpolling.event.impl.OutboxEvent e
            where e.id in :ids
            """;

    private final EntityManager entityManager;
    private final TransactionTemplate transactionTemplate;

    public OutboxEventService(
            EntityManager entityManager,
            PlatformTransactionManager transactionManager) {

        this.entityManager = entityManager;

        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    @FunctionalInterface
    public interface ReindexTask {
        // Wait for completion and throw on any indexing failure.
        void run() throws InterruptedException;
    }

    /**
     * Single tenant, full rebuild of the specified types only.
     * Call through the Spring proxy, e.g.
     * service.reindexAndClean(classNames, () -> massIndexer.startAndWait());
     * The task must also check failures reported through the failure handler.
     */
    @Transactional(propagation = Propagation.NEVER)
    public long reindexAndClean(Collection<String> classNames, ReindexTask reindex)
            throws IOException, InterruptedException {
        Objects.requireNonNull(reindex);
        if (classNames == null || classNames.isEmpty()) {
            throw new IllegalArgumentException("Specify the types to reindex");
        }

        Set<String> names = resolveEntityNames(classNames);
        try (Snapshot snapshot = new Snapshot(Files.createTempFile("outbox-", ".bin"))) {
            long count = writeSnapshot(snapshot.path(), names);
            log.info("Captured {} outbox IDs before reindexing", count);
            reindex.run();
            return deleteOutboxEvents(snapshot.path(), count);
        }
    }

    // Page by the database's UUID ordering. Never use an offset on a changing queue.
    private long writeSnapshot(Path path, Set<String> names) throws IOException {
        long count = 0;
        UUID cursor = null;
        try (var out = new DataOutputStream(new BufferedOutputStream(Files.newOutputStream(path)))) {
            while (true) {
                String hql = FIND_EVENTS_QUERY
                        + (cursor == null ? "" : " and e.id > :cursor")
                        + " order by e.id";
                var query = entityManager.createQuery(hql, UUID.class)
                        .setParameter("entityNames", names)
                        .setMaxResults(BATCH_SIZE);
                if (cursor != null) {
                    query.setParameter("cursor", cursor);
                }

                List<UUID> page = query.getResultList();
                for (UUID id : page) {
                    out.writeLong(id.getMostSignificantBits());
                    out.writeLong(id.getLeastSignificantBits());
                }
                count += page.size();
                if (page.size() < BATCH_SIZE) {
                    return count;
                }
                cursor = page.get(page.size() - 1);
            }
        }
    }

    private long deleteOutboxEvents(Path path, long total) throws IOException {
        long startTime = System.nanoTime();
        long deleted = 0;
        List<UUID> batch = new ArrayList<>(BATCH_SIZE);
        try (var in = new DataInputStream(new BufferedInputStream(Files.newInputStream(path)))) {
            for (long processed = 0; processed < total; ) {
                batch.clear();
                int size = (int) Math.min(BATCH_SIZE, total - processed);
                for (int i = 0; i < size; i++) {
                    batch.add(new UUID(in.readLong(), in.readLong()));
                }

                deleted += Objects.requireNonNull(transactionTemplate.execute(status ->
                        entityManager.createQuery(DELETE_EVENTS_QUERY)
                                .setParameter("ids", batch)
                                .executeUpdate()
                ));

                processed += size;
                if (processed % 100_000 == 0 || processed == total) {
                    log.info("Outbox cleanup: {}/{} IDs processed, {} deleted",
                            processed, total, deleted);
                }
            }
        }

        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - startTime);
        log.info("Deleted {} outbox events in {} ms", deleted, elapsed);
        return deleted;
    }

    private record Snapshot(Path path) implements AutoCloseable {
        @Override
        public void close() throws IOException {
            Files.deleteIfExists(path);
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
