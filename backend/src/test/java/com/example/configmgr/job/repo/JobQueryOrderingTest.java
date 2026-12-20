package com.example.configmgr.job.repo;

import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.job.entity.ValidationIssue;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.orm.jpa.DataJpaTest;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.test.context.TestPropertySource;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * issues 分页与 diff 读取的排序契约（真实 H2 + 真实 repository）。
 *
 * <p>两者此前都没有排序键：同一查询的多次执行、或翻页时的两次查询，数据库可以按任意物理顺序
 * 返回，于是会出现重复/漏条与 diff 顺序漂移。这里锁住唯一稳定键 {@code id ASC}：
 * 逐页读取合起来必须恰好覆盖全部行，重复读取必须得到同一顺序。
 */
@DataJpaTest
@TestPropertySource(properties = "spring.jpa.hibernate.ddl-auto=create-drop")
class JobQueryOrderingTest {

    private static final long JOB_ID = 41L;

    private static final long OTHER_JOB_ID = 42L;

    private static final long TASK_ID = 7L;

    private static final long OTHER_TASK_ID = 8L;

    @Autowired
    private ValidationIssueRepository issues;

    @Autowired
    private ConfigStagingRowRepository stagingRows;

    @Test
    void issuePagingIsStableByIdAndCoversEveryRowExactlyOnce() {
        List<Long> expected = new ArrayList<>();
        for (int i = 0; i < 7; i++) {
            expected.add(this.issues.saveAndFlush(issue(JOB_ID, "DEF_" + i)).getId());
        }
        this.issues.saveAndFlush(issue(OTHER_JOB_ID, "OTHER_JOB"));

        List<Long> firstWalk = walkIssues();
        assertThat(firstWalk).as("逐页读取必须不重复、不遗漏，且顺序即 id 升序")
                .containsExactlyElementsOf(expected);

        List<Long> secondWalk = walkIssues();
        assertThat(secondWalk).as("重复逐页读取必须得到同一顺序").containsExactlyElementsOf(firstWalk);
    }

    @Test
    void stagingDiffReadsInIdOrderAcrossRepeatedCalls() {
        List<Long> expected = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            expected.add(this.stagingRows.saveAndFlush(stagingRow(TASK_ID, "ROW_" + i)).getId());
        }
        this.stagingRows.saveAndFlush(stagingRow(OTHER_TASK_ID, "OTHER_ROW"));

        List<Long> first = idsOf(this.stagingRows.findByTaskIdAndDefCodeOrderByIdAsc(
                TASK_ID, "SYS_PARAM", PageRequest.of(0, 10)).getContent());
        List<Long> second = idsOf(this.stagingRows.findByTaskIdAndDefCodeOrderByIdAsc(
                TASK_ID, "SYS_PARAM", PageRequest.of(0, 10)).getContent());

        assertThat(first).as("diff 必须按 id 升序返回").containsExactlyElementsOf(expected);
        assertThat(second).as("重复读取 diff 必须得到同一顺序").containsExactlyElementsOf(first);
    }

    @Test
    void retiredRepositoryQueriesAreRemovedFromProductionInterfaces() {
        assertThat(ConfigStagingRowRepository.class.getMethods())
                .extracting(Method::getName)
                .doesNotContain("deleteByTaskIdAndDefCode", "findByTaskIdAndDefCode",
                        "findByTaskIdOrderByIdAsc");
        assertThat(ConfigDataRowRepository.class.getMethods())
                .extracting(Method::getName)
                .doesNotContain("findRowsInScope");
    }

    private List<Long> walkIssues() {
        List<Long> ids = new ArrayList<>();
        for (int page = 0; page < 3; page++) {
            Page<ValidationIssue> slice = this.issues.findByJobIdOrderByIdAsc(JOB_ID, PageRequest.of(page, 3));
            assertThat(slice.getTotalElements()).isEqualTo(7);
            assertThat(slice.getContent()).extracting(ValidationIssue::getId).isSorted();
            slice.forEach(issue -> ids.add(issue.getId()));
        }
        return ids;
    }

    private List<Long> idsOf(List<ConfigStagingRow> rows) {
        return rows.stream().map(ConfigStagingRow::getId).toList();
    }

    private ValidationIssue issue(long jobId, String defCode) {
        ValidationIssue issue = new ValidationIssue();
        issue.setJobId(jobId);
        issue.setDefCode(defCode);
        issue.setSeverity(ValidationIssue.Severity.ERROR);
        issue.setMessage("ordering fixture");
        return issue;
    }

    private ConfigStagingRow stagingRow(long taskId, String rowKey) {
        ConfigStagingRow row = new ConfigStagingRow();
        row.setTaskId(taskId);
        row.setDefCode("SYS_PARAM");
        row.setRowKey(rowKey);
        row.setDataJson("{}");
        return row;
    }
}
