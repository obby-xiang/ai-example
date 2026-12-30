package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.example.configmgr.ai.form.ImportPrepareSubmission;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.job.entity.Job;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class HostLaunchFinalFactFactoryTest {

    private static final Set<String> SENSITIVE_KEYS = Set.of("storageKey", "digest", "sha256", "@Version",
            "version", "reportHash", "launchFactsHash", "preparationHash");

    @Test
    void exportFinalFactCarriesSafeTargetAndCommonConditionsOnce() throws Exception {
        Job job = job(20001L, 10001L, Job.JobType.EXPORT, Job.JobStatus.RUNNING);
        ExportJobInput frozen = new ExportJobInput(10001L, List.of(
                new ExportJobInput.Item("MERP_HTAX_SS_140", conditions(
                        field("taxCalcCommunityCode", "IN", List.of("0031")),
                        field("regionCode", "EQ", "CN-A"))),
                new ExportJobInput.Item("MERP_HTAX_SS_141", conditions(
                        field("taxCalcCommunityCode", "IN", List.of("0031"))))),
                2L, "sha256:abc");
        String arguments = AiJsonUtils.OBJECT_MAPPER.writeValueAsString(Map.of("taskId", "10001",
                "schema", List.of(
                        Map.of("defCode", "MERP_HTAX_SS_140", "defName", "配置甲"),
                        Map.of("defCode", "MERP_HTAX_SS_141", "defName", "配置乙"))));

        HostLaunchFinalFact fact = HostLaunchFinalFactFactory.export(job, frozen, false,
                "计税单元：0031；配置甲 regionCode：CN-A", arguments, false);

        assertThat(new ArrayList<>(fact.target().keySet())).containsExactly("taskId", "jobId", "defCodes",
                "configSummary", "conditions", "conditionSummary");
        assertThat(fact.target())
                .containsEntry("taskId", "10001")
                .containsEntry("jobId", "20001")
                .containsEntry("defCodes", List.of("MERP_HTAX_SS_140", "MERP_HTAX_SS_141"))
                .containsEntry("configSummary", "MERP_HTAX_SS_140（配置甲）、MERP_HTAX_SS_141（配置乙）")
                .containsEntry("conditionSummary", "计税单元：0031；配置甲 regionCode：CN-A");
        assertThat(fact.target().get("conditions")).isEqualTo(conditions(
                field("taxCalcCommunityCode", "IN", List.of("0031")),
                fieldWithDefCode("regionCode", "EQ", "CN-A", "MERP_HTAX_SS_140")));
        assertThat(fact.message())
                .contains("经用户确认，导出作业已创建（作业 #20001），启动返回时状态：RUNNING。")
                .contains("MERP_HTAX_SS_140")
                .contains("计税单元：0031；配置甲 regionCode：CN-A")
                .doesNotContain("对账时状态");
        assertNoSensitiveKeys(fact.target());
        assertThatThrownBy(() -> fact.target().put("other", 1))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void exportReconciledFinalFactUsesReconciliationTimeSemantics() {
        Job job = job(20001L, 10001L, Job.JobType.EXPORT, Job.JobStatus.RUNNING);
        ExportJobInput frozen = new ExportJobInput(10001L,
                List.of(new ExportJobInput.Item("MERP_HTAX_SS_140", Map.of())), 2L, "sha256:abc");

        HostLaunchFinalFact fact = HostLaunchFinalFactFactory.export(job, frozen, false,
                "不筛选（全部数据）", "{\"taskId\":\"10001\"}", true);

        assertThat(fact.message())
                .contains("经用户确认，导出作业已创建（作业 #20001），对账时状态：RUNNING。")
                .doesNotContain("启动返回时状态");
        assertThat(fact.target()).containsEntry("conditionSummary", "不筛选（全部数据）")
                .containsEntry("conditions", conditions());
    }

    @Test
    void failedOrCancelledJobNeverBuildsSuccessFinalFact() {
        ExportJobInput frozen = new ExportJobInput(10001L,
                List.of(new ExportJobInput.Item("MERP_HTAX_SS_140", Map.of())), 2L, "sha256:abc");

        assertThatThrownBy(() -> HostLaunchFinalFactFactory.export(
                job(20001L, 10001L, Job.JobType.EXPORT, Job.JobStatus.FAILED), frozen, false,
                "不筛选（全部数据）", "{\"taskId\":\"10001\"}", false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HostLaunchFinalFactFactory.export(
                job(20001L, 10001L, Job.JobType.EXPORT, Job.JobStatus.CANCELLED), frozen, false,
                "不筛选（全部数据）", "{\"taskId\":\"10001\"}", false))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HostLaunchFinalFactFactory.precheck(
                job(20002L, 10002L, Job.JobType.PRECHECK, Job.JobStatus.FAILED), Map.of(), "{\"taskId\":\"10002\"}",
                false))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void schemaNamesAndSubmissionConversionKeepExactProtocolJsonSemantics() {
        Job exportJob = job(20001L, 10001L, Job.JobType.EXPORT, Job.JobStatus.RUNNING);
        ExportJobInput frozen = new ExportJobInput(10001L,
                List.of(new ExportJobInput.Item("A", Map.of())), 2L, "sha256:abc");
        String arguments = "{\"taskId\":\"10001\",\"schema\":["
                + "{\"defCode\":\" A \",\"defName\":\" 配置甲 \"},"
                + "{\"defCode\":\"A\",\"defName\":\"重复名称\"},"
                + "{\"defCode\":\"B\",\"defName\":\"   \"}]}";

        HostLaunchFinalFact exportFact = HostLaunchFinalFactFactory.export(exportJob, frozen, false,
                "不筛选（全部数据）", arguments, false);

        assertThat(exportFact.target()).containsEntry("configSummary", "A（配置甲）");
        assertThat(exportFact.target().get("defCodes")).isEqualTo(List.of("A"));

        Job precheckJob = job(20002L, 10002L, Job.JobType.PRECHECK, Job.JobStatus.RUNNING);
        ImportPrepareSubmission submission = new ImportPrepareSubmission(" EXCEL ", List.of("A"),
                List.of(new ImportPrepareSubmission.File("upload-1", "A.xlsx", 12L, "xlsx", List.of("A"))),
                List.of(new ImportPrepareSubmission.ServerFile("A", "A.xlsx", "UPLOAD", "secret/key")));
        Map<String, Object> preflight = new LinkedHashMap<>();
        preflight.put("configSummary", "A（配置A）");
        preflight.put("submission", submission.toWhitelistMap());

        HostLaunchFinalFact importFact = HostLaunchFinalFactFactory.precheck(precheckJob, preflight,
                "{\"taskId\":\"10002\"}", false);

        assertThat(importFact.target()).containsEntry("taskId", "10002")
                .containsEntry("jobId", "20002")
                .containsEntry("mode", "EXCEL")
                .containsEntry("defCodes", List.of("A"))
                .containsEntry("configSummary", "A（配置A）")
                .containsEntry("files", List.of(file("upload-1", "A.xlsx", 12, "xlsx", List.of("A"))))
                .containsEntry("serverFiles", List.of(
                        Map.of("defCode", "A", "fileName", "A.xlsx", "fileType", "UPLOAD")));
        assertNoSensitiveKeys(importFact.target());
    }

    @Test
    void exportConditionSummaryPreservesExplicitNoFilterAndDroppedFourState() {
        Job job = job(20001L, 10001L, Job.JobType.EXPORT, Job.JobStatus.PENDING);
        ExportJobInput explicitEmpty = new ExportJobInput(10001L,
                List.of(new ExportJobInput.Item("MERP_HTAX_180", Map.of())), 2L, "sha256:abc");

        HostLaunchFinalFact noFilter = HostLaunchFinalFactFactory.export(job, explicitEmpty, false,
                "不筛选（全部数据）", "{\"taskId\":\"10001\"}", false);
        HostLaunchFinalFact dropped = HostLaunchFinalFactFactory.export(job, explicitEmpty, true,
                "未识别到有效的筛选条件；本次未应用筛选（全部数据）", "{\"taskId\":\"10001\"}", false);

        assertThat(noFilter.target()).containsEntry("conditionSummary", "不筛选（全部数据）")
                .containsEntry("conditions", conditions());
        assertThat(dropped.target())
                .containsEntry("conditionSummary", "未识别到有效的筛选条件；本次未应用筛选（全部数据）")
                .containsEntry("conditions", conditions());
    }

    @Test
    void importFinalFactUsesAuthoritativeExcelSizeAndStripsStorageKey() {
        Job job = job(20002L, 10002L, Job.JobType.PRECHECK, Job.JobStatus.RUNNING);
        ImportPrepareSubmission submission = new ImportPrepareSubmission("EXCEL", List.of("MERP_HTAX_SS_140"),
                List.of(new ImportPrepareSubmission.File("upload-01", "input.xlsx", 12345L, "xlsx",
                        List.of("MERP_HTAX_SS_140"))),
                List.of(new ImportPrepareSubmission.ServerFile("MERP_HTAX_SS_140", "input.xlsx", "UPLOAD",
                        "secret/storage/key")));
        Map<String, Object> preflight = new LinkedHashMap<>();
        preflight.put("configSummary", "MERP_HTAX_SS_140（配置甲）");
        preflight.put("submission", submission.toWhitelistMap());

        HostLaunchFinalFact fact = HostLaunchFinalFactFactory.precheck(job, preflight, "{\"taskId\":\"10002\"}",
                false);

        assertThat(new ArrayList<>(fact.target().keySet())).containsExactly("taskId", "jobId", "mode", "defCodes",
                "configSummary", "files", "serverFiles");
        assertThat(fact.target())
                .containsEntry("taskId", "10002")
                .containsEntry("jobId", "20002")
                .containsEntry("mode", "EXCEL")
                .containsEntry("defCodes", List.of("MERP_HTAX_SS_140"))
                .containsEntry("configSummary", "MERP_HTAX_SS_140（配置甲）");
        assertThat(fact.target().get("files")).isEqualTo(List.of(file("upload-01", "input.xlsx", 12345,
                "xlsx", List.of("MERP_HTAX_SS_140"))));
        assertThat(fact.target().get("serverFiles")).isEqualTo(List.of(
                Map.of("defCode", "MERP_HTAX_SS_140", "fileName", "input.xlsx", "fileType", "UPLOAD")));
        assertThat(fact.message())
                .contains("经用户确认，预检作业已创建（作业 #20002），启动返回时状态：RUNNING。")
                .doesNotContain("对账时状态");
        assertNoSensitiveKeys(fact.target());
    }

    @Test
    void importZipFinalFactOmitsMissingSizeAndAllowsReconciledTimeSemantics() {
        Job job = job(20002L, 10002L, Job.JobType.PRECHECK, Job.JobStatus.COMPLETED);
        ImportPrepareSubmission submission = new ImportPrepareSubmission("ZIP", List.of("A"),
                List.of(new ImportPrepareSubmission.File("upload-zip", "bundle.zip", null, "zip", List.of("A"))),
                List.of(new ImportPrepareSubmission.ServerFile("A", "a.xlsx", "UPLOAD", "hidden-key")));
        Map<String, Object> preflight = new LinkedHashMap<>();
        preflight.put("configSummary", "A（配置A）");
        preflight.put("submission", submission.toWhitelistMap());

        HostLaunchFinalFact fact = HostLaunchFinalFactFactory.precheck(job, preflight, "{\"taskId\":\"10002\"}",
                true);

        assertThat(fact.target().get("files")).isEqualTo(List.of(file("upload-zip", "bundle.zip", null,
                "zip", List.of("A"))));
        assertThat(fact.message())
                .contains("经用户确认，预检作业已创建（作业 #20002），对账时状态：COMPLETED。")
                .doesNotContain("启动返回时状态");
        assertNoSensitiveKeys(fact.target());
    }

    @Test
    void malformedSubmissionOrFinalFactMapIsRejected() {
        Job job = job(20002L, 10002L, Job.JobType.PRECHECK, Job.JobStatus.PENDING);
        Map<String, Object> missingSubmission = new LinkedHashMap<>();

        assertThatThrownBy(() -> HostLaunchFinalFactFactory.precheck(job, missingSubmission,
                "{\"taskId\":\"10002\"}", false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HostLaunchFinalFactFactory.precheck(job,
                Map.of("submission", Map.of("mode", "EXCEL", "unknown", "x")),
                "{\"taskId\":\"10002\"}", false)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HostLaunchFinalFact.fromMap(Map.of("target", Map.of(), "message", "m")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HostLaunchFinalFact.fromMap(Map.of("target", Map.of("taskId", "7"), "message", " ")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HostLaunchFinalFact.fromMap(Map.of("target",
                Map.of("taskId", "7", "storageKey", "secret"), "message", "m")))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> HostLaunchFinalFact.fromMap(Map.of("target", Map.of("taskId", "7"),
                "message", "m", "extra", true))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void schemaRejectsExportExtraMissingAndMalformedBusinessFields() {
        Map<String, Object> valid = validExportMap();

        HostLaunchFinalFact.fromMap(Map.of("target", valid, "message", "ok"));
        Map<String, Object> extra = new LinkedHashMap<>(valid);
        extra.put("evil", "x");
        assertThatThrownBy(() -> HostLaunchFinalFact.fromMap(Map.of("target", extra, "message", "ok")))
                .isInstanceOf(IllegalArgumentException.class);
        for (String required : List.of("taskId", "jobId", "defCodes", "configSummary", "conditions",
                "conditionSummary")) {
            Map<String, Object> missing = new LinkedHashMap<>(valid);
            missing.remove(required);
            assertThatThrownBy(() -> HostLaunchFinalFact.fromMap(Map.of("target", missing, "message", "ok")))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        Map<String, Object> wrongType = new LinkedHashMap<>(valid);
        wrongType.put("defCodes", "MERP_HTAX_SS_140");
        assertThatThrownBy(() -> HostLaunchFinalFact.fromMap(Map.of("target", wrongType, "message", "ok")))
                .isInstanceOf(IllegalArgumentException.class);

        Map<String, Object> nestedExtra = new LinkedHashMap<>(valid);
        nestedExtra.put("conditions", Map.of("fields", List.of(Map.of("fieldCode", "regionCode",
                "operator", "EQ", "value", "CN-A", "defCode", "MERP_HTAX_SS_140", "evil", "x"))));
        assertThatThrownBy(() -> HostLaunchFinalFact.fromMap(Map.of("target", nestedExtra, "message", "ok")))
                .isInstanceOf(IllegalArgumentException.class);

        Map<String, Object> commonWithDefCode = new LinkedHashMap<>(valid);
        commonWithDefCode.put("conditions", conditions(fieldWithDefCode("taxCalcCommunityCode", "IN",
                List.of("0031"), "MERP_HTAX_SS_140")));
        assertThatThrownBy(() -> HostLaunchFinalFact.fromMap(Map.of("target", commonWithDefCode, "message", "ok")))
                .isInstanceOf(IllegalArgumentException.class);

        Map<String, Object> dedicatedWithoutDefCode = new LinkedHashMap<>(valid);
        dedicatedWithoutDefCode.put("conditions", conditions(field("regionCode", "EQ", "CN-A")));
        assertThatThrownBy(() -> HostLaunchFinalFact.fromMap(Map.of("target", dedicatedWithoutDefCode, "message", "ok")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void schemaRejectsImportExtraMissingAndMalformedNestedFields() {
        Map<String, Object> valid = validImportMap();
        HostLaunchFinalFact.fromMap(Map.of("target", valid, "message", "ok"));

        Map<String, Object> extra = new LinkedHashMap<>(valid);
        extra.put("evil", "x");
        assertThatThrownBy(() -> HostLaunchFinalFact.fromMap(Map.of("target", extra, "message", "ok")))
                .isInstanceOf(IllegalArgumentException.class);
        for (String required : List.of("taskId", "jobId", "mode", "defCodes", "configSummary", "files",
                "serverFiles")) {
            Map<String, Object> missing = new LinkedHashMap<>(valid);
            missing.remove(required);
            assertThatThrownBy(() -> HostLaunchFinalFact.fromMap(Map.of("target", missing, "message", "ok")))
                    .isInstanceOf(IllegalArgumentException.class);
        }
        Map<String, Object> fileExtra = new LinkedHashMap<>(valid);
        Map<String, Object> badFile = new LinkedHashMap<>(importFileMap());
        badFile.put("storageKey", "secret");
        fileExtra.put("files", List.of(badFile));
        assertThatThrownBy(() -> HostLaunchFinalFact.fromMap(Map.of("target", fileExtra, "message", "ok")))
                .isInstanceOf(IllegalArgumentException.class);
        Map<String, Object> fileWrongSize = new LinkedHashMap<>(valid);
        Map<String, Object> negativeSize = importFileMap();
        negativeSize.put("size", -1);
        fileWrongSize.put("files", List.of(negativeSize));
        assertThatThrownBy(() -> HostLaunchFinalFact.fromMap(Map.of("target", fileWrongSize, "message", "ok")))
                .isInstanceOf(IllegalArgumentException.class);
        Map<String, Object> serverExtra = new LinkedHashMap<>(valid);
        Map<String, Object> badServerFile = new LinkedHashMap<>(importServerFileMap());
        badServerFile.put("storageKey", "secret");
        serverExtra.put("serverFiles", List.of(badServerFile));
        assertThatThrownBy(() -> HostLaunchFinalFact.fromMap(Map.of("target", serverExtra, "message", "ok")))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void factoryRejectsDuplicateCoveredDefCodesAndNormalizesTrimmedMode() {
        Job job = job(20002L, 10002L, Job.JobType.PRECHECK, Job.JobStatus.RUNNING);
        ImportPrepareSubmission duplicate = new ImportPrepareSubmission("ZIP", List.of("A"),
                List.of(new ImportPrepareSubmission.File("upload-1", "bundle.zip", null, "zip",
                        List.of("A", "A"))),
                List.of(new ImportPrepareSubmission.ServerFile("A", "A.xlsx", "UPLOAD", "secret")));
        Map<String, Object> duplicatePreflight = new LinkedHashMap<>();
        duplicatePreflight.put("configSummary", "A（配置A）");
        duplicatePreflight.put("submission", duplicate.toWhitelistMap());
        assertThatThrownBy(() -> HostLaunchFinalFactFactory.precheck(job, duplicatePreflight,
                "{\"taskId\":\"10002\"}", false)).isInstanceOf(IllegalArgumentException.class);

        ImportPrepareSubmission spaced = new ImportPrepareSubmission(" EXCEL ", List.of("A"),
                List.of(new ImportPrepareSubmission.File("upload-1", "A.xlsx", 12L, "xlsx", List.of("A"))),
                List.of(new ImportPrepareSubmission.ServerFile("A", "A.xlsx", "UPLOAD", "secret")));
        Map<String, Object> spacedPreflight = new LinkedHashMap<>();
        spacedPreflight.put("configSummary", "A（配置A）");
        spacedPreflight.put("submission", spaced.toWhitelistMap());
        HostLaunchFinalFact fact = HostLaunchFinalFactFactory.precheck(job, spacedPreflight,
                "{\"taskId\":\"10002\"}", false);
        assertThat(fact.target()).containsEntry("mode", "EXCEL");
        assertThat(fact.message()).contains("上传方式：EXCEL").doesNotContain("EXCEL ");
    }

    @Test
    void exportAndImportAcceptNineteenDigitAndLongMaxIds() {
        String nineteen = "1234567890123456789";
        long nineteenId = Long.parseLong(nineteen);
        HostLaunchFinalFact export = HostLaunchFinalFactFactory.export(
                job(nineteenId, nineteenId, Job.JobType.EXPORT, Job.JobStatus.RUNNING),
                new ExportJobInput(nineteenId,
                        List.of(new ExportJobInput.Item("MERP_HTAX_SS_140", Map.of())), 2L, "sha256:abc"),
                false, "不筛选（全部数据）", "{\"taskId\":\"" + nineteen + "\",\"schema\":[]}", false);
        assertThat(export.target()).containsEntry("taskId", nineteen).containsEntry("jobId", nineteen);

        String longMax = Long.toString(Long.MAX_VALUE);
        HostLaunchFinalFact exportMax = HostLaunchFinalFactFactory.export(
                job(Long.MAX_VALUE, Long.MAX_VALUE, Job.JobType.EXPORT, Job.JobStatus.RUNNING),
                new ExportJobInput(Long.MAX_VALUE,
                        List.of(new ExportJobInput.Item("MERP_HTAX_SS_140", Map.of())), 2L, "sha256:abc"),
                false, "不筛选（全部数据）", "{\"taskId\":\"" + longMax + "\",\"schema\":[]}", false);
        assertThat(exportMax.target()).containsEntry("taskId", longMax).containsEntry("jobId", longMax);

        HostLaunchFinalFact importFact = importFactWithIds(nineteen, nineteen);
        assertThat(importFact.target()).containsEntry("taskId", nineteen).containsEntry("jobId", nineteen);

        HostLaunchFinalFact importMax = importFactWithIds(longMax, longMax);
        assertThat(importMax.target()).containsEntry("taskId", longMax).containsEntry("jobId", longMax);
    }

    @Test
    void exportAndImportRejectOverflowAsIllegalArgumentNotNumberFormat() {
        for (Map<String, Object> source : List.of(validExportMap(), validImportMap())) {
            for (String field : List.of("taskId", "jobId")) {
                Map<String, Object> overflow = new LinkedHashMap<>(source);
                overflow.put(field, "9223372036854775808");
                assertThatThrownBy(() -> HostLaunchFinalFact.fromMap(Map.of("target", overflow, "message", "ok")))
                        .isInstanceOf(IllegalArgumentException.class)
                        .isNotInstanceOf(NumberFormatException.class);
            }
        }
    }

    @Test
    void decimalIdTextSemanticsAndRawIdentityMatchingStayUnchanged() {
        for (Map<String, Object> source : List.of(validExportMap(), validImportMap())) {
            long expectedTask = Long.parseLong((String) source.get("taskId"));
            long expectedJob = Long.parseLong((String) source.get("jobId"));
            String leadingTask = "000" + expectedTask;
            String leadingJob = "000" + expectedJob;
            Map<String, Object> leadingZeros = withIds(source, leadingTask, leadingJob);
            HostLaunchFinalFact leadingFact = HostLaunchFinalFact.fromMap(
                    Map.of("target", leadingZeros, "message", "ok"));
            assertThat(leadingFact.target()).containsEntry("taskId", leadingTask).containsEntry("jobId", leadingJob);
            assertThat(HostLaunchFinalFact.isIdentityMatched(leadingZeros, expectedTask, expectedJob)).isFalse();

            String unicodeTask = unicodeDigits(String.valueOf(expectedTask));
            String unicodeJob = unicodeDigits(String.valueOf(expectedJob));
            Map<String, Object> unicode = withIds(source, unicodeTask, unicodeJob);
            HostLaunchFinalFact unicodeFact = HostLaunchFinalFact.fromMap(Map.of("target", unicode, "message", "ok"));
            assertThat(unicodeFact.target()).containsEntry("taskId", unicodeTask).containsEntry("jobId", unicodeJob);
            assertThat(HostLaunchFinalFact.isIdentityMatched(unicode, expectedTask, expectedJob)).isFalse();

            assertThat(HostLaunchFinalFact.isIdentityMatched(source, expectedTask, expectedJob)).isTrue();

            List<Object> invalidValues = new ArrayList<>(List.of("", " ", "0", "-1", "abc", "+10001", " 10001",
                    "10001 ", "1.0", "1e3", 10001, true));
            invalidValues.add(null);
            for (Object invalid : invalidValues) {
                Map<String, Object> bad = new LinkedHashMap<>(source);
                bad.put("taskId", invalid);
                assertThatThrownBy(() -> HostLaunchFinalFact.fromMap(Map.of("target", bad, "message", "ok")))
                        .as("invalid taskId=%s", invalid)
                        .isInstanceOf(IllegalArgumentException.class);
            }
        }
    }

    private static String unicodeDigits(String decimal) {
        StringBuilder out = new StringBuilder(decimal.length());
        for (int index = 0; index < decimal.length(); index++) {
            out.append((char) ('\u0660' + (decimal.charAt(index) - '0')));
        }
        return out.toString();
    }

    private static HostLaunchFinalFact importFactWithIds(String taskIdText, String jobIdText) {
        long taskId = Long.parseLong(taskIdText);
        long jobId = Long.parseLong(jobIdText);
        Job job = job(jobId, taskId, Job.JobType.PRECHECK, Job.JobStatus.RUNNING);
        ImportPrepareSubmission submission = new ImportPrepareSubmission("EXCEL", List.of("A"),
                List.of(new ImportPrepareSubmission.File("upload-01", "A.xlsx", 12L, "xlsx", List.of("A"))),
                List.of(new ImportPrepareSubmission.ServerFile("A", "A.xlsx", "UPLOAD", "secret/storage/key")));
        Map<String, Object> preflight = new LinkedHashMap<>();
        preflight.put("configSummary", "A（配置A）");
        preflight.put("submission", submission.toWhitelistMap());
        return HostLaunchFinalFactFactory.precheck(job, preflight,
                "{\"taskId\":\"" + taskIdText + "\"}", false);
    }

    private static Map<String, Object> withIds(Map<String, Object> source, Object taskId, Object jobId) {
        Map<String, Object> out = new LinkedHashMap<>(source);
        out.put("taskId", taskId);
        out.put("jobId", jobId);
        return out;
    }

    private static Map<String, Object> validExportMap() {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("taskId", "10001");
        target.put("jobId", "20001");
        target.put("defCodes", List.of("MERP_HTAX_SS_140"));
        target.put("configSummary", "MERP_HTAX_SS_140（配置甲）");
        target.put("conditions", conditions());
        target.put("conditionSummary", "不筛选（全部数据）");
        return target;
    }

    private static Map<String, Object> validImportMap() {
        Map<String, Object> target = new LinkedHashMap<>();
        target.put("taskId", "10002");
        target.put("jobId", "20002");
        target.put("mode", "EXCEL");
        target.put("defCodes", List.of("A"));
        target.put("configSummary", "A（配置A）");
        target.put("files", List.of(importFileMap()));
        target.put("serverFiles", List.of(importServerFileMap()));
        return target;
    }

    private static Map<String, Object> importFileMap() {
        Map<String, Object> file = new LinkedHashMap<>();
        file.put("uploadFileId", "upload-1");
        file.put("fileName", "A.xlsx");
        file.put("size", 12);
        file.put("type", "xlsx");
        file.put("coveredDefCodes", List.of("A"));
        return file;
    }

    private static Map<String, Object> importServerFileMap() {
        Map<String, Object> serverFile = new LinkedHashMap<>();
        serverFile.put("defCode", "A");
        serverFile.put("fileName", "A.xlsx");
        serverFile.put("fileType", "UPLOAD");
        return serverFile;
    }

    private static Map<String, Object> conditions(Map<String, Object>... fields) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fields", List.of(fields));
        return out;
    }

    private static Map<String, Object> field(String fieldCode, String operator, Object value) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("fieldCode", fieldCode);
        out.put("operator", operator);
        out.put("value", value);
        return out;
    }

    private static Map<String, Object> fieldWithDefCode(String fieldCode, String operator, Object value,
                                                         String defCode) {
        Map<String, Object> out = field(fieldCode, operator, value);
        out.put("defCode", defCode);
        return out;
    }

    private static Map<String, Object> file(String uploadFileId, String fileName, Integer size, String type,
                                            List<String> coveredDefCodes) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("uploadFileId", uploadFileId);
        out.put("fileName", fileName);
        if (size != null) {
            out.put("size", size);
        }
        out.put("type", type);
        out.put("coveredDefCodes", coveredDefCodes);
        return out;
    }

    private static Job job(long id, long taskId, Job.JobType type, Job.JobStatus status) {
        Job job = new Job();
        job.setId(id);
        job.setTaskId(taskId);
        job.setJobType(type);
        job.setStatus(status);
        return job;
    }

    private static void assertNoSensitiveKeys(Object value) {
        if (value instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                assertThat(String.valueOf(entry.getKey())).isNotIn(SENSITIVE_KEYS);
                assertNoSensitiveKeys(entry.getValue());
            }
            return;
        }
        if (value instanceof List<?> list) {
            list.forEach(HostLaunchFinalFactFactoryTest::assertNoSensitiveKeys);
        }
    }
}
