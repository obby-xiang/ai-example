package com.example.configmgr.task.service;

import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.task.entity.Task;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.TestPropertySource;

import java.sql.Timestamp;
import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * list_tasks 查询下推：findRecent(limit) 只取当前 owner 按 updatedAt/id 倒序的 Slice，
 * countOwned 独立给出当前 owner 总数，两者都不再全量加载任务表。
 */
@SpringBootTest
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:task-recent-query;DB_CLOSE_DELAY=-1"
})
class TaskRecentQueryTest {

    private static final long TENANT_A = 1L;
    private static final long USER_A = 101L;
    private static final long USER_B = 102L;
    private static final long TENANT_B = 2L;

    @Autowired
    private TaskService taskService;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private RequestContextUtils.SafeCloseable identity;

    @BeforeEach
    void setUp() {
        this.jdbcTemplate.update("DELETE FROM tasks");
        this.identity = RequestContextUtils.useContext(TENANT_A, USER_A);
    }

    @AfterEach
    void tearDown() {
        this.identity.close();
    }

    @Test
    void findRecentAndCountOwnedCoverZeroOneTwentyAndTwentyOneTasks() {
        assertThat(this.taskService.findRecent(20)).isEmpty();
        assertThat(this.taskService.countOwned()).isZero();

        Task first = this.taskService.create(Task.TaskType.EXPORT, "RECENT-1");
        assertThat(this.taskService.findRecent(20)).extracting(Task::getId).containsExactly(first.getId());
        assertThat(this.taskService.countOwned()).isEqualTo(1L);

        for (int i = 2; i <= 20; i++) {
            this.taskService.create(Task.TaskType.EXPORT, "RECENT-" + i);
        }
        assertThat(this.taskService.findRecent(20)).hasSize(20);
        assertThat(this.taskService.countOwned()).isEqualTo(20L);

        Task twentyFirst = this.taskService.create(Task.TaskType.EXPORT, "RECENT-21");
        List<Task> recent = this.taskService.findRecent(20);
        assertThat(recent).hasSize(20);
        assertThat(recent.getFirst().getId()).isEqualTo(twentyFirst.getId());
        assertThat(recent).extracting(Task::getId).doesNotContain(first.getId());
        assertThat(this.taskService.countOwned()).isEqualTo(21L);
        assertThat(this.taskService.findRecent(21)).hasSize(21);
        assertThat(this.taskService.findRecent(0)).isEmpty();
    }

    @Test
    void findRecentOrdersByUpdatedAtDescThenIdDesc() {
        Task first = this.taskService.create(Task.TaskType.EXPORT, "TIE-1");
        Task second = this.taskService.create(Task.TaskType.EXPORT, "TIE-2");
        Task third = this.taskService.create(Task.TaskType.EXPORT, "TIE-3");
        LocalDateTime sameUpdatedAt = LocalDateTime.of(2026, 1, 2, 3, 4, 5);
        this.jdbcTemplate.update("UPDATE tasks SET updated_at = ? WHERE id IN (?, ?, ?)",
                Timestamp.valueOf(sameUpdatedAt), first.getId(), second.getId(), third.getId());

        assertThat(this.taskService.findRecent(10))
                .extracting(Task::getId)
                .containsExactly(third.getId(), second.getId(), first.getId());
    }

    @Test
    void findRecentAndCountOwnedNeverIncludeAnotherOwner() {
        Task mine = this.taskService.create(Task.TaskType.EXPORT, "OWNER-MINE");
        Task sameTenantOtherUser = createAs(TENANT_A, USER_B, "OWNER-OTHER-USER");
        Task otherTenantSameUser = createAs(TENANT_B, USER_A, "OWNER-OTHER-TENANT");
        Task otherTenantOtherUser = createAs(TENANT_B, USER_B, "OWNER-OTHER-BOTH");

        assertThat(this.taskService.findRecent(20))
                .extracting(Task::getId)
                .containsExactly(mine.getId());
        assertThat(this.taskService.countOwned()).isEqualTo(1L);

        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_A, USER_B)) {
            assertThat(this.taskService.findRecent(20))
                    .extracting(Task::getId)
                    .containsExactly(sameTenantOtherUser.getId());
            assertThat(this.taskService.countOwned()).isEqualTo(1L);
        }
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_B, USER_A)) {
            assertThat(this.taskService.findRecent(20))
                    .extracting(Task::getId)
                    .containsExactly(otherTenantSameUser.getId());
            assertThat(this.taskService.countOwned()).isEqualTo(1L);
        }
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(TENANT_B, USER_B)) {
            assertThat(this.taskService.findRecent(20))
                    .extracting(Task::getId)
                    .containsExactly(otherTenantOtherUser.getId());
            assertThat(this.taskService.countOwned()).isEqualTo(1L);
        }
    }

    private Task createAs(long tenantId, long userId, String title) {
        try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(tenantId, userId)) {
            return this.taskService.create(Task.TaskType.EXPORT, title);
        }
    }
}
