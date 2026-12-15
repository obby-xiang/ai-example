package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ResourceNotFoundException;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.entity.ConfigStagingRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.repo.ConfigStagingRowRepository;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import com.example.configmgr.export.filter.ExportFilterConditionValidator;
import com.example.configmgr.export.filter.ExportFilterControl;
import com.example.configmgr.export.filter.ExportFilterDefinition;
import com.example.configmgr.export.filter.ExportFilterDraftStore;
import com.example.configmgr.export.filter.ExportFilterOptionService;
import com.example.configmgr.export.filter.ExportFilterSchemaService;
import com.example.configmgr.export.filter.ExportJobInput;
import com.example.configmgr.export.filter.TaxUnitCatalog;
import com.fasterxml.jackson.databind.JsonNode;
import com.example.configmgr.job.entity.Job;
import com.example.configmgr.job.service.JobService;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import org.junit.jupiter.api.Test;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageImpl;
import org.springframework.data.domain.PageRequest;
import org.springframework.data.domain.Pageable;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * F5 只读预检的判据用例：作业四项 + 覆盖面三项（配置项/上传文件/目标一致）各自通过/失败，
 * 以及"报告结构（影响面 + 条件摘要 + 权威发布模式）+ 指纹"的口径。
 *
 * <p>判据全部走 {@link JobService} 的只读守卫（{@code finalizedConflict}/{@code inFlightConflict}/
 * {@code precheckConflict}），本类只把 {@link JobService} 换桩 —— 预检"照着执行路径的同一份结论"
 * 这件事由 {@code JobService} 自己保证，这里断言的是"怎么把结论组织成一份可审批的报告"。
 */
class ToolPreflightServiceTest {

	private final JobService jobService = mock(JobService.class);

	private final TaskFileRepository taskFileRepository = mock(TaskFileRepository.class);
	private ExportFilterSchemaService summarySchemas;

	private final ConfigStagingRowRepository stagingRowRepository = mock(ConfigStagingRowRepository.class);

	private final TestService service = new TestService(this.jobService,
			this.taskFileRepository, this.stagingRowRepository, null);

	// ── 通过路径 ────────────────────────────────────────────────────────────

	@Test
	void continuationTaskBindingKeepsNullAndMismatchedContextFailures() {
		Task task = new Task();
		task.setId(5L);
		task.setType(Task.TaskType.EXPORT);
		task.setStatus(Task.TaskStatus.ACTIVE);
		task.setTitle("导出任务");
		task.setCurrentStep("SELECT_DEFS");
		when(this.jobService.findTask(5L)).thenReturn(Optional.of(task));
		String args = "{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[\"CURRENCY\"]}";

		assertThat(continuationCheck(this.service.inspect("create_task", args, null)).pass())
				.as("context null ⇒ 不视为当前任务").isFalse();
		assertThat(continuationCheck(this.service.inspect("create_task", args,
				AiContext.of("export", "EXPORT", "SELECT_DEFS", null, null, Map.of()))).pass())
				.as("context.taskId null ⇒ 不视为当前任务").isFalse();
		assertThat(continuationCheck(this.service.inspect("create_task", args,
				AiContext.of("export", "EXPORT", "SELECT_DEFS", 6L, null, Map.of()))).pass())
				.as("不同任务 ⇒ 不视为当前任务").isFalse();
		assertThat(continuationCheck(this.service.inspect("create_task", args,
				AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, null, Map.of()))).pass())
				.as("同一任务 ⇒ 通过绑定检查").isTrue();
	}

	private static ToolPreflightService.PreflightReport.Check continuationCheck(
			ToolPreflightService.PreflightReport report) {
		return report.checks().stream()
				.filter(check -> ToolPreflightService.CheckCode.CREATE_CONTINUATION.code().equals(check.code()))
				.findFirst()
				.orElseThrow();
	}

	@Test
	void publishPassesWithAllChecksImpactAndFingerprint() {
		stubTask(task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE));
		when(this.stagingRowRepository.countByTaskIdAndDefCode(5L, "ORDER")).thenReturn(5_000L);
		when(this.stagingRowRepository.countByTaskIdAndDefCode(5L, "ORDER_LINE")).thenReturn(7_480L);

		ToolPreflightService.PreflightReport report = this.service.inspect("start_publish", "{\"taskId\":5}");

		assertThat(report.pass()).isTrue();
		assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::name)
			.containsExactly(ToolPreflightService.CheckCode.TASK_EXISTS.label(false),
					ToolPreflightService.CheckCode.TYPE_MATCH.label(false),
					ToolPreflightService.CheckCode.NO_JOB_IN_FLIGHT.label(false),
					ToolPreflightService.CheckCode.FRESH_PRECHECK.label(false),
					ToolPreflightService.CheckCode.HAS_ITEMS.label(false),
					ToolPreflightService.CheckCode.HAS_UPLOAD.label(false),
					ToolPreflightService.CheckCode.TARGET_CONSISTENT.label(false));
		assertThat(report.checks()).allMatch(ToolPreflightService.PreflightReport.Check::pass);
		assertThat(report.impact()).isEqualTo("将发布 2 个配置项 · 影响 12,480 行数据");
		assertThat(report.reportHash()).matches("[0-9a-f]{8}");

		Map<String, Object> map = report.asMap();
		assertThat(map).containsOnlyKeys("target", "checks", "impact", "conditionSummary", "publishMode", "reportHash");
		@SuppressWarnings("unchecked")
		Map<String, Object> target = (Map<String, Object>) map.get("target");
		assertThat(target).containsEntry("taskId", "5")
			.containsEntry("title", "订单配置导入")
			.containsEntry("type", "IMPORT")
			.containsEntry("status", "ACTIVE");
		@SuppressWarnings("unchecked")
		List<Map<String, Object>> checks = (List<Map<String, Object>>) map.get("checks");
		assertThat(checks.get(0)).containsOnlyKeys("code", "name", "pass", "detail", "args");
		assertThat(checks.get(3).get("detail")).asString().isNotEmpty();
	}

	@Test
	void payloadCarriesImpactConditionSummaryAndAuthoritativePublishMode() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findByCode("ORDER")).thenReturn(globalDefinition());
		ConfigDataRowRepository dataRows = mock(ConfigDataRowRepository.class);
		when(dataRows.findRowsInScopePaged(anyString(), anyString(), any(), any(Pageable.class)))
				.thenReturn(Page.empty());
		TestService replaceService = publishReplaceService(definitions, dataRows);
		Task task = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		TaskItem conditioned = item("ORDER", 0);
		task.setItems(List.of(conditioned));
		task.setSettingsJson("{\"importMode\":\"REPLACE\"}");
		stubTask(task);
		when(this.stagingRowRepository.countByTaskIdAndDefCode(5L, "ORDER")).thenReturn(42L);
		when(this.taskFileRepository.findByTaskId(5L)).thenReturn(List.of(uploadFile()));

		ToolPreflightService.PreflightReport report = replaceService.inspect("start_publish", "{\"taskId\":5}");

		assertThat(report.pass()).isTrue();
		Map<String, Object> map = report.asMap();
		assertThat(map).containsKeys("impact", "conditionSummary", "publishMode", "reportHash");
		assertThat(map.get("impact")).isEqualTo(
				"将发布 1 个配置项 · 写入/替换 42 行暂存数据，范围内替换将删除 0 行既有数据");
		assertThat(String.valueOf(map.get("conditionSummary"))).isEmpty();
		assertThat(map.get("publishMode")).as("发布模式只能取宿主设置，不得由模型文本决定").isEqualTo("REPLACE");

		Task empty = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		empty.setItems(List.of());
		stubTask(empty);
		ToolPreflightService.PreflightReport failed = this.service.inspect("start_import", "{\"taskId\":5}");
		assertThat(failed.pass()).isFalse();
		assertThat(failed.failureMessage()).as("未进确认门 = 未批准，与已批准未执行必须可区分")
			.startsWith("未批准·未执行")
			.doesNotContain("已批准");
	}

	@Test
	void sameConclusionYieldsSameHashAndChangeYieldsDifferentHash() {
		stubTask(task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE));
		when(this.stagingRowRepository.countByTaskIdAndDefCode(anyLong(), any())).thenReturn(10L);

		String first = this.service.inspect("start_publish", "{\"taskId\":5}").reportHash();
		String second = this.service.inspect("start_publish", "{\"taskId\":5}").reportHash();
		assertThat(second).isEqualTo(first);

		when(this.stagingRowRepository.countByTaskIdAndDefCode(anyLong(), any())).thenReturn(11L);
		assertThat(this.service.inspect("start_publish", "{\"taskId\":5}").reportHash()).isNotEqualTo(first);
	}

	// ── 失败路径（逐项） ────────────────────────────────────────────────────

	@Test
	void missingTaskFailsAllChecks() {
		when(this.jobService.findTask(5L)).thenReturn(Optional.empty());
		when(this.jobService.latestPrecheck(5L)).thenReturn(Optional.empty());

		ToolPreflightService.PreflightReport report = this.service.inspect("start_import", "{\"taskId\":5}");

		assertThat(report.pass()).isFalse();
		assertThat(report.failures()).hasSize(7);
		assertThat(report.checks().get(0).detail()).contains("未找到任务 #5");
		assertThat(report.failureMessage()).contains("预检未通过").contains("任务存在");
	}

	@Test
	void missingTaskIdArgumentFailsInsteadOfPassing() {
		ToolPreflightService.PreflightReport report = this.service.inspect("start_export", "{}");

		assertThat(report.pass()).isFalse();
		assertThat(report.target()).containsEntry("taskId", null);
	}

	@Test
	void exportInputAndPreflightTaskIdAcceptOnlyExactDecimalIntegers() {
		// 数学精确整数（1.0 / 2.0）按规范整数解析：不得因浮点形态被拒，也不得保留 ".0"
		ExportJobInput exact = ToolPreflightService.readExportInput(
				"{\"taskId\":5.0,\"revision\":2.0,\"items\":[],\"fingerprint\":\"f\"}");
		assertThat(exact.taskId()).isEqualTo(5L);
		assertThat(exact.revision()).isEqualTo(2L);

		// 小数（不截断）、布尔、缺失、超 Long 范围：一律拒绝
		for (String args : List.of(
				"{\"taskId\":5.9,\"revision\":1,\"items\":[],\"fingerprint\":\"f\"}",
				"{\"taskId\":5,\"revision\":1.9,\"items\":[],\"fingerprint\":\"f\"}",
				"{\"taskId\":true,\"revision\":1,\"items\":[],\"fingerprint\":\"f\"}",
				"{\"taskId\":5,\"items\":[],\"fingerprint\":\"f\"}",
				"{\"taskId\":18446744073709551621,\"revision\":1,\"items\":[],\"fingerprint\":\"f\"}")) {
			assertThatThrownBy(() -> ToolPreflightService.readExportInput(args))
				.as(args)
				.isInstanceOf(IllegalArgumentException.class);
		}

		// 预检入口：5.0 取任务 5，args 规范为十进制文本 "5"；5.9 不得截断成 5
		stubTask(task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE));
		ToolPreflightService.PreflightReport integral = this.service.inspect("start_publish", "{\"taskId\":5.0}");
		assertThat(integral.checks().getFirst().pass()).isTrue();
		assertThat(integral.checks().getFirst().args()).containsEntry("taskId", "5");

		ToolPreflightService.PreflightReport fractional = this.service.inspect("start_publish", "{\"taskId\":5.9}");
		assertThat(fractional.checks().getFirst().pass()).isFalse();
		assertThat(fractional.checks().getFirst().args()).containsEntry("taskId", null);

		// argsOf 本身：1.0 规范为 "1"，1.9 不得截断为 "1"
		Map<String, Object> canonical = ToolPreflightService.argsOf("taskId", 1.0d);
		assertThat(canonical).containsEntry("taskId", "1");
		Map<String, Object> truncated = ToolPreflightService.argsOf("taskId", 1.9d);
		assertThat(truncated).containsEntry("taskId", null);
	}

	@Test
	void typeMismatchFails() {
		// 任务本身是导入任务，却要发导出作业
		stubTask(task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE));

		ToolPreflightService.PreflightReport report = this.service.inspect("start_export", "{\"taskId\":5}");

		assertThat(report.pass()).isFalse();
		assertThat(failure(report, ToolPreflightService.CheckCode.TYPE_MATCH.label(false)))
			.contains("类型 IMPORT").contains("EXPORT");
	}

	@Test
	void jobInFlightFails() {
		stubTask(task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE));
		when(this.jobService.inFlightConflict(5L, Job.JobType.PUBLISH))
			.thenReturn(new ConflictException("JOB_ALREADY_RUNNING", "任务 #5 已有同类作业在途：作业 #4221 [PUBLISH] 状态 RUNNING"));

		ToolPreflightService.PreflightReport report = this.service.inspect("start_publish", "{\"taskId\":5}");

		assertThat(report.pass()).isFalse();
		// 现行 contract：检查项 detail 只给"已有正在执行的作业"的结论，不再回显在途作业号
		assertThat(failure(report, ToolPreflightService.CheckCode.NO_JOB_IN_FLIGHT.label(false)))
			.contains("已有正在执行的作业");
	}

	@Test
	void stalePrecheckFailsFingerprintCheck() {
		stubTask(task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE));
		when(this.jobService.precheckConflict(5L, Job.JobType.IMPORT))
			.thenReturn(new ConflictException("PRECHECK_STALE", "配置项 ORDER 的预检查结果已失效：UPLOAD 件已被替换"));

		ToolPreflightService.PreflightReport report = this.service.inspect("start_import", "{\"taskId\":5}");

		assertThat(report.pass()).isFalse();
		assertThat(failure(report, ToolPreflightService.CheckCode.FRESH_PRECHECK.label(false)))
			.contains("预检已过期");
	}

	@Test
	void finalizedTaskSaysPlainlyAnotherJobCannotStart() {
		// MINOR-3：终态结论不再借用 ConflictException 原文藏在"类型匹配"里，
		// 检查名/顺序不变，detail 直说"任务已 COMPLETED，不可再发起 PUBLISH 作业"。
		stubTask(task(Task.TaskType.IMPORT, Task.TaskStatus.COMPLETED));
		when(this.jobService.finalizedConflict(5L, Job.JobType.PUBLISH)).thenReturn(new ConflictException(
				"TASK_FINALIZED", "任务 #5 已 COMPLETED（PUBLISH 作业成功），禁止新建作业（TASK_FINALIZED）"));

		ToolPreflightService.PreflightReport report = this.service.inspect("start_publish", "{\"taskId\":5}");

		assertThat(report.pass()).isFalse();
		assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::name)
			.containsExactly(ToolPreflightService.CheckCode.TASK_EXISTS.label(false),
					ToolPreflightService.CheckCode.TYPE_MATCH.label(false),
					ToolPreflightService.CheckCode.NO_JOB_IN_FLIGHT.label(false),
					ToolPreflightService.CheckCode.FRESH_PRECHECK.label(false),
					ToolPreflightService.CheckCode.HAS_ITEMS.label(false),
					ToolPreflightService.CheckCode.HAS_UPLOAD.label(false),
					ToolPreflightService.CheckCode.TARGET_CONSISTENT.label(false));
		assertThat(failure(report, ToolPreflightService.CheckCode.TYPE_MATCH.label(false)))
			.isEqualTo("任务 #5 已 COMPLETED，不可再发起 PUBLISH 作业（TASK_FINALIZED）");
	}

	@Test
	void exportDoesNotDependOnPastPrecheckButSaysSo() {
		stubTask(task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE));
		when(this.jobService.latestPrecheck(5L)).thenReturn(Optional.empty());
		// 本用例判"EXPORT 不依赖既往预检查"；导出条件校验器属另一检查项（CONDITIONS_DECIDED），
		// 直调构造的服务未装配它会让整份报告 fail。补一个替身，使断言面仍落在预检新鲜度本身。
		TestService withValidator = new TestService(this.jobService, this.taskFileRepository,
				this.stagingRowRepository, null);
		withValidator.setExportFilterConditionValidator(mock(ExportFilterConditionValidator.class));

		// 现行 contract：start_export 预检要求完整导出输入（taskId + revision + items）；
		// 原用例只给 taskId，会让 CONDITIONS_DECIDED 判"输入无效"。补最小合法输入，
		// 断言面仍是"预检新鲜度的通过状态与如实说明"。
		ToolPreflightService.PreflightReport report = withValidator.inspect("start_export",
				"{\"taskId\":5,\"revision\":1,\"items\":[]}");

		assertThat(report.pass()).isTrue();
		assertThat(check(report, ToolPreflightService.CheckCode.FRESH_PRECHECK.label(false)).detail())
			.contains("不依赖既往预检查");
	}

	// ── 覆盖面补齐（review-03 第 4 项） ─────────────────────────────────────

	@Test
	void missingItemsFailsEvenWhenOldFourChecksPass() {
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of());
		stubTask(task);

		ToolPreflightService.PreflightReport report = this.service.inspect("start_export", "{\"taskId\":5}");

		assertThat(report.pass()).isFalse();
		// 现行 contract：detail 带任务号并点名"尚未选择配置项"
		assertThat(failure(report, ToolPreflightService.CheckCode.HAS_ITEMS.label(false)))
			.contains("任务 #5 尚未选择配置项");
	}

	@Test
	void missingUploadFailsForImportLikeJobs() {
		Task task = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		stubTask(task);
		when(this.taskFileRepository.findByTaskId(5L)).thenReturn(List.of());

		ToolPreflightService.PreflightReport report = this.service.inspect("start_precheck", "{\"taskId\":5}");

		assertThat(report.pass()).isFalse();
		assertThat(failure(report, "上传文件齐备")).contains("尚未上传数据文件");
	}

	@Test
	void targetMismatchFailsWithWorkspaceTask() {
		stubTask(task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE));

		ToolPreflightService.PreflightReport report = this.service.inspect("start_publish", "{\"taskId\":5}",
				AiContext.of("import", "IMPORT", "PUBLISH", 8L, "ACTIVE", Map.of()));

		assertThat(report.pass()).isFalse();
		assertThat(failure(report, ToolPreflightService.CheckCode.TARGET_CONSISTENT.label(false)))
			.contains("任务 #5").contains("任务 #8");
	}

	@Test
	void publishModeNeverComesFromConditionText() {
		Task task = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		task.setSettingsJson("{\"importMode\":\"MERGE\"}");
		stubTask(task);

		ToolPreflightService.PreflightReport report = this.service.inspect("start_publish", "{\"taskId\":5}",
				AiContext.of("import", "IMPORT", "PUBLISH", 5L, "ACTIVE",
						Map.of("importMode", "REPLACE")));

		assertThat(report.publishMode()).as("任务设置优先于上下文/模型文本").isEqualTo("MERGE");
	}

	/** EXPORT 只有显式 conditions={} 才表示明确全量；IMPORT 不要求 conditions。 */
	@Test
	void createTaskPreflightAcceptsExplicitEmptyConditionsForExport() {
		ToolPreflightService.PreflightReport explicitEmpty = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"title\":\"季度导出\",\"defCodes\":[],\"conditions\":{}}", AiContext.empty());
		assertThat(explicitEmpty.pass()).as("{} = 显式全量，合法").isTrue();
		assertThat(explicitEmpty.conditionSummary()).isEqualTo("暂未确定");

		ToolPreflightService.PreflightReport importMissing = this.service.inspect("create_task",
				"{\"type\":\"IMPORT\",\"title\":\"季度导入\",\"defCodes\":[]}", AiContext.empty());
		assertThat(importMissing.pass()).as("导入没有筛选步骤，不要求 conditions").isTrue();
	}

	@Test
	void createTaskPreflightRequiresDefCodesForNew() {
		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"title\":\"季度导出\",\"conditions\":{}}", AiContext.empty());

		assertThat(report.pass()).as("NEW 缺失 defCodes 必须失败").isFalse();
		assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.contains("CREATE_DEF_CODES");
	}

	@Test
	void createTaskPreflightRequiresConditionsForNewExport() {
		ToolPreflightService.PreflightReport missing = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"title\":\"季度导出\",\"defCodes\":[]}", AiContext.empty());
		ToolPreflightService.PreflightReport explicitNull = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"title\":\"季度导出\",\"defCodes\":[],\"conditions\":null}",
				AiContext.empty());

		assertThat(missing.pass()).as("NEW EXPORT 缺失 conditions 必须失败").isFalse();
		assertThat(missing.conditionSummary()).isEqualTo("暂未确定");
		assertThat(missing.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.contains("CREATE_CONDITIONS");
		assertThat(explicitNull.pass()).isFalse();
		assertThat(explicitNull.conditionSummary()).isEqualTo("暂未确定");
		assertThat(explicitNull.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.contains("CREATE_CONDITIONS");
	}

	@Test
	void createTaskPreflightValidatesDefCodesButOnlyDisplaysMalformedConditions() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findByCode("CURRENCY")).thenReturn(new ConfigDefinition());
		when(definitions.findByCode("NOT_REAL"))
				.thenThrow(ResourceNotFoundException.of("Configuration definition", "NOT_REAL"));
		TestService validated = new TestService(this.jobService, this.taskFileRepository,
				this.stagingRowRepository, definitions);

		ToolPreflightService.PreflightReport unknownDef = validated.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"NOT_REAL\"],\"conditions\":{}}", AiContext.empty());
		assertThat(unknownDef.pass()).isFalse();
		assertThat(failure(unknownDef, ToolPreflightService.CHECK_CREATE_DEF_CODES)).contains("NOT_REAL");
		assertThat(unknownDef.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.containsExactly("CREATE_TYPE", "CREATE_DEF_CODES");

		ToolPreflightService.PreflightReport malformedConditions = validated.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":[]}", AiContext.empty());
		assertThat(malformedConditions.pass()).isTrue();
		assertThat(malformedConditions.conditionSummary()).isEqualTo("暂未确定");
		assertThat(malformedConditions.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.containsExactly("CREATE_TYPE", "CREATE_DEF_CODES");
	}

	@Test
	void createTaskPreflightDisplaysEmptyFieldsAsNotDetermined() {
		ToolPreflightService validated = createConditionValidationService();

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"fields\":[]}}",
				AiContext.empty());

		assertThat(report.pass()).isTrue();
		assertThat(report.conditionSummary()).isEqualTo("暂未确定");
		assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.containsExactly("CREATE_TYPE", "CREATE_DEF_CODES");
		org.mockito.Mockito.verifyNoInteractions(this.jobService);
	}

	@Test
	void createTaskPreflightDisplaysNonFieldsPayloadAsNotDetermined() {
		ToolPreflightService validated = createConditionValidationService();

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"filters\":[]}}",
				AiContext.empty());

		assertThat(report.pass()).isTrue();
		assertThat(report.conditionSummary()).isEqualTo("暂未确定");
		assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.containsExactly("CREATE_TYPE", "CREATE_DEF_CODES");
		org.mockito.Mockito.verifyNoInteractions(this.jobService);
	}

	@Test
	void createTaskPreflightDisplaysKnownOperatorInsteadOfRejecting() {
		ToolPreflightService validated = createConditionValidationService();

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"code\",\"operator\":\"LIKE\",\"value\":\"CNY\"}]}}",
				AiContext.empty());

		assertThat(report.pass()).isTrue();
		assertThat(report.conditionSummary()).isEqualTo("编码 包含 CNY");
		assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.containsExactly("CREATE_TYPE", "CREATE_DEF_CODES");
		org.mockito.Mockito.verifyNoInteractions(this.jobService);
	}

	@Test
	void createTaskPreflightValidatesTypeAndCarriesCreationImpact() {
		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"title\":\"季度导出\",\"defCodes\":[],\"conditions\":{}}", AiContext.empty());

		assertThat(report.pass()).isTrue();
		assertThat(report.impact()).contains("将创建 EXPORT 任务");
		assertThat(report.conditionSummary()).isEqualTo("暂未确定");
		assertThat(report.asMap().get("publishMode")).isNull();

		ToolPreflightService.PreflightReport bad = this.service.inspect("create_task", "{\"type\":\"NOPE\"}");
		assertThat(bad.pass()).isFalse();
	}

	@Test
	void directCreateTaskUsesNormalPreflight() {
		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"title\":\"季度导出\",\"defCodes\":[],\"conditions\":{}}", AiContext.empty());

		assertThat(report.pass()).isTrue();
		assertThat(report.checks()).allMatch(ToolPreflightService.PreflightReport.Check::pass);
		assertThat(report.target()).containsEntry("type", "EXPORT").containsEntry("title", "季度导出");
	}

	@Test
	void createTaskPreflightShowsNotDeterminedWhenAllFieldsAreBlank() {
		ToolPreflightService validated = createConditionValidationService();

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"  \"}]}}",
				AiContext.empty());

		assertThat(report.pass()).isTrue();
		assertThat(report.conditionSummary()).isEqualTo("暂未确定");
	}

	@Test
	void createTaskPreflightKeepsStructuredSummaryForActualFilter() {
		ToolPreflightService validated = createConditionValidationService();

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"CNY\"}]}}",
				AiContext.empty());

		assertThat(report.pass()).isTrue();
		assertThat(report.conditionSummary()).isEqualTo("编码：CNY");
	}

	@Test
	void createTaskConditionSummaryUsesDisplaySchemaWithoutBlockingCreate() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findByCode("CURRENCY")).thenReturn(new ConfigDefinition());
		when(definitions.findByCode("REGION")).thenReturn(new ConfigDefinition());
		TestService validated = new TestService(this.jobService, this.taskFileRepository,
				this.stagingRowRepository, definitions);
		com.example.configmgr.export.filter.ExportFilterSchemaService schemas =
				mock(com.example.configmgr.export.filter.ExportFilterSchemaService.class);
		validated.setExportFilterSchemaService(schemas);
		validated.setExportFilterConditionValidator(new com.example.configmgr.export.filter.ExportFilterConditionValidator(
				schemas, mock(com.example.configmgr.export.filter.ExportFilterOptionService.class)));
		when(schemas.schemaFor("CURRENCY")).thenReturn(List.of(new com.example.configmgr.export.filter.ExportFilterDefinition(
				"code", "编码", com.example.configmgr.export.filter.ExportFilterControl.EXACT_TEXT, null, false)));
		String multiple = "{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\",\"REGION\"],";

		ToolPreflightService.PreflightReport rejected = validated.inspect("create_task",
				multiple + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"CNY\"}]}}",
				AiContext.empty());
		ToolPreflightService.PreflightReport explicitEmpty = validated.inspect("create_task",
				multiple + "\"conditions\":{}}", AiContext.empty());
		ToolPreflightService.PreflightReport single = validated.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
						+ "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"CNY\"}]}}",
				AiContext.empty());
		ToolPreflightService.PreflightReport accepted = validated.inspect("create_task",
				multiple + "\"conditions\":{\"fields\":[{\"defCode\":\"CURRENCY\",\"fieldCode\":\"code\","
						+ "\"operator\":\"EQ\",\"value\":\"CNY\"}]}}", AiContext.empty());

		assertThat(accepted.pass()).isTrue();
		assertThat(rejected.pass()).isTrue();
		assertThat(explicitEmpty.pass()).isTrue();
		assertThat(single.pass()).isTrue();
		assertThat(rejected.conditionSummary()).isEqualTo("编码：CNY");
		assertThat(accepted.conditionSummary()).isEqualTo("编码：CNY");
		assertThat(single.conditionSummary()).isEqualTo("编码：CNY");
		assertThat(explicitEmpty.conditionSummary()).isEqualTo("暂未确定");
		for (ToolPreflightService.PreflightReport report : List.of(accepted, rejected, explicitEmpty, single)) {
			assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
					.doesNotContain("CREATE_CONDITIONS");
		}
	}

	@Test
	void createTaskDefaultsToNewEvenWhenCurrentTaskHasTheSameTitle() {
		Task current = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		current.setTitle("导出任务");
		current.setAiCreateKey("ai-created");
		stubTask(current);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"title\":\"导出任务\",\"defCodes\":[\"ORDER\"],\"conditions\":{}}", context);

		assertThat(report.target()).as("续接目标只由 taskId 表达，不引入 mode")
				.doesNotContainKey("mode").doesNotContainKey("taskId");
		assertThat(report.impact()).contains("将创建").doesNotContain("将续接");
	}

	@Test
	void continuationWithNewDefCodesAndConditionsIsMergedNotRejected() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findByCode("CURRENCY")).thenReturn(new ConfigDefinition());
		when(definitions.findByCode("ROLE")).thenReturn(new ConfigDefinition());
		TestService validated = new TestService(this.jobService, this.taskFileRepository,
				this.stagingRowRepository, definitions);
		ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
		validated.setExportFilterSchemaService(schemas);
		validated.setExportFilterConditionValidator(new ExportFilterConditionValidator(
				schemas, mock(ExportFilterOptionService.class)));
		when(schemas.schemaFor("CURRENCY")).thenReturn(List.of(new ExportFilterDefinition(
				"code", "编码", ExportFilterControl.EXACT_TEXT, null, false)));
		when(schemas.schemaFor("ROLE")).thenReturn(List.of(new ExportFilterDefinition(
				"roleCode", "角色", ExportFilterControl.EXACT_TEXT, null, false)));

		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setTitle("导出任务");
		task.setItems(List.of(item("CURRENCY", 0)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[\"ROLE\"],"
						+ "\"conditions\":{\"fields\":[{\"fieldCode\":\"roleCode\",\"operator\":\"EQ\",\"value\":\"A\"}]}}",
				context);

		assertThat(report.pass()).isTrue();
		assertThat(report.target()).containsEntry("taskId", "5").doesNotContainKey("mode");
		assertThat(report.configSummary()).contains("CURRENCY", "ROLE", "本次候选");
		assertThat(report.conditionSummary()).contains("角色").contains("A");
	}

	@Test
	void continuationEmptyDefCodesWithoutClearIsNoModification() {
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("CURRENCY", 0)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[],\"conditions\":{}}", context);

		assertThat(report.pass()).isTrue();
		assertThat(report.target()).doesNotContainKey("clearDefinitions");
		assertThat(report.configSummary()).isEqualTo("当前：CURRENCY").doesNotContain("本次候选");
	}

	@Test
	void continuationMissingDefCodesWithoutClearIsNoModification() {
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("CURRENCY", 0)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"conditions\":{}}", context);

		assertThat(report.pass()).isTrue();
		assertThat(report.configSummary()).isEqualTo("当前：CURRENCY").doesNotContain("本次候选");
	}

	@Test
	void continuationEmptyDefCodesWithClearIsExplicitEmpty() {
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("CURRENCY", 0)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"clearDefinitions\":true,"
						+ "\"defCodes\":[],\"conditions\":{}}", context);

		assertThat(report.pass()).isTrue();
		assertThat(report.target()).containsEntry("clearDefinitions", true);
		assertThat(report.configSummary()).isEqualTo("当前：CURRENCY；本次候选：（空）");
	}

	@Test
	void continuationMissingDefCodesWithClearIsExplicitEmpty() {
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("CURRENCY", 0)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"clearDefinitions\":true,"
						+ "\"conditions\":{}}", context);

		assertThat(report.pass()).isTrue();
		assertThat(report.configSummary()).contains("本次候选：（空）");
	}

	@Test
	void continuationClearWithNonEmptyDefCodesIsRejected() {
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("CURRENCY", 0)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"clearDefinitions\":true,"
						+ "\"defCodes\":[\"CURRENCY\"],\"conditions\":{}}", context);

		assertThat(report.pass()).isFalse();
		assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.contains("CREATE_CLEAR_DEFINITIONS");
	}

	@Test
	void newCreateWithClearDefinitionsIsRejected() {
		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"clearDefinitions\":true,\"defCodes\":[],\"conditions\":{}}",
				AiContext.empty());

		assertThat(report.pass()).isFalse();
		assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.contains("CREATE_CLEAR_DEFINITIONS");
	}

	@Test
	void clearDefinitionsMustBeBoolean() {
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("CURRENCY", 0)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"clearDefinitions\":\"true\","
						+ "\"defCodes\":[],\"conditions\":{}}", context);

		assertThat(report.pass()).isFalse();
		assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.contains("CREATE_CLEAR_DEFINITIONS");
	}

	@Test
	void noModificationAndClearHaveDifferentReportHashes() {
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("CURRENCY", 0)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport noModification = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[],\"conditions\":{}}", context);
		ToolPreflightService.PreflightReport clear = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"clearDefinitions\":true,"
						+ "\"defCodes\":[],\"conditions\":{}}", context);

		assertThat(noModification.reportHash()).isNotEqualTo(clear.reportHash());
	}

	@Test
	void newEmptyDefCodesStillDefaultsToAll() {
		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[],\"conditions\":{}}", AiContext.empty());

		assertThat(report.pass()).isTrue();
		assertThat(report.configSummary()).isEqualTo("暂未确定");
		assertThat(report.target()).doesNotContainKey("clearDefinitions");
	}

	@Test
	void continuationAddDefCodesUsesTheExactFinalSet() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findByCode("ORDER")).thenReturn(new ConfigDefinition());
		when(definitions.findByCode("ROLE")).thenReturn(new ConfigDefinition());
		TestService validated = new TestService(this.jobService, this.taskFileRepository,
				this.stagingRowRepository, definitions);
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("ORDER", 0)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[\"ORDER\",\"ROLE\"],"
						+ "\"conditions\":{}}", context);

		assertThat(report.pass()).isTrue();
		assertThat(report.configSummary()).isEqualTo("当前：ORDER；本次候选：ORDER、ROLE");
	}

	@Test
	void continuationReplaceDefCodesUsesTheExactFinalSet() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findByCode("ROLE")).thenReturn(new ConfigDefinition());
		TestService validated = new TestService(this.jobService, this.taskFileRepository,
				this.stagingRowRepository, definitions);
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("ORDER", 0)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[\"ROLE\"],"
						+ "\"conditions\":{}}", context);

		assertThat(report.pass()).isTrue();
		assertThat(report.configSummary()).isEqualTo("当前：ORDER；本次候选：ROLE");
	}

	@Test
	void continuationExplicitEmptyDefCodesMeansNoChange() {
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("ORDER", 0)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[],\"conditions\":{}}", context);

		assertThat(report.pass()).isTrue();
		// 现行 contract：续接的空 defCodes 表示"不修改"（清空只由 clearDefinitions 表达），不渲染候选段
		assertThat(report.configSummary()).isEqualTo("当前：ORDER");
	}

	@Test
	void continuationRemoveDefCodesUsesTheExactFinalSet() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findByCode("ORDER")).thenReturn(new ConfigDefinition());
		TestService validated = new TestService(this.jobService, this.taskFileRepository,
				this.stagingRowRepository, definitions);
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("ORDER", 0), item("ROLE", 1)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[\"ORDER\"],\"conditions\":{}}", context);

		assertThat(report.pass()).isTrue();
		assertThat(report.configSummary()).isEqualTo("当前：ORDER、ROLE；本次候选：ORDER");
	}

	@Test
	void continuationWithoutNewContentKeepsTheLatestDraftOnly() {
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("CURRENCY", 0)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"conditions\":{}}", context);

		assertThat(report.pass()).isTrue();
		assertThat(report.target()).containsEntry("taskId", "5").doesNotContainKey("mode");
		assertThat(report.configSummary()).isEqualTo("当前：CURRENCY").doesNotContain("本次候选");
	}

	@Test
	void createTaskExplicitContinuationUsesTheCurrentActiveExportTaskNotItsTitle() {
		Task current = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		current.setTitle("旧标题");
		stubTask(current);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());
		String arguments = "{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,"
				+ "\"title\":\" 完全不同的新标题 \",\"conditions\":{}}";

		ToolPreflightService.PreflightReport eligible = this.service.inspect("create_task", arguments, context);
		assertThat(eligible.pass()).isTrue();
		assertThat(eligible.target()).containsEntry("taskId", "5")
				.doesNotContainKey("mode")
				.containsEntry("title", "旧标题");

		current.setStatus(Task.TaskStatus.COMPLETED);
		ToolPreflightService.PreflightReport completed = this.service.inspect("create_task", arguments, context);
		assertThat(completed.pass()).isFalse();
		assertThat(completed.target()).doesNotContainKey("taskId");

		current.setStatus(Task.TaskStatus.ACTIVE);
		current.setType(Task.TaskType.IMPORT);
		ToolPreflightService.PreflightReport wrongType = this.service.inspect("create_task", arguments, context);
		assertThat(wrongType.pass()).isFalse();

		current.setType(Task.TaskType.EXPORT);
		AiContext otherContext = AiContext.of("export", "EXPORT", "SELECT_DEFS", 7L, "ACTIVE", Map.of());
		ToolPreflightService.PreflightReport notCurrent = this.service.inspect("create_task", arguments, otherContext);
		assertThat(notCurrent.pass()).isFalse();
		assertThat(notCurrent.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.contains("CREATE_CONTINUATION");
	}

	@Test
	void createTaskContinuationEligibilityChangeChangesReportHash() {
		Task current = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		current.setAiCreateKey("ai-created");
		stubTask(current);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());
		String arguments = "{\"type\":\"EXPORT\",\"continuationOfTaskId\":5,\"conditions\":{}}";

		ToolPreflightService.PreflightReport before = this.service.inspect("create_task", arguments, context);
		assertThat(before.pass()).isTrue();
		current.setStatus(Task.TaskStatus.CANCELLED);
		ToolPreflightService.PreflightReport after = this.service.inspect("create_task", arguments, context);

		assertThat(after.pass()).isFalse();
		assertThat(after.target()).doesNotContainKey("taskId");
		assertThat(after.impact()).contains("创建").doesNotContain("续接");
		assertThat(after.reportHash()).as("资格变化必须让执行前复核判旧报告过期").isNotEqualTo(before.reportHash());
	}

	@Test
	void createTaskConditionSummaryIgnoresScopeKeysWithoutBlockingCreate() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findByCode("CURRENCY")).thenReturn(new ConfigDefinition());
		when(definitions.findByCode("REGION")).thenReturn(new ConfigDefinition());
		TestService validated = new TestService(this.jobService, this.taskFileRepository,
				this.stagingRowRepository, definitions);

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"CURRENCY\",\"REGION\"],"
						+ "\"conditions\":{\"scopeKeys\":[\"XN\"]}}", AiContext.empty());

		assertThat(report.pass()).isTrue();
		assertThat(report.conditionSummary()).as("固定 schema 只读 fields，scopeKeys 不参与展示").isEqualTo("暂未确定");
		assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.containsExactly("CREATE_TYPE", "CREATE_DEF_CODES");
	}

	@Test
	void confirmedExportRefreshesPreflightSummaryAndHashWhenFiltersAreCleared() throws Exception {
		ToolPreflightService validated = createConditionValidationService();
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("CURRENCY", 0)));
		stubTask(task);
		List<ExportJobInput.Item> cny = List.of(new ExportJobInput.Item("CURRENCY", Map.of("fields", List.of(
				Map.of("fieldCode", "code", "operator", "EQ", "value", "CNY")))));
		String arguments = com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.writeValueAsString(Map.of(
				"taskId", 5L, "items", cny, "currentValues", cny, "revision", 1L,
				"fingerprint", ToolPreflightService.exportFingerprint(5L, cny)));
		AiContext context = AiContext.of("export", "EXPORT", "EXPORT", 5L, "ACTIVE", Map.of());
		PendingToolCall pending = new PendingToolCall();
		pending.setName("start_export");
		pending.setKind(PendingToolCall.KIND_CONFIRM);
		pending.setArguments(arguments);
		pending.setPreflight(validated.inspect("start_export", arguments, context).asMap());
		assertThat(pending.getPreflight().get("conditionSummary")).isEqualTo("已设置筛选条件");
		String oldHash = String.valueOf(pending.getPreflight().get("reportHash"));

		validated.refreshConfirmedExport(pending, context,
				new ExportFilterDraftStore.Draft(List.of(new ExportJobInput.Item("CURRENCY", Map.of())), 2L),
				ToolPreflightService.ExportStepPolicy.EXPORT_ONLY);

		assertThat(pending.getPreflight().get("conditionSummary")).isEqualTo("不筛选（全部数据）");
		assertThat(pending.getPreflight().get("reportHash")).isNotEqualTo(oldHash);
		assertThat(pending.getPreflight().get("reportHash"))
				.isEqualTo(validated.inspect("start_export", pending.getArguments(), context).reportHash());
	}

	@Test
	void createTaskSummariesAreNotDeterminedWithoutFacts() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport missing = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"title\":\"创建导出配置任务\",\"defCodes\":[],\"conditions\":{}}",
				AiContext.empty());
		assertThat(missing.asMap().get("configSummary")).isEqualTo("暂未确定");
		assertThat(missing.conditionSummary()).isEqualTo("暂未确定");

		ToolPreflightService.PreflightReport explicitEmpty = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"title\":\"创建导出配置任务\",\"defCodes\":[],\"conditions\":{}}",
				AiContext.empty());
		assertThat(explicitEmpty.asMap().get("configSummary")).isEqualTo("暂未确定");
		assertThat(explicitEmpty.conditionSummary()).isEqualTo("暂未确定");
	}

	@Test
	void createTaskConfigSummaryUsesActualCodesAndNamesInOrder() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\",\"MERP_HTAX_SS_030\"],"
						+ "\"conditions\":{}}", AiContext.empty());

		assertThat(report.asMap().get("configSummary"))
				.isEqualTo("MERP_HTAX_SS_140（税则配置）、MERP_HTAX_SS_030（计税单元配置）");
		assertThat(report.conditionSummary()).isEqualTo("暂未确定");
		assertThat(report.target()).doesNotContainKeys("configSummary", "conditionSummary");
	}

	@Test
	void createTaskConditionSummaryRendersSchemaLabelAndJoinsValues() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());

		assertThat(report.asMap().get("configSummary")).isEqualTo("MERP_HTAX_SS_140（税则配置）");
		assertThat(report.conditionSummary()).isEqualTo("计税单元A：0021");
	}

	@Test
	void createTaskConditionSummaryPrefersEntryDefCodeSchema() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\",\"MERP_HTAX_SS_030\"],"
						+ "\"conditions\":{\"fields\":[{\"defCode\":\"MERP_HTAX_SS_030\","
						+ "\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());

		assertThat(report.conditionSummary()).isEqualTo("计税单元B：0021");
	}

	@Test
	void createTaskConditionSummaryStopsCandidateSearchWhenFirstHitHasNullLabel() {
		ToolPreflightService service = createSummaryService();
		ExportFilterDefinition nullLabelDefinition = mock(ExportFilterDefinition.class);
		when(nullLabelDefinition.key()).thenReturn("taxCalcCommunityCode");
		when(nullLabelDefinition.label()).thenReturn(null);
		when(this.summarySchemas.schemaFor("MERP_HTAX_SS_140")).thenReturn(List.of(nullLabelDefinition));

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\",\"MERP_HTAX_SS_030\"],"
						+ "\"conditions\":{\"fields\":[{\"fieldCode\":\"taxCalcCommunityCode\","
						+ "\"operator\":\"IN\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());

		assertThat(report.conditionSummary())
				.as("命中但 label 为空即停止候选搜索，不落到下一个配置或公共筛选")
				.isEqualTo("暂未确定");
	}

	@Test
	void createTaskConditionSummaryFallsBackToCommonFiltersWhenNoDefCodes() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());

		assertThat(report.asMap().get("configSummary")).isEqualTo("暂未确定");
		assertThat(report.conditionSummary()).isEqualTo("计税单元：0021");
	}

	@Test
	void explicitNullDefCodePublicConditionSummaryAndSelectionRebuildTreatAsUnspecified() {
		ToolPreflightService summaryService = createSummaryService();
		ToolPreflightService.PreflightReport report = summaryService.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"],"
						+ "\"defCode\":null}]}}",
				AiContext.empty());
		assertThat(report.conditionSummary()).isEqualTo("计税单元A：0021");

		ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
		when(schemas.schemaFor("A")).thenReturn(List.of(new ExportFilterDefinition(
				"taxCalcCommunityCode", "计税单元A", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.schemaFor("B")).thenReturn(List.of(new ExportFilterDefinition(
				"taxCalcCommunityCode", "计税单元B", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.displayNameFor("A")).thenReturn("配置A");
		when(schemas.displayNameFor("B")).thenReturn("配置B");
		when(schemas.levelFor("A")).thenReturn("GLOBAL");
		when(schemas.levelFor("B")).thenReturn("GLOBAL");
		ToolPreflightService preflight = prepareExportService(schemas, exportTask(List.of("A", "B")));
		ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
		preflight.setExportFilterDraftStore(draftStore);
		when(draftStore.read("session-export", "run-export"))
				.thenReturn(new ExportFilterDraftStore.Draft(List.of(), 2L));
		when(draftStore.write(eq("session-export"), eq("run-export"), anyList()))
				.thenAnswer(invocation -> new ExportFilterDraftStore.Draft(invocation.getArgument(2), 3L));
		AiContext context = AiContext.of("export", "EXPORT", "EXPORT", 42L, "ACTIVE", Map.of(
				RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS,
				"{\"fields\":[{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"],"
						+ "\"defCode\":null}]}"));

		JsonNode values = read(preflight.prepareExport("session-export", "run-export",
				"{\"taskId\":\"42\"}", context)).path("currentValues");
		assertThat(values).hasSize(2);
		assertThat(values.get(0).path("conditions").path("taxCalcCommunityCode").toString())
				.isEqualTo("[\"0021\"]");
		assertThat(values.get(1).path("conditions").path("taxCalcCommunityCode").toString())
				.isEqualTo("[\"0021\"]");
	}

	@Test
	void createTaskConditionSummaryKeepsConfigLabelPrecedenceAndRejectsNamedUnselected() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport configured = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());
		assertThat(configured.conditionSummary()).as("配置专属标签优先于公共筛选标签").isEqualTo("计税单元A：0021");

		ToolPreflightService.PreflightReport namedUnselected = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"defCode\":\"MERP_HTAX_SS_030\",\"fieldCode\":\"taxCalcCommunityCode\","
						+ "\"operator\":\"IN\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());
		assertThat(namedUnselected.conditionSummary()).as("指名但未选的配置项保持 fail-closed").isEqualTo("暂未确定");
	}

	@Test
	void createTaskConditionSummaryIsNotDeterminedForUnknownOrMalformedEntries() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport unknownOperator = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"NOPE\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());
		assertThat(unknownOperator.conditionSummary()).isEqualTo("暂未确定");

		ToolPreflightService.PreflightReport unknownField = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"noSuchField\",\"operator\":\"EQ\",\"value\":\"x\"}]}}",
				AiContext.empty());
		assertThat(unknownField.conditionSummary()).isEqualTo("暂未确定");

		ToolPreflightService.PreflightReport objectValue = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"EQ\",\"value\":{\"a\":1}}]}}",
				AiContext.empty());
		assertThat(objectValue.conditionSummary()).isEqualTo("暂未确定");
	}

	@Test
	void createTaskSummaryDoesNotChangeTargetOrReportHash() {
		ToolPreflightService service = createSummaryService();
		String arguments = "{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{}}";

		ToolPreflightService.PreflightReport first = service.inspect("create_task", arguments, AiContext.empty());
		when(this.summarySchemas.displayNameFor("MERP_HTAX_SS_140")).thenReturn("改名后的配置项");
		ToolPreflightService.PreflightReport second = service.inspect("create_task", arguments, AiContext.empty());

		assertThat(second.asMap().get("configSummary")).isEqualTo("MERP_HTAX_SS_140（改名后的配置项）");
		assertThat(second.target()).isEqualTo(first.target());
		assertThat(second.reportHash()).isEqualTo(first.reportHash());
	}

	@Test
	void createTaskConfigSummaryOmitsDuplicateNameWhenDisplayNameIsCode() {
		ToolPreflightService service = createSummaryService();
		when(this.summarySchemas.displayNameFor("MERP_HTAX_SS_140")).thenReturn("MERP_HTAX_SS_140");

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{}}", AiContext.empty());

		assertThat(report.asMap().get("configSummary")).isEqualTo("MERP_HTAX_SS_140");
	}

	@Test
	void createTaskConfigSummaryIsNotDeterminedForMixedInvalidDefCodes() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\",5],\"conditions\":{}}", AiContext.empty());

		assertThat(report.asMap().get("configSummary")).isEqualTo("暂未确定");
	}

	@Test
	void createTaskConditionSummaryIsNotDeterminedForMalformedDefCode() {
		ToolPreflightService service = createSummaryService();
		for (String defCode : List.of("123", "{}", "\"  \"")) {
			ToolPreflightService.PreflightReport report = service.inspect("create_task",
					"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\",\"MERP_HTAX_SS_030\"],"
							+ "\"conditions\":{\"fields\":[{\"defCode\":" + defCode + ","
							+ "\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}",
					AiContext.empty());
			assertThat(report.conditionSummary()).as("defCode=" + defCode).isEqualTo("暂未确定");
		}
		ToolPreflightService.PreflightReport explicitNull = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\",\"MERP_HTAX_SS_030\"],"
						+ "\"conditions\":{\"fields\":[{\"defCode\":null,"
						+ "\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());
		assertThat(explicitNull.conditionSummary()).as("defCode=null 视为缺省并回退候选配置").isEqualTo("计税单元A：0021");
	}

	@Test
	void createTaskConditionSummaryIsNotDeterminedForEmptyArrayValue() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\",\"\"]}]}}",
				AiContext.empty());

		assertThat(report.conditionSummary()).isEqualTo("暂未确定");
	}

	@Test
	void summaryShowsExplicitConfigCodeNameAndCondition() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());

		assertThat(report.asMap().get("configSummary")).isEqualTo("MERP_HTAX_SS_140（税则配置）");
		assertThat(report.conditionSummary()).isEqualTo("计税单元A：0021");
	}

	@Test
	void summaryShowsNotDeterminedWhenUnspecified() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"title\":\"季度导出\",\"defCodes\":[],\"conditions\":{}}", AiContext.empty());

		assertThat(String.valueOf(report.asMap().get("configSummary"))).isEqualTo("暂未确定").doesNotContain("全部");
		assertThat(report.conditionSummary()).isEqualTo("暂未确定");
	}

	@Test
	void summaryDefaultsUnspecifiedConditionFieldToCommonTaxUnit() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"operator\":\"IN\",\"value\":[\"0021\"]}]}}", AiContext.empty());

		assertThat(report.conditionSummary()).isEqualTo("计税单元A：0021");
	}

	@Test
	void unrecognizedConditionsDoNotProduceCreateEntryClarification() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"type\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"missing\",\"operator\":\"EQ\",\"value\":\"x\"}]}}", AiContext.empty());

		assertThat(report.pass()).isTrue();
		assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.containsExactly("CREATE_TYPE", "CREATE_DEF_CODES");
		assertThat(report.conditionSummary()).isEqualTo("暂未确定");
		assertThat(report.asMap().toString())
				.doesNotContain("CREATE_ENTRY_CLARIFICATION_REQUIRED", "CREATE_TASK_REFERENCES_UNRESOLVED");
	}

	@Test
	void prepareExportSanitizesStoredPrefillInsteadOfBlockingTheCard() throws Exception {
		ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
		when(schemas.schemaFor("CURRENCY")).thenReturn(List.of(new ExportFilterDefinition(
				"code", "编码", ExportFilterControl.EXACT_TEXT, null, false)));
		when(schemas.displayNameFor("CURRENCY")).thenReturn("货币字典");
		when(schemas.levelFor("CURRENCY")).thenReturn("GLOBAL");
		ToolPreflightService preflight = prepareExportService(schemas);
		ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
		preflight.setExportFilterDraftStore(draftStore);
		when(draftStore.read("session-export", "run-export")).thenReturn(new ExportFilterDraftStore.Draft(List.of(
				new ExportJobInput.Item("CURRENCY", Map.of("code", "CNY", "unknown", "x"))), 3L));
		when(draftStore.write(eq("session-export"), eq("run-export"), anyList()))
				.thenAnswer(invocation -> new ExportFilterDraftStore.Draft(invocation.getArgument(2), 4L));

		JsonNode arguments = read(preflight.prepareExport("session-export", "run-export",
				"{\"taskId\":\"42\"}", AiContext.empty()));

		JsonNode conditions = arguments.path("currentValues").get(0).path("conditions");
		assertThat(conditions.path("code").asText()).isEqualTo("CNY");
		assertThat(conditions.has("unknown")).isFalse();
		assertThat(arguments.path("revision").asText()).isEqualTo("4");
	}

	@Test
	void prepareExportDropsUnusablePrefillButStillEmitsTheCard() throws Exception {
		ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
		when(schemas.schemaFor("CURRENCY")).thenReturn(List.of(new ExportFilterDefinition(
				"enableFlag", "有效标识", ExportFilterControl.SINGLE_SELECT, "test-options", false)));
		when(schemas.displayNameFor("CURRENCY")).thenReturn("货币字典");
		when(schemas.levelFor("CURRENCY")).thenReturn("GLOBAL");
		ExportFilterOptionService options = mock(ExportFilterOptionService.class);
		when(options.options("test-options")).thenReturn(List.of(Map.of("value", "Y"), Map.of("value", "N")));
		ToolPreflightService preflight = prepareExportService(schemas, options);
		ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
		preflight.setExportFilterDraftStore(draftStore);
		when(draftStore.read("session-export", "run-export")).thenReturn(new ExportFilterDraftStore.Draft(List.of(
				new ExportJobInput.Item("CURRENCY", Map.of("enableFlag", "NOPE"))), 3L));
		when(draftStore.write(eq("session-export"), eq("run-export"), anyList()))
				.thenAnswer(invocation -> new ExportFilterDraftStore.Draft(invocation.getArgument(2), 4L));

		JsonNode arguments = read(preflight.prepareExport("session-export", "run-export",
				"{\"taskId\":\"42\"}", AiContext.empty()));

		assertThat(arguments.path("currentValues").get(0).path("conditions").isEmpty()).isTrue();
		assertThat(arguments.path("revision").asText()).isEqualTo("4");
	}

	@Test
	void prepareExportKeepsPublicConditionWhenSelectionComesLater() throws Exception {
		ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
		when(schemas.schemaFor("CURRENCY")).thenReturn(List.of(new ExportFilterDefinition(
				"taxCalcCommunityCode", "计税单元", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.displayNameFor("CURRENCY")).thenReturn("货币字典");
		when(schemas.levelFor("CURRENCY")).thenReturn("GLOBAL");
		ToolPreflightService preflight = prepareExportService(schemas);
		ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
		preflight.setExportFilterDraftStore(draftStore);
		when(draftStore.read("session-export", "run-export"))
				.thenReturn(new ExportFilterDraftStore.Draft(List.of(), 2L));
		when(draftStore.write(eq("session-export"), eq("run-export"), anyList()))
				.thenAnswer(invocation -> new ExportFilterDraftStore.Draft(invocation.getArgument(2), 3L));
		AiContext context = AiContext.of("export", "EXPORT", "EXPORT", 42L, "ACTIVE", Map.of(
				RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS,
				"{\"fields\":[{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}"));

		JsonNode arguments = read(preflight.prepareExport("session-export", "run-export",
				"{\"taskId\":\"42\"}", context));

		JsonNode conditions = arguments.path("currentValues").get(0).path("conditions");
		assertThat(conditions.path("taxCalcCommunityCode").toString()).isEqualTo("[\"0021\"]");
		assertThat(arguments.path("revision").asText()).isEqualTo("3");
	}

	@Test
	void prepareExportRebuildsMixedNoDefinitionConditionsAfterSelection() throws Exception {
		ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
		when(schemas.schemaFor("A")).thenReturn(List.of(
				new ExportFilterDefinition("code", "编码", ExportFilterControl.EXACT_TEXT, null, false),
				new ExportFilterDefinition("taxCalcCommunityCode", "计税单元",
						ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.schemaFor("B")).thenReturn(List.of(new ExportFilterDefinition(
				"taxCalcCommunityCode", "计税单元", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.displayNameFor("A")).thenReturn("配置A");
		when(schemas.displayNameFor("B")).thenReturn("配置B");
		when(schemas.levelFor("A")).thenReturn("GLOBAL");
		when(schemas.levelFor("B")).thenReturn("GLOBAL");
		ToolPreflightService preflight = prepareExportService(schemas, exportTask(List.of("A", "B")));
		ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
		preflight.setExportFilterDraftStore(draftStore);
		when(draftStore.read("session-export", "run-export"))
				.thenReturn(new ExportFilterDraftStore.Draft(List.of(), 2L));
		when(draftStore.write(eq("session-export"), eq("run-export"), anyList()))
				.thenAnswer(invocation -> new ExportFilterDraftStore.Draft(invocation.getArgument(2), 3L));
		AiContext context = AiContext.of("export", "EXPORT", "EXPORT", 42L, "ACTIVE", Map.of(
				RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS,
				"{\"fields\":["
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]},"
						+ "{\"fieldCode\":\"货币代码\",\"operator\":\"EQ\",\"value\":\"CNY\"}]}"));

		JsonNode arguments = read(preflight.prepareExport("session-export", "run-export",
				"{\"taskId\":\"42\"}", context));

		JsonNode values = arguments.path("currentValues");
		assertThat(values).hasSize(2);
		assertThat(values.get(0).path("defCode").asText()).isEqualTo("A");
		assertThat(values.get(0).path("conditions").path("taxCalcCommunityCode").toString())
				.isEqualTo("[\"0021\"]");
		assertThat(values.get(0).path("conditions").has("货币代码")).isFalse();
		assertThat(values.get(1).path("defCode").asText()).isEqualTo("B");
		assertThat(values.get(1).path("conditions").path("taxCalcCommunityCode").toString())
				.isEqualTo("[\"0021\"]");
		assertThat(values.get(1).path("conditions").has("货币代码")).isFalse();
	}

	@Test
	void prepareExportRebuildsPublicConditionForNewlySelectedConfiguration() throws Exception {
		ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
		when(schemas.schemaFor("A")).thenReturn(List.of(new ExportFilterDefinition(
				"code", "编码", ExportFilterControl.EXACT_TEXT, null, false),
				new ExportFilterDefinition("taxCalcCommunityCode", "计税单元",
						ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.schemaFor("B")).thenReturn(List.of(new ExportFilterDefinition(
				"taxCalcCommunityCode", "计税单元", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.displayNameFor("A")).thenReturn("配置A");
		when(schemas.displayNameFor("B")).thenReturn("配置B");
		when(schemas.levelFor("A")).thenReturn("GLOBAL");
		when(schemas.levelFor("B")).thenReturn("GLOBAL");
		ToolPreflightService preflight = prepareExportService(schemas, exportTask(List.of("A", "B")));
		ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
		preflight.setExportFilterDraftStore(draftStore);
		when(draftStore.read("session-export", "run-export")).thenReturn(new ExportFilterDraftStore.Draft(List.of(
				new ExportJobInput.Item("A", Map.of("code", "A1", "taxCalcCommunityCode", List.of("0021")))), 2L));
		when(draftStore.write(eq("session-export"), eq("run-export"), anyList()))
				.thenAnswer(invocation -> new ExportFilterDraftStore.Draft(invocation.getArgument(2), 3L));
		AiContext context = AiContext.of("export", "EXPORT", "EXPORT", 42L, "ACTIVE", Map.of(
				RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS,
				"{\"fields\":[{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}"));

		JsonNode arguments = read(preflight.prepareExport("session-export", "run-export",
				"{\"taskId\":\"42\"}", context));

		JsonNode values = arguments.path("currentValues");
		assertThat(values.get(0).path("defCode").asText()).isEqualTo("A");
		assertThat(values.get(0).path("conditions").path("code").asText()).isEqualTo("A1");
		assertThat(values.get(1).path("defCode").asText()).isEqualTo("B");
		assertThat(values.get(1).path("conditions").path("taxCalcCommunityCode").toString())
				.isEqualTo("[\"0021\"]");
	}

	@Test
	void prepareExportDoesNotRefillExistingEmptyDraftItem() throws Exception {
		ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
		when(schemas.schemaFor("CURRENCY")).thenReturn(List.of(new ExportFilterDefinition(
				"taxCalcCommunityCode", "计税单元", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.displayNameFor("CURRENCY")).thenReturn("货币字典");
		when(schemas.levelFor("CURRENCY")).thenReturn("GLOBAL");
		ToolPreflightService preflight = prepareExportService(schemas);
		ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
		preflight.setExportFilterDraftStore(draftStore);
		when(draftStore.read("session-export", "run-export")).thenReturn(new ExportFilterDraftStore.Draft(List.of(
				new ExportJobInput.Item("CURRENCY", Map.of())), 2L));
		when(draftStore.write(eq("session-export"), eq("run-export"), anyList()))
				.thenAnswer(invocation -> new ExportFilterDraftStore.Draft(invocation.getArgument(2), 3L));
		AiContext context = AiContext.of("export", "EXPORT", "EXPORT", 42L, "ACTIVE", Map.of(
				RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS,
				"{\"fields\":[{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}"));

		JsonNode arguments = read(preflight.prepareExport("session-export", "run-export",
				"{\"taskId\":\"42\"}", context));

		assertThat(arguments.path("currentValues").get(0).path("conditions").isEmpty()).isTrue();
	}

	@Test
	void prepareExportKeepsUnreadableDraftBlocked() {
		ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
		when(schemas.schemaFor("CURRENCY")).thenReturn(List.of(new ExportFilterDefinition(
				"code", "编码", ExportFilterControl.EXACT_TEXT, null, false)));
		ToolPreflightService preflight = prepareExportService(schemas);
		ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
		preflight.setExportFilterDraftStore(draftStore);
		when(draftStore.read("session-export", "run-export")).thenThrow(new IllegalStateException("read failed"));

		assertThatThrownBy(() -> preflight.prepareExport("session-export", "run-export",
				"{\"taskId\":\"42\"}", AiContext.empty()))
				.isInstanceOf(RunContextRefresher.ExportFilterDraftWriteException.class);
		verify(draftStore, never()).write(anyString(), anyString(), anyList());
	}

	// ── helpers ────────────────────────────────────────────────────────────

	@Test
	void replaceImpactRejectsStagedRowsOverLimitAcrossItemsBeforeReadingStagingLists() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findByCode("ORDER")).thenReturn(globalDefinition("ORDER"));
		when(definitions.findByCode("ORDER_LINE")).thenReturn(globalDefinition("ORDER_LINE"));
		ConfigDataRowRepository dataRows = mock(ConfigDataRowRepository.class);
		TestService replaceService = publishReplaceService(definitions, dataRows);
		Task task = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("ORDER", 0), item("ORDER_LINE", 1)));
		task.setSettingsJson("{\"importMode\":\"REPLACE\"}");
		stubTask(task);
		when(this.stagingRowRepository.countByTaskIdAndDefCode(5L, "ORDER")).thenReturn(25_001L);
		when(this.stagingRowRepository.countByTaskIdAndDefCode(5L, "ORDER_LINE")).thenReturn(25_001L);

		assertThatThrownBy(() -> replaceService.inspect("start_publish", "{\"taskId\":5}"))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("50000");
		verify(this.stagingRowRepository, never()).findByTaskIdAndDefCode(anyLong(), anyString());
		verify(dataRows, never()).findRowsInScopePaged(anyString(), anyString(), any(), any(Pageable.class));
	}

	@Test
	void replaceImpactSharesPageBudgetAcrossAllItemsAndScopes() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findByCode("ORDER")).thenReturn(globalDefinition("ORDER"));
		when(definitions.findByCode("ORDER_LINE")).thenReturn(globalDefinition("ORDER_LINE"));
		ConfigDataRowRepository dataRows = mock(ConfigDataRowRepository.class);
		java.util.List<String> requested = new java.util.ArrayList<>();
		when(dataRows.findRowsInScopePaged(anyString(), anyString(), anyString(), any(Pageable.class)))
				.thenAnswer(invocation -> {
					String defCode = invocation.getArgument(0);
					String scopeKey = invocation.getArgument(2);
					Pageable pageable = invocation.getArgument(3);
					requested.add(defCode + ":" + scopeKey + ":" + pageable.getPageNumber());
					ConfigDataRow row = new ConfigDataRow();
					row.setDefCode(defCode);
					row.setScopeType("GLOBAL");
					row.setScopeKey(scopeKey);
					row.setRowKey("k-" + pageable.getPageNumber());
					boolean hasNext = pageable.getPageNumber() < 29;
					long total = hasNext ? 1_000_000L : pageable.getOffset() + 1;
					return new PageImpl<>(List.of(row), pageable, total);
				});
		TestService replaceService = publishReplaceService(definitions, dataRows);
		Task task = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("ORDER", 0), item("ORDER_LINE", 1)));
		task.setSettingsJson("{\"importMode\":\"REPLACE\"}");
		stubTask(task);
		when(this.stagingRowRepository.countByTaskIdAndDefCode(5L, "ORDER")).thenReturn(2L);
		when(this.stagingRowRepository.countByTaskIdAndDefCode(5L, "ORDER_LINE")).thenReturn(2L);
		when(this.stagingRowRepository.findByTaskIdAndDefCode(5L, "ORDER"))
				.thenReturn(List.of(stagedReplaceRow("ORDER", "S1", "k1"),
						stagedReplaceRow("ORDER", "S2", "k2")));
		when(this.stagingRowRepository.findByTaskIdAndDefCode(5L, "ORDER_LINE"))
				.thenReturn(List.of(stagedReplaceRow("ORDER_LINE", "S3", "k3"),
						stagedReplaceRow("ORDER_LINE", "S4", "k4")));

		assertThatThrownBy(() -> replaceService.inspect("start_publish", "{\"taskId\":5}"))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("100");
		assertThat(requested).hasSize(100);
	}

	@Test
	void replaceImpactSharesRowBudgetAcrossAllItemsAndScopes() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findByCode("ORDER")).thenReturn(globalDefinition("ORDER"));
		when(definitions.findByCode("ORDER_LINE")).thenReturn(globalDefinition("ORDER_LINE"));
		ConfigDataRowRepository dataRows = mock(ConfigDataRowRepository.class);
		Page<ConfigDataRow> firstPage = pageWithRows("ORDER", "S1", 30_000);
		Page<ConfigDataRow> secondPage = pageWithRows("ORDER_LINE", "S2", 20_001);
		when(dataRows.findRowsInScopePaged(eq("ORDER"), eq("GLOBAL"), eq("S1"), any(Pageable.class)))
				.thenReturn(firstPage);
		when(dataRows.findRowsInScopePaged(eq("ORDER_LINE"), eq("GLOBAL"), eq("S2"), any(Pageable.class)))
				.thenReturn(secondPage);
		TestService replaceService = publishReplaceService(definitions, dataRows);
		Task task = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("ORDER", 0), item("ORDER_LINE", 1)));
		task.setSettingsJson("{\"importMode\":\"REPLACE\"}");
		stubTask(task);
		when(this.stagingRowRepository.countByTaskIdAndDefCode(5L, "ORDER")).thenReturn(1L);
		when(this.stagingRowRepository.countByTaskIdAndDefCode(5L, "ORDER_LINE")).thenReturn(1L);
		when(this.stagingRowRepository.findByTaskIdAndDefCode(5L, "ORDER"))
				.thenReturn(List.of(stagedReplaceRow("ORDER", "S1", "keep-1")));
		when(this.stagingRowRepository.findByTaskIdAndDefCode(5L, "ORDER_LINE"))
				.thenReturn(List.of(stagedReplaceRow("ORDER_LINE", "S2", "keep-2")));

		assertThatThrownBy(() -> replaceService.inspect("start_publish", "{\"taskId\":5}"))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("50000");
	}

	@Test
	void replaceImpactRejectsHundredPagesWithNextPageAndDoesNotReadPage101() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findByCode("ORDER")).thenReturn(globalDefinition());
		ConfigDataRowRepository dataRows = mock(ConfigDataRowRepository.class);
		java.util.List<Integer> requestedPages = new java.util.ArrayList<>();
		when(dataRows.findRowsInScopePaged(eq("ORDER"), eq("GLOBAL"), isNull(), any(Pageable.class)))
				.thenAnswer(invocation -> {
					Pageable pageable = invocation.getArgument(3);
					requestedPages.add(pageable.getPageNumber());
					ConfigDataRow row = new ConfigDataRow();
					row.setDefCode("ORDER");
					row.setScopeType("GLOBAL");
					row.setRowKey("k-" + pageable.getPageNumber());
					return new PageImpl<>(List.of(row), pageable, 1_000_000L);
				});
		TestService replaceService = publishReplaceService(definitions, dataRows);
		Task task = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("ORDER", 0)));
		task.setSettingsJson("{\"importMode\":\"REPLACE\"}");
		stubTask(task);
		when(this.stagingRowRepository.countByTaskIdAndDefCode(5L, "ORDER")).thenReturn(1L);
		when(this.stagingRowRepository.findByTaskIdAndDefCode(5L, "ORDER"))
				.thenReturn(List.of(stagedReplaceRow("ORDER")));

		assertThatThrownBy(() -> replaceService.inspect("start_publish", "{\"taskId\":5}"))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("100");
		assertThat(requestedPages).hasSize(100);
		assertThat(requestedPages.getLast()).isEqualTo(99);
	}

	@Test
	void replaceImpactRejectsMoreThanFiftyThousandRows() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findByCode("ORDER")).thenReturn(globalDefinition());
		ConfigDataRowRepository dataRows = mock(ConfigDataRowRepository.class);
		ConfigDataRow row = new ConfigDataRow();
		row.setDefCode("ORDER");
		row.setScopeType("GLOBAL");
		row.setRowKey("k");
		Page<ConfigDataRow> page = mock(Page.class);
		when(page.getContent()).thenReturn(java.util.Collections.nCopies(50_001, row));
		when(page.hasNext()).thenReturn(false);
		when(dataRows.findRowsInScopePaged(eq("ORDER"), eq("GLOBAL"), isNull(), any(Pageable.class)))
				.thenReturn(page);
		TestService replaceService = publishReplaceService(definitions, dataRows);
		Task task = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("ORDER", 0)));
		task.setSettingsJson("{\"importMode\":\"REPLACE\"}");
		stubTask(task);
		when(this.stagingRowRepository.countByTaskIdAndDefCode(5L, "ORDER")).thenReturn(1L);
		when(this.stagingRowRepository.findByTaskIdAndDefCode(5L, "ORDER"))
				.thenReturn(List.of(stagedReplaceRow("ORDER")));

		assertThatThrownBy(() -> replaceService.inspect("start_publish", "{\"taskId\":5}"))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("50000");
	}

	@Test
	void replaceImpactPropagatesDatabaseFailureInsteadOfUnknownFallback() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findByCode("ORDER")).thenReturn(globalDefinition());
		ConfigDataRowRepository dataRows = mock(ConfigDataRowRepository.class);
		when(dataRows.findRowsInScopePaged(eq("ORDER"), eq("GLOBAL"), isNull(), any(Pageable.class)))
				.thenThrow(new IllegalStateException("db down"));
		TestService replaceService = publishReplaceService(definitions, dataRows);
		Task task = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("ORDER", 0)));
		task.setSettingsJson("{\"importMode\":\"REPLACE\"}");
		stubTask(task);
		when(this.stagingRowRepository.countByTaskIdAndDefCode(5L, "ORDER")).thenReturn(1L);
		when(this.stagingRowRepository.findByTaskIdAndDefCode(5L, "ORDER"))
				.thenReturn(List.of(stagedReplaceRow("ORDER")));

		assertThatThrownBy(() -> replaceService.inspect("start_publish", "{\"taskId\":5}"))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageContaining("db down");
	}

	@Test
	void replaceImpactWithZeroExistingRowsSucceeds() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findByCode("ORDER")).thenReturn(globalDefinition());
		ConfigDataRowRepository dataRows = mock(ConfigDataRowRepository.class);
		when(dataRows.findRowsInScopePaged(eq("ORDER"), eq("GLOBAL"), isNull(), any(Pageable.class)))
				.thenReturn(Page.empty());
		TestService replaceService = publishReplaceService(definitions, dataRows);
		Task task = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("ORDER", 0)));
		task.setSettingsJson("{\"importMode\":\"REPLACE\"}");
		stubTask(task);
		when(this.stagingRowRepository.countByTaskIdAndDefCode(5L, "ORDER")).thenReturn(0L);
		when(this.stagingRowRepository.findByTaskIdAndDefCode(5L, "ORDER"))
				.thenReturn(List.of(stagedReplaceRow("ORDER")));

		ToolPreflightService.PreflightReport report = replaceService.inspect("start_publish", "{\"taskId\":5}");

		assertThat(report.pass()).isTrue();
		assertThat(report.impact()).isEqualTo(
				"将发布 1 个配置项 · 写入/替换 0 行暂存数据，范围内替换将删除 0 行既有数据");
	}

	private TestService publishReplaceService(DefinitionService definitions, ConfigDataRowRepository dataRows) {
		TestService replaceService = new TestService(this.jobService, this.taskFileRepository,
				this.stagingRowRepository, definitions);
		ReflectionTestUtils.setField(replaceService, "dataRowRepository", dataRows);
		return replaceService;
	}

	private static ConfigDefinition globalDefinition() {
		return globalDefinition("ORDER");
	}

	private static ConfigDefinition globalDefinition(String code) {
		ConfigDefinition definition = new ConfigDefinition();
		definition.setCode(code);
		definition.setLevel(ConfigDefinition.ConfigLevel.GLOBAL);
		return definition;
	}

	@SuppressWarnings("unchecked")
	private static Page<ConfigDataRow> pageWithRows(String defCode, String scopeKey, int count) {
		ConfigDataRow row = new ConfigDataRow();
		row.setDefCode(defCode);
		row.setScopeType("GLOBAL");
		row.setScopeKey(scopeKey);
		row.setRowKey("existing");
		Page<ConfigDataRow> page = mock(Page.class);
		when(page.getContent()).thenReturn(java.util.Collections.nCopies(count, row));
		when(page.hasNext()).thenReturn(false);
		return page;
	}

	private static ConfigStagingRow stagedReplaceRow(String defCode) {
		return stagedReplaceRow(defCode, null, "keep");
	}

	private static ConfigStagingRow stagedReplaceRow(String defCode, String scopeKey, String rowKey) {
		ConfigStagingRow row = new ConfigStagingRow();
		row.setTaskId(5L);
		row.setDefCode(defCode);
		row.setScopeType("GLOBAL");
		row.setScopeKey(scopeKey);
		row.setRowKey(rowKey);
		row.setDataJson("{}");
		return row;
	}

	private ToolPreflightService prepareExportService(ExportFilterSchemaService schemas) {
		return prepareExportService(schemas, mock(ExportFilterOptionService.class), exportTask(List.of("CURRENCY")));
	}

	private ToolPreflightService prepareExportService(ExportFilterSchemaService schemas,
			ExportFilterOptionService options) {
		return prepareExportService(schemas, options, exportTask(List.of("CURRENCY")));
	}

	private ToolPreflightService prepareExportService(ExportFilterSchemaService schemas, Task task) {
		return prepareExportService(schemas, mock(ExportFilterOptionService.class), task);
	}

	private ToolPreflightService prepareExportService(ExportFilterSchemaService schemas,
			ExportFilterOptionService options, Task task) {
		when(this.jobService.findTask(42L)).thenReturn(Optional.of(task));
		TestService preflight = new TestService(this.jobService, this.taskFileRepository,
				this.stagingRowRepository, mock(DefinitionService.class));
		preflight.setExportFilterSchemaService(schemas);
		preflight.setExportFilterOptionService(options);
		preflight.setExportFilterConditionValidator(new ExportFilterConditionValidator(schemas, options));
		return preflight;
	}

	private static Task exportTask(List<String> defCodes) {
		Task task = new Task();
		task.setId(42L);
		task.setType(Task.TaskType.EXPORT);
		task.setStatus(Task.TaskStatus.ACTIVE);
		task.setCurrentStep("EXPORT");
		List<TaskItem> items = new java.util.ArrayList<>();
		for (int index = 0; index < defCodes.size(); index++) {
			items.add(item(defCodes.get(index), index));
		}
		task.setItems(items);
		return task;
	}

	private static JsonNode read(String json) {
		try {
			return com.example.configmgr.ai.config.AiJsonUtils.OBJECT_MAPPER.readTree(json);
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	private ToolPreflightService createSummaryService() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findByCode("MERP_HTAX_SS_140")).thenReturn(new ConfigDefinition());
		when(definitions.findByCode("MERP_HTAX_SS_030")).thenReturn(new ConfigDefinition());
		TestService service = new TestService(this.jobService, this.taskFileRepository,
				this.stagingRowRepository, definitions);
		ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
		this.summarySchemas = schemas;
		service.setExportFilterSchemaService(schemas);
		when(schemas.displayNameFor("MERP_HTAX_SS_140")).thenReturn("税则配置");
		when(schemas.displayNameFor("MERP_HTAX_SS_030")).thenReturn("计税单元配置");
		when(schemas.schemaFor("MERP_HTAX_SS_140")).thenReturn(List.of(new ExportFilterDefinition(
				"taxCalcCommunityCode", "计税单元A", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.schemaFor("MERP_HTAX_SS_030")).thenReturn(List.of(new ExportFilterDefinition(
				"taxCalcCommunityCode", "计税单元B", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.commonFilters()).thenReturn(List.of(new ExportFilterDefinition(
				TaxUnitCatalog.COMMON_FIELD_CODE, "计税单元", ExportFilterControl.MULTI_SELECT, null, false)));
		return service;
	}

	private ToolPreflightService createConditionValidationService() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findByCode("CURRENCY")).thenReturn(new ConfigDefinition());
		TestService validated = new TestService(this.jobService, this.taskFileRepository,
				this.stagingRowRepository, definitions);
		com.example.configmgr.export.filter.ExportFilterSchemaService schemas =
				mock(com.example.configmgr.export.filter.ExportFilterSchemaService.class);
		validated.setExportFilterSchemaService(schemas);
		validated.setExportFilterConditionValidator(new com.example.configmgr.export.filter.ExportFilterConditionValidator(
				schemas, mock(com.example.configmgr.export.filter.ExportFilterOptionService.class)));
		when(schemas.schemaFor("CURRENCY")).thenReturn(List.of(new com.example.configmgr.export.filter.ExportFilterDefinition(
				"code", "编码", com.example.configmgr.export.filter.ExportFilterControl.EXACT_TEXT, null, false)));
		return validated;
	}

	private void stubTask(Task task) {
		when(this.jobService.findTask(task.getId())).thenReturn(Optional.of(task));
		when(this.jobService.finalizedConflict(eq(task.getId()), any())).thenReturn(null);
		when(this.jobService.inFlightConflict(eq(task.getId()), any())).thenReturn(null);
		when(this.jobService.precheckConflict(eq(task.getId()), any())).thenReturn(null);
		when(this.jobService.latestPrecheck(task.getId())).thenReturn(Optional.of(precheck()));
		when(this.taskFileRepository.findByTaskId(task.getId())).thenReturn(List.of(uploadFile()));
	}

	private static TaskFile uploadFile() {
		TaskFile file = new TaskFile();
		file.setTaskId(5L);
		file.setDefCode("ORDER");
		file.setFileType("UPLOAD");
		file.setStoragePath("./target/preflight/ORDER.xlsx");
		file.setRowCount(42);
		return file;
	}

	private static Job precheck() {
		Job job = new Job();
		job.setId(9L);
		job.setJobType(Job.JobType.PRECHECK);
		job.setStatus(Job.JobStatus.COMPLETED);
		job.setErrorCount(0);
		job.setResultJson("{\"ORDER\":{\"UPLOAD\":{\"sha256\":\"abc\",\"size\":3}}}");
		return job;
	}

	private static Task task(Task.TaskType type, Task.TaskStatus status) {
		Task task = new Task();
		task.setId(5L);
		task.setTitle("订单配置导入");
		task.setType(type);
		task.setStatus(status);
		task.setCurrentStep(type == Task.TaskType.EXPORT ? "EXPORT" : null);
		task.setItems(List.of(item("ORDER", 0), item("ORDER_LINE", 1)));
		return task;
	}

	private static TaskItem item(String defCode, int sortOrder) {
		TaskItem item = new TaskItem();
		item.setDefCode(defCode);
		item.setSortOrder(sortOrder);
		return item;
	}

	private static ToolPreflightService.PreflightReport.Check check(ToolPreflightService.PreflightReport report,
			String name) {
		return report.checks().stream().filter(c -> name.equals(c.name())).findFirst().orElseThrow();
	}

	private static String failure(ToolPreflightService.PreflightReport report, String name) {
		ToolPreflightService.PreflightReport.Check check = check(report, name);
		assertThat(check.pass()).as(name + " 应失败").isFalse();
		return check.detail();
	}

	private static final class TestService extends ToolPreflightService {

		private TestService(JobService jobService, TaskFileRepository taskFileRepository,
							ConfigStagingRowRepository stagingRowRepository, DefinitionService definitionService) {
			super(jobService, taskFileRepository, stagingRowRepository, definitionService);
		}

		private PreflightReport inspect(String toolName, String argumentsJson) {
			return super.inspect(toolName, argumentsJson, null);
		}
	}

}
