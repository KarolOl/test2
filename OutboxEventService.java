import jakarta.persistence.EntityManager;
import lombok.extern.slf4j.Slf4j;
import org.hibernate.search.mapper.orm.Search;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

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
        this.transactionTemplate.setPropagationBehavior(
                TransactionDefinition.PROPAGATION_REQUIRES_NEW
        );
    }

    public List<UUID> findOutboxEventIds(Collection<String> classNames) {
        if (classNames == null || classNames.isEmpty()) {
            return List.of();
        }

        Set<String> entityNames = resolveEntityNames(classNames);

        return entityManager.createQuery(FIND_EVENTS_QUERY, UUID.class)
                .setParameter("entityNames", entityNames)
                .getResultList();
    }

    public long deleteOutboxEvents(List<UUID> eventIds) {
        if (eventIds == null || eventIds.isEmpty()) {
            return 0;
        }

        long startTime = System.nanoTime();
        long deleted = 0;
        int total = eventIds.size();

        log.info("Starting deletion of {} outbox events", total);

        for (int i = 0; i < total; i += BATCH_SIZE) {

            int end = Math.min(i + BATCH_SIZE, total);
            List<UUID> batch = eventIds.subList(i, end);

            int batchDeleted = Objects.requireNonNull(
                    transactionTemplate.execute(status ->
                            entityManager.createQuery(DELETE_EVENTS_QUERY)
                                    .setParameter("ids", batch)
                                    .executeUpdate()
                    )
            );

            deleted += batchDeleted;

            if (end % 100_000 == 0 || end == total) {
                log.info(
                        "Outbox cleanup progress: {}/{} ({}%), deleted: {}",
                        end,
                        total,
                        end * 100L / total,
                        deleted
                );
            }
        }

        long elapsed = TimeUnit.NANOSECONDS.toMillis(
                System.nanoTime() - startTime
        );

        log.info("Deleted {} outbox events in {} ms", deleted, elapsed);

        return deleted;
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
