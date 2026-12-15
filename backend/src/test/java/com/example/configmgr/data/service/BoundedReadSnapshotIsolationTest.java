package com.example.configmgr.data.service;

import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;

@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:bounded-snapshot-isolation;DB_CLOSE_DELAY=-1"
})
class BoundedReadSnapshotIsolationTest {

    private static final String DEF = "SNAP_D";

    @Autowired
    private ConfigDataService configDataService;
    @Autowired
    private ConfigDataRowRepository dataRowRepository;
    @Autowired
    private EntityManager entityManager;
    @Autowired
    private PlatformTransactionManager transactionManager;
    @Autowired
    private JdbcTemplate jdbcTemplate;

    @BeforeEach
    void seed() {
        this.jdbcTemplate.update("DELETE FROM config_data_rows WHERE def_code = ?", DEF);
        insert("k1");
        insert("k2");
        insert("k3");
        insert("k4");
    }

    @Test
    void repeatableReadScanDoesNotSkipDuplicateOrEndEarlyOnConcurrentInsertAndDelete() throws Exception {
        var firstRequest = this.configDataService.findPagedFiltered(DEF, null, null, 0, 10);
        assertThat(firstRequest.getTotalElements()).isEqualTo(4);

        TransactionTemplate reader = new TransactionTemplate(this.transactionManager);
        reader.setIsolationLevel(TransactionDefinition.ISOLATION_REPEATABLE_READ);
        List<String> collected = new ArrayList<>();
        List<Integer> pageSizes = new ArrayList<>();
        List<Long> counts = new ArrayList<>();
        reader.executeWithoutResult(status -> {
            counts.add(countRows());
            List<ConfigDataRow> firstPage = queryPage(0, 2);
            pageSizes.add(firstPage.size());
            firstPage.forEach(row -> collected.add(row.getRowKey()));

            CompletableFuture<Void> writer = CompletableFuture.runAsync(() -> {
                TransactionTemplate tx = new TransactionTemplate(this.transactionManager);
                tx.executeWithoutResult(writerStatus -> {
                    this.jdbcTemplate.update("DELETE FROM config_data_rows WHERE def_code = ? AND row_key = ?",
                            DEF, "k3");
                    insert("k0");
                    insert("k25");
                });
            });
            try {
                writer.get(10, TimeUnit.SECONDS);
            } catch (Exception ex) {
                throw new IllegalStateException("concurrent writer failed", ex);
            }

            counts.add(countRows());
            List<ConfigDataRow> secondPage = queryPage(2, 2);
            pageSizes.add(secondPage.size());
            secondPage.forEach(row -> collected.add(row.getRowKey()));
            List<ConfigDataRow> thirdPage = queryPage(4, 2);
            pageSizes.add(thirdPage.size());
            thirdPage.forEach(row -> collected.add(row.getRowKey()));
            counts.add(countRows());
        });

        assertThat(counts).containsExactly(4L, 4L, 4L);
        assertThat(pageSizes).containsExactly(2, 2, 0);
        assertThat(collected).containsExactly("k1", "k2", "k3", "k4");

        var nextRequest = this.configDataService.findPagedFiltered(DEF, null, null, 0, 10);
        assertThat(nextRequest.getTotalElements()).as("快照不得跨请求复用").isEqualTo(5);
        assertThat(nextRequest.getContent()).extracting(ConfigDataRow::getRowKey)
                .containsExactly("k0", "k1", "k2", "k25", "k4");
    }

    private long countRows() {
        return this.entityManager.createQuery(
                        "SELECT COUNT(r) FROM ConfigDataRow r WHERE r.defCode = :defCode", Long.class)
                .setParameter("defCode", DEF)
                .getSingleResult();
    }

    private List<ConfigDataRow> queryPage(int offset, int limit) {
        return this.entityManager.createQuery(
                        "SELECT r FROM ConfigDataRow r WHERE r.defCode = :defCode ORDER BY r.rowKey",
                        ConfigDataRow.class)
                .setParameter("defCode", DEF)
                .setFirstResult(offset)
                .setMaxResults(limit)
                .getResultList();
    }

    private void insert(String rowKey) {
        ConfigDataRow row = new ConfigDataRow();
        row.setDefCode(DEF);
        row.setScopeType("GLOBAL");
        row.setRowKey(rowKey);
        row.setDataJson("{\"code\":\"" + rowKey + "\"}");
        this.dataRowRepository.save(row);
    }
}
