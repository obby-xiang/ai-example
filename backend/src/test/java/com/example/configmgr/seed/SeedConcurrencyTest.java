package com.example.configmgr.seed;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:seed-race;DB_CLOSE_DELAY=-1;LOCK_TIMEOUT=60000",
        "spring.jpa.hibernate.ddl-auto=validate"
})
class SeedConcurrencyTest {

    private static final int INSTANCES = 3;

    @Autowired
    private DataSeedRunner dataSeedRunner;

    @Autowired
    private SeedLock seedLock;

    @Autowired
    private SeedStatus seedStatus;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @AfterEach
    void restoreSeededState() {
        if (count("regions") == 0) {
            this.dataSeedRunner.run(null);
        }
    }

    @Test
    void threeInstancesSeedExactlyOnceWithoutUniqueViolations() throws Exception {
        clearSeedTables();
        assertThat(count("regions")).isZero();

        runConcurrent();

        assertSeededState();
        assertThat(duplicateCodes()).as("定义/地区/项目编码不得重复").isZero();
        assertThat(this.seedStatus.stateOf(SeedStatus.Seed.BASE))
                .isIn(SeedStatus.State.DONE, SeedStatus.State.SKIPPED);
        assertThat(this.seedStatus.isReady()).isTrue();
    }

    @Test
    void secondConcurrentWaveSkipsEverything() throws Exception {
        clearSeedTables();
        runConcurrent();
        int definitionsAfterFirstWave = count("config_definitions");
        int rowsAfterFirstWave = count("config_data_rows");
        int regionsAfterFirstWave = count("regions");
        int projectsAfterFirstWave = count("projects");

        runConcurrent();

        assertThat(count("config_definitions")).isEqualTo(definitionsAfterFirstWave);
        assertThat(count("config_data_rows")).isEqualTo(rowsAfterFirstWave);
        assertThat(count("regions")).isEqualTo(regionsAfterFirstWave);
        assertThat(count("projects")).isEqualTo(projectsAfterFirstWave);
        assertSeededState();
        assertThat(duplicateCodes()).isZero();
    }

    @Test
    void seedLockRefusesToRunOutsideTransaction() {
        assertThatThrownBy(() -> this.seedLock.lock(SeedLock.SEED_LOCK))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("within a transaction");
    }

    private void runConcurrent() throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(INSTANCES);
        CyclicBarrier barrier = new CyclicBarrier(INSTANCES);
        try {
            List<Future<Void>> futures = new ArrayList<>();
            for (int i = 0; i < INSTANCES; i++) {
                Callable<Void> task = () -> {
                    barrier.await(30, TimeUnit.SECONDS);
                    this.dataSeedRunner.run(null);
                    return null;
                };
                futures.add(pool.submit(task));
            }
            for (Future<Void> future : futures) {
                future.get(180, TimeUnit.SECONDS);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    private void assertSeededState() {
        assertThat(count("config_definitions")).isEqualTo(27);
        // 当前 seed 源（HtaxCatalog 27 个定义 + HtaxBusinessData.rows 业务行）精确规模：
        // 计税单元等业务行已由 14 扩到 23，仍按精确数量断言（不退化为 >0 或两波比较）。
        assertThat(count("config_data_rows")).isEqualTo(23);
        assertThat(count("regions")).isEqualTo(4);
        assertThat(count("projects")).isEqualTo(7);
    }

    private void clearSeedTables() {
        this.jdbcTemplate.update("DELETE FROM config_data_rows");
        this.jdbcTemplate.update("DELETE FROM config_fields");
        this.jdbcTemplate.update("DELETE FROM config_definitions");
        this.jdbcTemplate.update("DELETE FROM projects");
        this.jdbcTemplate.update("DELETE FROM regions");
    }

    private int count(String table) {
        Integer value = this.jdbcTemplate.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        return value == null ? 0 : value;
    }

    private int duplicateCodes() {
        Integer value = this.jdbcTemplate.queryForObject(
                "SELECT (SELECT COUNT(*) FROM (SELECT code FROM regions GROUP BY code HAVING COUNT(*) > 1) r) "
                        + "+ (SELECT COUNT(*) FROM (SELECT code FROM projects GROUP BY code HAVING COUNT(*) > 1) p) "
                        + "+ (SELECT COUNT(*) FROM (SELECT code FROM config_definitions GROUP BY code HAVING COUNT(*) > 1) d)",
                Integer.class);
        return value == null ? 0 : value;
    }
}
