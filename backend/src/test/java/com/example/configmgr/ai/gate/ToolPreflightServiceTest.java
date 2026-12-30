package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.run.PendingToolCall;
import com.example.configmgr.ai.tool.AiContext;
import com.example.configmgr.ai.tenant.RequestContext;
import com.example.configmgr.ai.tenant.RequestContextUtils;
import com.example.configmgr.ai.tenant.TenantUser;
import com.example.configmgr.common.ConflictException;
import com.example.configmgr.common.ErrorCodes;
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
import com.example.configmgr.task.entity.Reviewer;
import com.example.configmgr.task.entity.Task;
import com.example.configmgr.task.entity.TaskFile;
import com.example.configmgr.task.entity.TaskItem;
import com.example.configmgr.task.repo.TaskFileRepository;
import com.example.configmgr.task.service.ReviewService;
import org.junit.jupiter.api.Test;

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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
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

	private final TestService service = new TestService(this.jobService,
			this.taskFileRepository, null);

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
		String args = "{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[\"CURRENCY\"]}";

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

	@Test
	void continuationTypeMismatchUsesAnBeforeExportInEnglish() {
		Task current = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		stubTask(current);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());
		String arguments = "{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"conditions\":{}}";

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				new TenantUser(1L, 101L), RequestContext.EN)) {
			ToolPreflightService.PreflightReport report = this.service.inspect("create_task", arguments, context);

			assertThat(continuationCheck(report).pass()).isFalse();
			assertThat(continuationCheck(report).detail())
					.isEqualTo("Task #5 is not an EXPORT task; nothing was continued");
		}
	}

	private static ToolPreflightService.PreflightReport.Check continuationCheck(
			ToolPreflightService.PreflightReport report) {
		return report.checks().stream()
				.filter(check -> ToolPreflightService.CheckCode.CREATE_CONTINUATION.code().equals(check.code()))
				.findFirst()
				.orElseThrow();
	}

	@Test
	void sameConclusionYieldsSameHashAndChangeYieldsDifferentHash() {
		stubTask(task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE));

		String first = this.service.inspect("start_export", "{\"taskId\":5}").reportHash();
		String second = this.service.inspect("start_export", "{\"taskId\":5}").reportHash();
		assertThat(second).isEqualTo(first);

		Job changedPrecheck = precheck();
		changedPrecheck.setId(10L);
		when(this.jobService.latestPrecheck(5L)).thenReturn(Optional.of(changedPrecheck));
		assertThat(this.service.inspect("start_export", "{\"taskId\":5}").reportHash()).isNotEqualTo(first);
	}

	// ── 准备阶段预检：宿主 start_precheck 与执行层共用终态口径 ─────────────────

	@Test
	void preparationAllowsCompletedAndFailedUploadTasks() {
		for (Task.TaskStatus status : List.of(Task.TaskStatus.COMPLETED, Task.TaskStatus.FAILED)) {
			Task task = importUploadTask(status);
			stubTask(task);
			AiContext context = AiContext.of("import", "IMPORT", "UPLOAD", 5L, status.name(), Map.of());

			ToolPreflightService.PreflightReport report = this.service.inspectStartPrecheckPreparation(
					"{\"taskId\":5}", context);

			assertThat(report.pass()).as("status %s", status).isTrue();
			assertThat(preparationCheck(report, ToolPreflightService.CheckCode.TYPE_MATCH).pass())
					.as("status %s", status).isTrue();
		}
	}

	@Test
	void preparationRejectsCancelledAndSuccessfulPublishTasks() {
		for (Task.TaskStatus status : List.of(Task.TaskStatus.CANCELLED, Task.TaskStatus.COMPLETED)) {
			Task task = importUploadTask(status);
			stubTask(task);
			when(this.jobService.finalizedConflict(task, Job.JobType.PRECHECK))
					.thenReturn(new ConflictException("TASK_FINALIZED", "任务 #5 已终态"));
			AiContext context = AiContext.of("import", "IMPORT", "UPLOAD", 5L, status.name(), Map.of());

			ToolPreflightService.PreflightReport report = this.service.inspectStartPrecheckPreparation(
					"{\"taskId\":5}", context);

			assertThat(report.pass()).as("status %s", status).isFalse();
			ToolPreflightService.PreflightReport.Check type = preparationCheck(report,
					ToolPreflightService.CheckCode.TYPE_MATCH);
			assertThat(type.pass()).as("status %s", status).isFalse();
			assertThat(type.detail()).isEqualTo("任务必须是未取消且未成功发布的 IMPORT 任务");
		}
	}

	@Test
	void preparationRejectsInFlightPrecheckAndActiveRunner() {
		Task task = importUploadTask(Task.TaskStatus.ACTIVE);
		stubTask(task);
		AiContext context = AiContext.of("import", "IMPORT", "UPLOAD", 5L, "ACTIVE", Map.of());
		when(this.jobService.inFlightConflict(5L, Job.JobType.PRECHECK))
				.thenReturn(new ConflictException("JOB_ALREADY_RUNNING", "预检在途"));

		ToolPreflightService.PreflightReport inFlight = this.service.inspectStartPrecheckPreparation(
				"{\"taskId\":5}", context);
		assertThat(inFlight.pass()).isFalse();
		assertThat(preparationCheck(inFlight, ToolPreflightService.CheckCode.NO_JOB_IN_FLIGHT).pass()).isFalse();

		when(this.jobService.inFlightConflict(5L, Job.JobType.PRECHECK)).thenReturn(null);
		when(this.jobService.runnerConflict(5L))
				.thenReturn(new ConflictException("JOB_ALREADY_RUNNING", "执行器未退出"));
		ToolPreflightService.PreflightReport runner = this.service.inspectStartPrecheckPreparation(
				"{\"taskId\":5}", context);
		assertThat(runner.pass()).isFalse();
		assertThat(preparationCheck(runner, ToolPreflightService.CheckCode.RUNNER_IDLE).pass()).isFalse();
	}

	private static ToolPreflightService.PreflightReport.Check preparationCheck(
			ToolPreflightService.PreflightReport report, ToolPreflightService.CheckCode code) {
		return report.checks().stream().filter(check -> code.code().equals(check.code())).findFirst().orElseThrow();
	}

	private static Task importUploadTask(Task.TaskStatus status) {
		Task task = task(Task.TaskType.IMPORT, status);
		task.setCurrentStep("UPLOAD");
		task.setSettingsJson("{\"selectionInitialized\":true}");
		return task;
	}

	@Test
	void originalPrepareExportAndInspectStillReadTaskFromJobService() {
		ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
		when(schemas.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(new ExportFilterDefinition(
				"code", "货币代码", ExportFilterControl.EXACT_TEXT, null, false)));
		when(schemas.levelFor(any(), eq("CURRENCY"))).thenReturn("GLOBAL");
		ToolPreflightService preflight = prepareExportService(schemas, exportTask(List.of("CURRENCY")));
		ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
		preflight.setExportFilterDraftStore(draftStore);
		when(draftStore.read("session-export", "run-export"))
				.thenReturn(new ExportFilterDraftStore.Draft(List.of(), 0L));
		when(draftStore.write(eq("session-export"), eq("run-export"), anyList()))
				.thenAnswer(invocation -> new ExportFilterDraftStore.Draft(invocation.getArgument(2), 1L));
		AiContext context = AiContext.of("export", "EXPORT", "EXPORT", 42L, "ACTIVE", Map.of());

		preflight.inspect("start_export", "{\"taskId\":\"42\"}", context,
				ToolPreflightService.ExportStepPolicy.HOST_AFTER_DEFINITION_SELECTION);
		verify(this.jobService, times(1)).findTask(42L);

		preflight.prepareExport("session-export", "run-export", "{\"taskId\":\"42\"}", context);
		verify(this.jobService, times(2)).findTask(42L);
	}

	@Test
	void taskOverloadsUsePassedReadyTaskWithoutJobServiceFindTask() {
		ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
		when(schemas.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(new ExportFilterDefinition(
				"code", "货币代码", ExportFilterControl.EXACT_TEXT, null, false)));
		when(schemas.levelFor(any(), eq("CURRENCY"))).thenReturn("GLOBAL");
		Task stale = exportTask(List.of("STALE"));
		ToolPreflightService preflight = prepareExportService(schemas, stale);
		ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
		preflight.setExportFilterDraftStore(draftStore);
		when(draftStore.read("session-export", "run-export"))
				.thenReturn(new ExportFilterDraftStore.Draft(List.of(), 0L));
		when(draftStore.write(eq("session-export"), eq("run-export"), anyList()))
				.thenAnswer(invocation -> new ExportFilterDraftStore.Draft(invocation.getArgument(2), 1L));
		Task ready = exportTask(List.of("CURRENCY"));
		AiContext context = AiContext.of("export", "EXPORT", "EXPORT", 42L, "ACTIVE", Map.of());

		String prepared = preflight.prepareExport("session-export", "run-export", "{\"taskId\":\"42\"}",
				context, ready);
		ToolPreflightService.PreflightReport report = preflight.inspect("start_export", prepared, context,
				ToolPreflightService.ExportStepPolicy.HOST_AFTER_DEFINITION_SELECTION, ready);

		assertThat(read(prepared).path("currentValues").get(0).path("defCode").asText()).isEqualTo("CURRENCY");
		assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.contains("HAS_ITEMS");
		verify(this.jobService, never()).findTask(any());
	}

	// ── 失败路径（逐项） ────────────────────────────────────────────────────

	@Test
	void missingTaskFailsAllChecks() {
		when(this.jobService.findTask(5L)).thenReturn(Optional.empty());
		when(this.jobService.latestPrecheck(5L)).thenReturn(Optional.empty());

		ToolPreflightService.PreflightReport report = this.service.inspect("start_export", "{\"taskId\":5}");

		assertThat(report.pass()).isFalse();
		assertThat(report.failures()).hasSize(9);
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
		stubTask(task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE));
		ToolPreflightService.PreflightReport integral = this.service.inspect("start_export", "{\"taskId\":5.0}");
		assertThat(integral.checks().getFirst().pass()).isTrue();
		assertThat(integral.checks().getFirst().args()).containsEntry("taskId", "5");

		ToolPreflightService.PreflightReport fractional = this.service.inspect("start_export", "{\"taskId\":5.9}");
		assertThat(fractional.checks().getFirst().pass()).isFalse();
		assertThat(fractional.checks().getFirst().args()).containsEntry("taskId", null);

		// argsOf 本身：1.0 规范为 "1"，1.9 不得截断为 "1"
		Map<String, Object> canonical = ToolPreflightService.argsOf("taskId", 1.0d);
		assertThat(canonical).containsEntry("taskId", "1");
		Map<String, Object> truncated = ToolPreflightService.argsOf("taskId", 1.9d);
		assertThat(truncated).containsEntry("taskId", null);
	}

	@Test
	void exportInputAndConfirmedArgumentsPreserveDecimalScaleAndNumericTaskId() {
		String input = "{\"taskId\":\"42\",\"revision\":\"2\",\"fingerprint\":\"sha256:x\","
				+ "\"items\":[{\"defCode\":\"CURRENCY\",\"conditions\":{\"rate\":1.2300}}]}";

		ExportJobInput parsed = ToolPreflightService.readExportInput(input);
		assertThat(parsed.taskId()).isEqualTo(42L);
		assertThat(parsed.items().getFirst().conditions().get("rate").toString()).isEqualTo("1.2300");

		ExportFilterDraftStore.Draft confirmed = new ExportFilterDraftStore.Draft(List.of(
				new ExportJobInput.Item("CURRENCY", Map.of("rate", new java.math.BigDecimal("1.2300")))), 3L);
		String confirmedArgs = ToolPreflightService.confirmedExportArguments(input, confirmed);

		assertThat(confirmedArgs).contains("\"taskId\":42").doesNotContain("\"taskId\":\"42\"");
		assertThat(confirmedArgs).contains("\"revision\":\"3\"");
		assertThat(confirmedArgs).contains("\"rate\":1.2300");
	}

	@Test
	void exportFingerprintUsesExactProtocolCanonicalNumbers() {
		List<ExportJobInput.Item> exact = List.of(new ExportJobInput.Item("CURRENCY",
				Map.of("rate", new java.math.BigDecimal("1.2300"))));
		List<ExportJobInput.Item> stripped = List.of(new ExportJobInput.Item("CURRENCY",
				Map.of("rate", new java.math.BigDecimal("1.23"))));
		String canonical = "[{\"defCode\":\"CURRENCY\",\"conditions\":{\"rate\":1.2300}}]";
		String expected = "sha256:" + org.apache.commons.codec.digest.DigestUtils.sha256Hex("5\n" + canonical);

		assertThat(ToolPreflightService.exportFingerprint(5L, exact)).isEqualTo(expected);
		assertThat(ToolPreflightService.exportFingerprint(5L, stripped)).isNotEqualTo(expected);
	}

	@Test
	void createTaskConditionsMapPreservesDecimalScale() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findAll()).thenReturn(List.of(configDefinition("CURRENCY")));
		TestService validated = new TestService(this.jobService, this.taskFileRepository, definitions);

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"CNY\",\"weight\":1.2300}]}}",
				AiContext.empty());

		assertThat(report.pass()).isTrue();
		assertThat(String.valueOf(report.target().get("conditions"))).contains("1.2300");
	}

	@Test
	void typeMismatchFails() {
		// 任务本身是导入任务，却要发导出作业
		stubTask(task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE));

		ToolPreflightService.PreflightReport report = this.service.inspect("start_export", "{\"taskId\":5}");

		assertThat(report.pass()).isFalse();
		assertThat(failure(report, "任务类型匹配")).contains("类型 IMPORT").contains("EXPORT");
	}

	@Test
	void jobInFlightFails() {
		stubTask(task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE));
		when(this.jobService.inFlightConflict(5L, Job.JobType.EXPORT))
			.thenReturn(new ConflictException("JOB_ALREADY_RUNNING", "任务 #5 已有同类作业在途：作业 #4221 [EXPORT] 状态 RUNNING"));

		ToolPreflightService.PreflightReport report = this.service.inspect("start_export", "{\"taskId\":5}");

		assertThat(report.pass()).isFalse();
		assertThat(failure(report, "没有正在执行的作业")).isEqualTo("该任务已有正在执行的作业");
	}

	@Test
	void finalizedTaskSaysPlainlyAnotherJobCannotStart() {
		// MINOR-3：终态结论不再借用 ConflictException 原文藏在"类型匹配"里，
		// 检查名/顺序不变，detail 直说"任务已 COMPLETED，不可再发起 EXPORT 作业"。
		Task completed = task(Task.TaskType.EXPORT, Task.TaskStatus.COMPLETED);
		stubTask(completed);
		when(this.jobService.finalizedConflict(completed, Job.JobType.EXPORT)).thenReturn(new ConflictException(
				"TASK_FINALIZED", "任务 #5 已 COMPLETED（EXPORT 作业成功），禁止新建作业（TASK_FINALIZED）"));

		ToolPreflightService.PreflightReport report = this.service.inspect("start_export", "{\"taskId\":5}");

		assertThat(report.pass()).isFalse();
		assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::name)
			.containsExactly("任务存在", "任务类型匹配", "没有正在执行的作业", "预检结果有效", "配置项齐备",
					"上传文件齐备", "目标任务一致", "步骤就绪", "筛选条件已确认");
		assertThat(failure(report, "任务类型匹配")).isEqualTo("任务 #5 已 COMPLETED，不可再发起 EXPORT 作业（TASK_FINALIZED）");
	}

	@Test
	void exportDoesNotDependOnPastPrecheckButSaysSo() {
		ToolPreflightService validated = createConditionValidationService();
		stubTask(task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE));
		when(this.jobService.latestPrecheck(5L)).thenReturn(Optional.empty());

		ToolPreflightService.PreflightReport report = validated.inspect("start_export",
				"{\"taskId\":5,\"revision\":1,\"items\":[]}", AiContext.empty());

		assertThat(report.pass()).isTrue();
		assertThat(check(report, "预检结果有效").detail()).contains("不依赖既往预检查");
	}

	// ── 覆盖面补齐（review-03 第 4 项） ─────────────────────────────────────

	@Test
	void missingItemsFailsEvenWhenOldFourChecksPass() {
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of());
		stubTask(task);

		ToolPreflightService.PreflightReport report = this.service.inspect("start_export", "{\"taskId\":5}");

		assertThat(report.pass()).isFalse();
		assertThat(failure(report, "配置项齐备")).contains("尚未选择配置项");
	}

	@Test
	void targetMismatchFailsWithWorkspaceTask() {
		stubTask(task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE));

		ToolPreflightService.PreflightReport report = this.service.inspect("start_export", "{\"taskId\":5}",
				AiContext.of("export", "EXPORT", "EXPORT", 8L, "ACTIVE", Map.of()));

		assertThat(report.pass()).isFalse();
		assertThat(failure(report, "目标任务一致")).contains("任务 #5").contains("任务 #8");
	}

	/** EXPORT 省略或 {} 表示无筛选；IMPORT 不要求 conditions。 */
	@Test
	void createTaskPreflightAcceptsExplicitEmptyConditionsForExport() {
		ToolPreflightService.PreflightReport explicitEmpty = this.service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"title\":\"季度导出\",\"defCodes\":[],\"conditions\":{}}", AiContext.empty());
		assertThat(explicitEmpty.pass()).as("{} = 无筛选，合法").isTrue();
		assertThat(explicitEmpty.conditionSummary()).isEqualTo("暂未确定");

		ToolPreflightService.PreflightReport importMissing = this.service.inspect("create_task",
				"{\"taskType\":\"IMPORT\",\"title\":\"季度导入\",\"defCodes\":[]}", AiContext.empty());
		assertThat(importMissing.pass()).as("导入没有筛选步骤，不要求 conditions").isTrue();
	}

	@Test
	void createTaskPreflightAllowsOmittedDefCodesForNewExport() {
		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"title\":\"季度导出\",\"conditions\":{}}", AiContext.empty());

		assertThat(report.pass()).as("NEW EXPORT 省略 defCodes 交后续宿主选择卡").isTrue();
		assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.doesNotContain("CREATE_DEF_CODES");
		assertThat(report.target()).containsEntry("type", "EXPORT");
	}

	@Test
	void createTaskPreflightAllowsOmittedAndNullConditionsForNewExport() {
		ToolPreflightService.PreflightReport missing = this.service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"title\":\"季度导出\",\"defCodes\":[]}", AiContext.empty());
		ToolPreflightService.PreflightReport explicitNull = this.service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"title\":\"季度导出\",\"defCodes\":[],\"conditions\":null}",
				AiContext.empty());

		assertThat(missing.pass()).as("NEW EXPORT 省略 conditions 交后续筛选卡").isTrue();
		assertThat(missing.conditionSummary()).isEqualTo("暂未确定");
		assertThat(missing.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.doesNotContain("CREATE_CONDITIONS");
		assertThat(explicitNull.pass()).isTrue();
		assertThat(explicitNull.conditionSummary()).isEqualTo("暂未确定");
		assertThat(explicitNull.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.doesNotContain("CREATE_CONDITIONS");
	}

	@Test
	void createTaskPreflightValidatesDefCodesButOnlyDisplaysMalformedConditions() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findAll()).thenReturn(List.of(configDefinition("CURRENCY")));
		TestService validated = new TestService(this.jobService, this.taskFileRepository, definitions);

		ToolPreflightService.PreflightReport unknownDef = validated.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"NOT_REAL\"],\"conditions\":{}}", AiContext.empty());
		assertThat(unknownDef.pass()).isFalse();
		assertThat(failure(unknownDef, ToolPreflightService.CheckCode.CREATE_DEF_CODES.label(false)))
				.contains("NOT_REAL");
		assertThat(unknownDef.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.containsExactly("CREATE_TYPE", "CREATE_DEF_CODES");

		ToolPreflightService.PreflightReport malformedConditions = validated.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":[]}", AiContext.empty());
		assertThat(malformedConditions.pass()).isTrue();
		assertThat(malformedConditions.conditionSummary()).isEqualTo("暂未确定");
		assertThat(malformedConditions.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.containsExactly("CREATE_TYPE", "CREATE_DEF_CODES");
	}

	@Test
	void createTaskPreflightDisplaysEmptyFieldsAsNotDetermined() {
		ToolPreflightService validated = createConditionValidationService();

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"fields\":[]}}",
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
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"filters\":[]}}",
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
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"fields\":["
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
				"{\"taskType\":\"EXPORT\",\"title\":\"季度导出\",\"defCodes\":[],\"conditions\":{}}", AiContext.empty());

		assertThat(report.pass()).isTrue();
		assertThat(report.impact()).contains("将创建 EXPORT 任务");
		assertThat(report.conditionSummary()).isEqualTo("暂未确定");
		assertThat(report.asMap().get("publishMode")).isNull();

		ToolPreflightService.PreflightReport bad = this.service.inspect("create_task", "{\"taskType\":\"NOPE\"}");
		assertThat(bad.pass()).isFalse();
	}

	@Test
	void directCreateTaskUsesNormalPreflight() {
		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"title\":\"季度导出\",\"defCodes\":[],\"conditions\":{}}", AiContext.empty());

		assertThat(report.pass()).isTrue();
		assertThat(report.checks()).allMatch(ToolPreflightService.PreflightReport.Check::pass);
		assertThat(report.target()).containsEntry("type", "EXPORT").containsEntry("title", "季度导出");
	}

	@Test
	void createTaskPreflightShowsNotDeterminedWhenAllFieldsAreBlank() {
		ToolPreflightService validated = createConditionValidationService();

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"  \"}]}}",
				AiContext.empty());

		assertThat(report.pass()).isTrue();
		assertThat(report.conditionSummary()).isEqualTo("暂未确定");
	}

	@Test
	void createTaskPreflightKeepsStructuredSummaryForActualFilter() {
		ToolPreflightService validated = createConditionValidationService();

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"CNY\"}]}}",
				AiContext.empty());

		assertThat(report.pass()).isTrue();
		assertThat(report.conditionSummary()).isEqualTo("编码：CNY");
	}

	@Test
	void createTaskConditionSummaryUsesDisplaySchemaWithoutBlockingCreate() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findAll()).thenReturn(List.of(configDefinition("CURRENCY"), configDefinition("REGION")));
		TestService validated = new TestService(this.jobService, this.taskFileRepository, definitions);
		com.example.configmgr.export.filter.ExportFilterSchemaService schemas =
				mock(com.example.configmgr.export.filter.ExportFilterSchemaService.class);
		validated.setExportFilterSchemaService(schemas);
		validated.setExportFilterConditionValidator(new com.example.configmgr.export.filter.ExportFilterConditionValidator(
				schemas, mock(com.example.configmgr.export.filter.ExportFilterOptionService.class)));
		when(schemas.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(new com.example.configmgr.export.filter.ExportFilterDefinition(
				"code", "编码", com.example.configmgr.export.filter.ExportFilterControl.EXACT_TEXT, null, false)));
		String multiple = "{\"taskType\":\"EXPORT\",\"defCodes\":[\"CURRENCY\",\"REGION\"],";

		ToolPreflightService.PreflightReport rejected = validated.inspect("create_task",
				multiple + "\"conditions\":{\"fields\":[{\"fieldCode\":\"code\",\"operator\":\"EQ\",\"value\":\"CNY\"}]}}",
				AiContext.empty());
		ToolPreflightService.PreflightReport explicitEmpty = validated.inspect("create_task",
				multiple + "\"conditions\":{}}", AiContext.empty());
		ToolPreflightService.PreflightReport single = validated.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"CURRENCY\"],"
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
		stubTask(current);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"title\":\"导出任务\",\"defCodes\":[\"ORDER\"],\"conditions\":{}}", context);

		assertThat(report.target()).as("续接目标只由 taskId 表达，不引入 mode")
				.doesNotContainKey("mode").doesNotContainKey("taskId");
		assertThat(report.impact()).contains("将创建").doesNotContain("将续接");
	}

	@Test
	void continuationWithNewDefCodesAndConditionsIsMergedNotRejected() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findAll()).thenReturn(List.of(configDefinition("CURRENCY"), configDefinition("ROLE")));
		TestService validated = new TestService(this.jobService, this.taskFileRepository, definitions);
		ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
		validated.setExportFilterSchemaService(schemas);
		validated.setExportFilterConditionValidator(new ExportFilterConditionValidator(
				schemas, mock(ExportFilterOptionService.class)));
		when(schemas.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(new ExportFilterDefinition(
				"code", "编码", ExportFilterControl.EXACT_TEXT, null, false)));
		when(schemas.schemaFor(any(), eq("ROLE"))).thenReturn(List.of(new ExportFilterDefinition(
				"roleCode", "角色", ExportFilterControl.EXACT_TEXT, null, false)));

		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setTitle("导出任务");
		task.setItems(List.of(item("CURRENCY", 0)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[\"ROLE\"],"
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
				"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[],\"conditions\":{}}", context);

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
				"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"conditions\":{}}", context);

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
				"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"clearDefinitions\":true,"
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
				"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"clearDefinitions\":true,"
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
				"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"clearDefinitions\":true,"
						+ "\"defCodes\":[\"CURRENCY\"],\"conditions\":{}}", context);

		assertThat(report.pass()).isFalse();
		assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
				.contains("CREATE_CLEAR_DEFINITIONS");
	}

	@Test
	void newCreateWithClearDefinitionsIsRejected() {
		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"clearDefinitions\":true,\"defCodes\":[],\"conditions\":{}}",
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
				"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"clearDefinitions\":\"true\","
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
				"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[],\"conditions\":{}}", context);
		ToolPreflightService.PreflightReport clear = this.service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"clearDefinitions\":true,"
						+ "\"defCodes\":[],\"conditions\":{}}", context);

		assertThat(noModification.reportHash()).isNotEqualTo(clear.reportHash());
	}

	@Test
	void newEmptyDefCodesStillDefaultsToAll() {
		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[],\"conditions\":{}}", AiContext.empty());

		assertThat(report.pass()).isTrue();
		assertThat(report.configSummary()).isEqualTo("暂未确定");
		assertThat(report.target()).doesNotContainKey("clearDefinitions");
	}

	@Test
	void continuationAddDefCodesUsesTheExactFinalSet() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findAll()).thenReturn(List.of(configDefinition("ORDER"), configDefinition("ROLE")));
		TestService validated = new TestService(this.jobService, this.taskFileRepository, definitions);
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("ORDER", 0)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[\"ORDER\",\"ROLE\"],"
						+ "\"conditions\":{}}", context);

		assertThat(report.pass()).isTrue();
		assertThat(report.configSummary()).isEqualTo("当前：ORDER；本次候选：ORDER、ROLE");
	}

	@Test
	void continuationReplaceDefCodesUsesTheExactFinalSet() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findAll()).thenReturn(List.of(configDefinition("ROLE")));
		TestService validated = new TestService(this.jobService, this.taskFileRepository, definitions);
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("ORDER", 0)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[\"ROLE\"],"
						+ "\"conditions\":{}}", context);

		assertThat(report.pass()).isTrue();
		assertThat(report.configSummary()).isEqualTo("当前：ORDER；本次候选：ROLE");
	}

	@Test
	void continuationEmptyDefCodesIsAnExplicitEmptyCandidate() {
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("ORDER", 0)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = this.service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[],\"conditions\":{}}", context);

		assertThat(report.pass()).isTrue();
		assertThat(report.configSummary()).isEqualTo("当前：ORDER").doesNotContain("本次候选");
	}

	@Test
	void continuationRemoveDefCodesUsesTheExactFinalSet() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findAll()).thenReturn(List.of(configDefinition("ORDER")));
		TestService validated = new TestService(this.jobService, this.taskFileRepository, definitions);
		Task task = task(Task.TaskType.EXPORT, Task.TaskStatus.ACTIVE);
		task.setItems(List.of(item("ORDER", 0), item("ROLE", 1)));
		stubTask(task);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"defCodes\":[\"ORDER\"],\"conditions\":{}}", context);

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
				"{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"conditions\":{}}", context);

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
		String arguments = "{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,"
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
		stubTask(current);
		AiContext context = AiContext.of("export", "EXPORT", "SELECT_DEFS", 5L, "ACTIVE", Map.of());
		String arguments = "{\"taskType\":\"EXPORT\",\"continuationOfTaskId\":5,\"conditions\":{}}";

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
		when(definitions.findAll()).thenReturn(List.of(configDefinition("CURRENCY"), configDefinition("REGION")));
		TestService validated = new TestService(this.jobService, this.taskFileRepository, definitions);

		ToolPreflightService.PreflightReport report = validated.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"CURRENCY\",\"REGION\"],"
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
				"{\"taskType\":\"EXPORT\",\"title\":\"创建导出配置任务\",\"defCodes\":[],\"conditions\":{}}",
				AiContext.empty());
		assertThat(missing.asMap().get("configSummary")).isEqualTo("暂未确定");
		assertThat(missing.conditionSummary()).isEqualTo("暂未确定");

		ToolPreflightService.PreflightReport explicitEmpty = service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"title\":\"创建导出配置任务\",\"defCodes\":[],\"conditions\":{}}",
				AiContext.empty());
		assertThat(explicitEmpty.asMap().get("configSummary")).isEqualTo("暂未确定");
		assertThat(explicitEmpty.conditionSummary()).isEqualTo("暂未确定");
	}

	@Test
	void createTaskConfigSummaryUsesActualCodesAndNamesInOrder() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\",\"MERP_HTAX_SS_030\"],"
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
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());

		assertThat(report.asMap().get("configSummary")).isEqualTo("MERP_HTAX_SS_140（税则配置）");
		assertThat(report.conditionSummary()).isEqualTo("计税单元A：0021");
	}

	@Test
	void createTaskConditionSummaryPrefersEntryDefCodeSchema() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\",\"MERP_HTAX_SS_030\"],"
						+ "\"conditions\":{\"fields\":[{\"defCode\":\"MERP_HTAX_SS_030\","
						+ "\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());

		assertThat(report.conditionSummary()).isEqualTo("计税单元B：0021");
	}

	@Test
	void createTaskConditionSummaryFallsBackToCommonFiltersWhenNoDefCodes() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());

		assertThat(report.asMap().get("configSummary")).isEqualTo("暂未确定");
		assertThat(report.conditionSummary()).isEqualTo("计税单元：0021");
	}

	@Test
	void explicitNullDefCodePublicConditionSummaryAndSelectionRebuildTreatAsUnspecified() {
		ToolPreflightService summaryService = createSummaryService();
		ToolPreflightService.PreflightReport report = summaryService.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"],"
						+ "\"defCode\":null}]}}",
				AiContext.empty());
		assertThat(report.conditionSummary()).isEqualTo("计税单元A：0021");

		ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
		when(schemas.schemaFor(any(), eq("A"))).thenReturn(List.of(new ExportFilterDefinition(
				"taxCalcCommunityCode", "计税单元A", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.schemaFor(any(), eq("B"))).thenReturn(List.of(new ExportFilterDefinition(
				"taxCalcCommunityCode", "计税单元B", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.displayNameFor(any(), eq("A"))).thenReturn("配置A");
		when(schemas.displayNameFor(any(), eq("B"))).thenReturn("配置B");
		when(schemas.levelFor(any(), eq("A"))).thenReturn("TAX_UNIT");
		when(schemas.levelFor(any(), eq("B"))).thenReturn("TAX_UNIT");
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
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());
		assertThat(configured.conditionSummary()).as("配置专属标签优先于公共筛选标签").isEqualTo("计税单元A：0021");

		ToolPreflightService.PreflightReport namedUnselected = service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"defCode\":\"MERP_HTAX_SS_030\",\"fieldCode\":\"taxCalcCommunityCode\","
						+ "\"operator\":\"IN\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());
		assertThat(namedUnselected.conditionSummary()).as("指名但未选的配置项保持 fail-closed").isEqualTo("暂未确定");
	}

	@Test
	void createTaskConditionSummaryVariantsUseDroppedFlagAndKeepReportHashStable() {
		ToolPreflightService service = createSummaryService();
		String valid = "{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
				+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}";

		ToolPreflightService.PreflightReport validReport = service.inspect("create_task", valid, AiContext.empty(),
				ToolPreflightService.ExportStepPolicy.EXPORT_ONLY, service.newSchemaSnapshotContext(), false);
		ToolPreflightService.PreflightReport partialReport = service.inspect("create_task", valid, AiContext.empty(),
				ToolPreflightService.ExportStepPolicy.EXPORT_ONLY, service.newSchemaSnapshotContext(), true);
		assertThat(validReport.conditionSummary()).isEqualTo("计税单元A：0021");
		assertThat(partialReport.conditionSummary())
				.isEqualTo("计税单元A：0021；部分条件不合法，未予采纳");
		assertThat(partialReport.reportHash()).isEqualTo(validReport.reportHash());

		String emptyFields = "{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],"
				+ "\"conditions\":{\"fields\":[]}}";
		ToolPreflightService.PreflightReport emptyNoDrop = service.inspect("create_task", emptyFields,
				AiContext.empty(), ToolPreflightService.ExportStepPolicy.EXPORT_ONLY,
				service.newSchemaSnapshotContext(), false);
		ToolPreflightService.PreflightReport allInvalid = service.inspect("create_task", emptyFields,
				AiContext.empty(), ToolPreflightService.ExportStepPolicy.EXPORT_ONLY,
				service.newSchemaSnapshotContext(), true);
		assertThat(emptyNoDrop.conditionSummary()).isEqualTo("暂未确定");
		assertThat(allInvalid.conditionSummary()).isEqualTo("未识别到有效的筛选条件");

		String importArgs = "{\"taskType\":\"IMPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],"
				+ "\"conditions\":{\"fields\":[]}}";
		ToolPreflightService.PreflightReport importReport = service.inspect("create_task", importArgs,
				AiContext.empty(), ToolPreflightService.ExportStepPolicy.EXPORT_ONLY,
				service.newSchemaSnapshotContext(), true);
		assertThat(importReport.conditionSummary()).isNull();
	}

	@Test
	void createTaskConditionSummaryVariantsUseEnglishCopy() {
		ToolPreflightService service = createSummaryService();
		String valid = "{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
				+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}";
		String emptyFields = "{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],"
				+ "\"conditions\":{\"fields\":[]}}";

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				new TenantUser(1L, 101L), RequestContext.EN)) {
			ToolPreflightService.PreflightReport validReport = service.inspect("create_task", valid,
					AiContext.empty(), ToolPreflightService.ExportStepPolicy.EXPORT_ONLY,
					service.newSchemaSnapshotContext(), false);
			ToolPreflightService.PreflightReport partialReport = service.inspect("create_task", valid,
					AiContext.empty(), ToolPreflightService.ExportStepPolicy.EXPORT_ONLY,
					service.newSchemaSnapshotContext(), true);
			ToolPreflightService.PreflightReport emptyNoDrop = service.inspect("create_task", emptyFields,
					AiContext.empty(), ToolPreflightService.ExportStepPolicy.EXPORT_ONLY,
					service.newSchemaSnapshotContext(), false);
			ToolPreflightService.PreflightReport allInvalid = service.inspect("create_task", emptyFields,
					AiContext.empty(), ToolPreflightService.ExportStepPolicy.EXPORT_ONLY,
					service.newSchemaSnapshotContext(), true);

			assertThat(validReport.conditionSummary()).isEqualTo("计税单元A: 0021");
			assertThat(partialReport.conditionSummary())
					.isEqualTo("计税单元A: 0021; some conditions were invalid and were not applied");
			assertThat(emptyNoDrop.conditionSummary()).isEqualTo("Not determined");
			assertThat(allInvalid.conditionSummary()).isEqualTo("No valid filters recognized");
		}
	}

	@Test
	void createTaskConditionSummaryIsNotDeterminedForUnknownOrMalformedEntries() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport unknownOperator = service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"NOPE\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());
		assertThat(unknownOperator.conditionSummary()).isEqualTo("暂未确定");

		ToolPreflightService.PreflightReport unknownField = service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"noSuchField\",\"operator\":\"EQ\",\"value\":\"x\"}]}}",
				AiContext.empty());
		assertThat(unknownField.conditionSummary()).isEqualTo("暂未确定");

		ToolPreflightService.PreflightReport objectValue = service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"EQ\",\"value\":{\"a\":1}}]}}",
				AiContext.empty());
		assertThat(objectValue.conditionSummary()).isEqualTo("暂未确定");
	}

	@Test
	void createTaskConditionSummaryKeepsKnownClauseWhenAnotherEntryCannotBeSummarized() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"noSuchField\",\"operator\":\"EQ\",\"value\":\"x\"},"
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());

		assertThat(report.conditionSummary())
				.isEqualTo("计税单元A：0021");
		assertThat(report.conditionSummary()).doesNotContain("部分条件不合法", "noSuchField");
	}

	@Test
	void createTaskConditionSummaryStaysNotDeterminedWhenNoEntryCanBeSummarized() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"noSuchField\",\"operator\":\"EQ\",\"value\":\"x\"},"
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"NOPE\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());

		assertThat(report.conditionSummary()).isEqualTo("暂未确定");
	}

	@Test
	void createTaskSummaryDoesNotChangeTargetOrReportHash() {
		ToolPreflightService service = createSummaryService();
		String arguments = "{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{}}";

		ToolPreflightService.PreflightReport first = service.inspect("create_task", arguments, AiContext.empty());
		when(this.summarySchemas.displayNameFor(any(), eq("MERP_HTAX_SS_140"))).thenReturn("改名后的配置项");
		ToolPreflightService.PreflightReport second = service.inspect("create_task", arguments, AiContext.empty());

		assertThat(second.asMap().get("configSummary")).isEqualTo("MERP_HTAX_SS_140（改名后的配置项）");
		assertThat(second.target()).isEqualTo(first.target());
		assertThat(second.reportHash()).isEqualTo(first.reportHash());
	}

	@Test
	void createTaskConfigSummaryOmitsDuplicateNameWhenDisplayNameIsCode() {
		ToolPreflightService service = createSummaryService();
		when(this.summarySchemas.displayNameFor(any(), eq("MERP_HTAX_SS_140"))).thenReturn("MERP_HTAX_SS_140");

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{}}", AiContext.empty());

		assertThat(report.asMap().get("configSummary")).isEqualTo("MERP_HTAX_SS_140");
	}

	@Test
	void createTaskConfigSummaryIsNotDeterminedForMixedInvalidDefCodes() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\",5],\"conditions\":{}}", AiContext.empty());

		assertThat(report.asMap().get("configSummary")).isEqualTo("暂未确定");
	}

	@Test
	void createTaskConditionSummaryIsNotDeterminedForMalformedDefCode() {
		ToolPreflightService service = createSummaryService();
		for (String defCode : List.of("123", "{}", "\"  \"")) {
			ToolPreflightService.PreflightReport report = service.inspect("create_task",
					"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\",\"MERP_HTAX_SS_030\"],"
							+ "\"conditions\":{\"fields\":[{\"defCode\":" + defCode + ","
							+ "\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}",
					AiContext.empty());
			assertThat(report.conditionSummary()).as("defCode=" + defCode).isEqualTo("暂未确定");
		}
	}

	@Test
	void createTaskConditionSummaryIsNotDeterminedForEmptyArrayValue() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\",\"\"]}]}}",
				AiContext.empty());

		assertThat(report.conditionSummary()).isEqualTo("暂未确定");
	}

	@Test
	void summaryShowsExplicitConfigCodeNameAndCondition() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}}",
				AiContext.empty());

		assertThat(report.asMap().get("configSummary")).isEqualTo("MERP_HTAX_SS_140（税则配置）");
		assertThat(report.conditionSummary()).isEqualTo("计税单元A：0021");
	}

	@Test
	void summaryShowsNotDeterminedWhenUnspecified() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"title\":\"季度导出\",\"defCodes\":[],\"conditions\":{}}", AiContext.empty());

		assertThat(String.valueOf(report.asMap().get("configSummary"))).isEqualTo("暂未确定").doesNotContain("全部");
		assertThat(report.conditionSummary()).isEqualTo("暂未确定");
	}

	@Test
	void summaryDefaultsUnspecifiedConditionFieldToCommonTaxUnit() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
						+ "{\"operator\":\"IN\",\"value\":[\"0021\"]}]}}", AiContext.empty());

		assertThat(report.conditionSummary()).isEqualTo("计税单元A：0021");
	}

	@Test
	void unrecognizedConditionsDoNotProduceCreateEntryClarification() {
		ToolPreflightService service = createSummaryService();

		ToolPreflightService.PreflightReport report = service.inspect("create_task",
				"{\"taskType\":\"EXPORT\",\"defCodes\":[\"MERP_HTAX_SS_140\"],\"conditions\":{\"fields\":["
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
		when(schemas.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(new ExportFilterDefinition(
				"code", "编码", ExportFilterControl.EXACT_TEXT, null, false)));
		when(schemas.displayNameFor(any(), eq("CURRENCY"))).thenReturn("货币字典");
		when(schemas.levelFor(any(), eq("CURRENCY"))).thenReturn("GLOBAL");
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
		when(schemas.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(new ExportFilterDefinition(
				"enableFlag", "有效标识", ExportFilterControl.SINGLE_SELECT, "test-options", false)));
		when(schemas.displayNameFor(any(), eq("CURRENCY"))).thenReturn("货币字典");
		when(schemas.levelFor(any(), eq("CURRENCY"))).thenReturn("GLOBAL");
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
		when(schemas.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(new ExportFilterDefinition(
				"taxCalcCommunityCode", "计税单元", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.displayNameFor(any(), eq("CURRENCY"))).thenReturn("货币字典");
		when(schemas.levelFor(any(), eq("CURRENCY"))).thenReturn("TAX_UNIT");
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
		when(schemas.schemaFor(any(), eq("A"))).thenReturn(List.of(
				new ExportFilterDefinition("code", "编码", ExportFilterControl.EXACT_TEXT, null, false),
				new ExportFilterDefinition("taxCalcCommunityCode", "计税单元",
						ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.schemaFor(any(), eq("B"))).thenReturn(List.of(new ExportFilterDefinition(
				"taxCalcCommunityCode", "计税单元", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.displayNameFor(any(), eq("A"))).thenReturn("配置A");
		when(schemas.displayNameFor(any(), eq("B"))).thenReturn("配置B");
		when(schemas.levelFor(any(), eq("A"))).thenReturn("TAX_UNIT");
		when(schemas.levelFor(any(), eq("B"))).thenReturn("TAX_UNIT");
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
		when(schemas.schemaFor(any(), eq("A"))).thenReturn(List.of(new ExportFilterDefinition(
				"code", "编码", ExportFilterControl.EXACT_TEXT, null, false),
				new ExportFilterDefinition("taxCalcCommunityCode", "计税单元",
						ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.schemaFor(any(), eq("B"))).thenReturn(List.of(new ExportFilterDefinition(
				"taxCalcCommunityCode", "计税单元", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.displayNameFor(any(), eq("A"))).thenReturn("配置A");
		when(schemas.displayNameFor(any(), eq("B"))).thenReturn("配置B");
		when(schemas.levelFor(any(), eq("A"))).thenReturn("TAX_UNIT");
		when(schemas.levelFor(any(), eq("B"))).thenReturn("TAX_UNIT");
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
		when(schemas.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(new ExportFilterDefinition(
				"taxCalcCommunityCode", "计税单元", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.displayNameFor(any(), eq("CURRENCY"))).thenReturn("货币字典");
		when(schemas.levelFor(any(), eq("CURRENCY"))).thenReturn("GLOBAL");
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
		when(schemas.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(new ExportFilterDefinition(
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

	@Test
	void prepareExportFailsClosedWhenLevelLookupFailsAndPreservesExistingDraft() {
		ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
		when(schemas.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(new ExportFilterDefinition(
				TaxUnitCatalog.COMMON_FIELD_CODE, "计税单元", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.levelFor(any(), eq("CURRENCY"))).thenThrow(new IllegalStateException("catalog down"));
		ToolPreflightService preflight = prepareExportService(schemas);
		ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
		preflight.setExportFilterDraftStore(draftStore);
		when(draftStore.read("session-export", "run-export")).thenReturn(new ExportFilterDraftStore.Draft(List.of(
				new ExportJobInput.Item("CURRENCY", Map.of(TaxUnitCatalog.COMMON_FIELD_CODE, List.of("0021")))), 2L));

		assertThatThrownBy(() -> preflight.prepareExport("session-export", "run-export",
				"{\"taskId\":\"42\"}", AiContext.empty()))
				.isInstanceOf(RunContextRefresher.ExportFilterDraftWriteException.class)
				.satisfies(ex -> assertThat(ex.getCause())
						.isInstanceOf(IllegalStateException.class)
						.hasMessageContaining("CURRENCY"));
		verify(draftStore, never()).write(anyString(), anyString(), anyList());
	}

	@Test
	void prepareExportFailsClosedWhenCreateConditionRebuildCannotReadLevel() throws Exception {
		ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
		when(schemas.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(new ExportFilterDefinition(
				TaxUnitCatalog.COMMON_FIELD_CODE, "计税单元", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.levelFor(any(), eq("CURRENCY"))).thenThrow(new IllegalStateException("catalog down"));
		ToolPreflightService preflight = prepareExportService(schemas);
		ExportFilterDraftStore draftStore = mock(ExportFilterDraftStore.class);
		preflight.setExportFilterDraftStore(draftStore);
		when(draftStore.read("session-export", "run-export"))
				.thenReturn(new ExportFilterDraftStore.Draft(List.of(), 2L));
		AiContext context = AiContext.of("export", "EXPORT", "EXPORT", 42L, "ACTIVE", Map.of(
				RunContextRefresher.EXTRA_CREATE_TASK_CONDITIONS,
				"{\"fields\":[{\"fieldCode\":\"taxCalcCommunityCode\",\"operator\":\"IN\",\"value\":[\"0021\"]}]}"));

		assertThatThrownBy(() -> preflight.prepareExport("session-export", "run-export",
				"{\"taskId\":\"42\"}", context))
				.isInstanceOf(RunContextRefresher.ExportFilterDraftWriteException.class)
				.satisfies(ex -> assertThat(ex.getCause())
						.isInstanceOf(IllegalStateException.class)
						.hasMessageContaining("CURRENCY"));
		verify(draftStore, never()).write(anyString(), anyString(), anyList());
	}

	@Test
	void startReviewPreflightExposesServerOptionsOnlyAndDefaultsEmpty() {
		Task task = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		stubTask(task);
		ReviewService reviewService = mock(ReviewService.class);
		TestService preflight = new TestService(this.jobService, this.taskFileRepository, null);
		preflight.setReviewService(reviewService);
		when(reviewService.listReviewers()).thenReturn(List.of(
				reviewer("101", "当前用户"), reviewer("102", "复核人02"), reviewer("103", "")));
		when(reviewService.reviewReadiness(any(Task.class))).thenReturn(ReviewService.ReviewReadiness.ready(precheck()));
		AiContext context = AiContext.of("import", "IMPORT", "PRECHECK", 5L, "ACTIVE", Map.of());

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				new TenantUser(1L, 101L), RequestContext.EN)) {
			ToolPreflightService.PreflightReport report = preflight.inspect("start_review", "{}", context);

			assertThat(report.pass()).isTrue();
			assertThat(report.target()).containsOnlyKeys("review");
			Map<String, Object> review = reviewTarget(report);
			assertThat(review).containsEntry("taskId", "5").containsEntry("precheckJobId", "9")
					.doesNotContainKey("reviewerId");
			assertThat((List<Map<String, Object>>) review.get("options")).hasSize(2)
					.extracting(option -> option.get("value")).containsExactly("102", "103");
			assertThat(report.checks()).extracting(ToolPreflightService.PreflightReport.Check::code)
					.contains("TASK_EXISTS", "TYPE_MATCH", "REVIEW_ASSIGNMENT");
			org.mockito.Mockito.verify(reviewService, org.mockito.Mockito.never())
					.inspectAssignment(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
		}
	}

	@Test
	void startReviewPreflightRejectsModelReviewerIdAndAnyBusinessArgumentsWithoutInspection() {
		Task task = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		stubTask(task);
		ReviewService reviewService = mock(ReviewService.class);
		TestService preflight = new TestService(this.jobService, this.taskFileRepository, null);
		preflight.setReviewService(reviewService);
		AiContext context = AiContext.of("import", "IMPORT", "PRECHECK", 5L, "ACTIVE", Map.of());

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				new TenantUser(1L, 101L), RequestContext.EN)) {
			ToolPreflightService.PreflightReport explicit = preflight.inspect("start_review",
					"{\"reviewerId\":\"102\"}", context);

			assertThat(explicit.pass()).as("模型/伪造 reviewerId 必须预检失败关闭").isFalse();
			assertThat(explicit.isExpectedReviewStateConflict()).as("非法参数不得进入内部静默分类").isFalse();
			ToolPreflightService.PreflightReport.Check assignment = explicit.checks().stream()
					.filter(item -> "REVIEW_ASSIGNMENT".equals(item.code())).findFirst().orElseThrow();
			assertThat(assignment.pass()).isFalse();
			assertThat(assignment.args()).containsEntry("errorCode", ErrorCodes.REVIEW_STATE_INVALID);
			org.mockito.Mockito.verifyNoInteractions(reviewService);

			ToolPreflightService.PreflightReport extra = preflight.inspect("start_review",
					"{\"taskId\":\"5\"}", context);
			assertThat(extra.pass()).isFalse();
			ToolPreflightService.PreflightReport wrongType = preflight.inspect("start_review",
					"{\"reviewerId\":102}", context);
			assertThat(wrongType.pass()).isFalse();
			org.mockito.Mockito.verifyNoInteractions(reviewService);
		}
	}

	@Test
	void startReviewPreflightRejectsTrailingTokensWithoutInspection() {
		Task task = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		stubTask(task);
		ReviewService reviewService = mock(ReviewService.class);
		TestService preflight = new TestService(this.jobService, this.taskFileRepository, null);
		preflight.setReviewService(reviewService);
		when(reviewService.listReviewers()).thenReturn(List.of(
				reviewer("101", "当前用户"), reviewer("102", "复核人02")));
		when(reviewService.reviewReadiness(any(Task.class))).thenReturn(ReviewService.ReviewReadiness.ready(precheck()));
		AiContext context = AiContext.of("import", "IMPORT", "PRECHECK", 5L, "ACTIVE", Map.of());

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				new TenantUser(1L, 101L), RequestContext.EN)) {
			ToolPreflightService.PreflightReport trailing = preflight.inspect("start_review",
					"{} {\"reviewerId\":\"102\"}", context);

			assertThat(trailing.pass()).as("空对象后的尾随 JSON 必须按业务参数失败关闭").isFalse();
			ToolPreflightService.PreflightReport.Check assignment = trailing.checks().stream()
					.filter(item -> "REVIEW_ASSIGNMENT".equals(item.code())).findFirst().orElseThrow();
			assertThat(assignment.pass()).isFalse();
			assertThat(assignment.args()).containsEntry("errorCode", ErrorCodes.REVIEW_STATE_INVALID);
			org.mockito.Mockito.verifyNoInteractions(reviewService);
		}
	}

	@Test
	void startReviewConfirmationUsesHostSelectedReviewerAndRejectsAssignedTask() {
		Task task = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		stubTask(task);
		ReviewService reviewService = mock(ReviewService.class);
		TestService preflight = new TestService(this.jobService, this.taskFileRepository, null);
		preflight.setReviewService(reviewService);
		when(reviewService.listReviewers()).thenReturn(List.of(
				reviewer("101", "当前用户"), reviewer("102", "复核人02"), reviewer("103", "")));
		when(reviewService.inspectAssignment(5L, 102L))
				.thenReturn(new ReviewService.AssignmentInspection(ReviewService.AssignmentStatus.READY,
						task, precheck()))
				.thenThrow(new ConflictException(ErrorCodes.REVIEW_STATE_INVALID, "already assigned"));
		when(reviewService.inspectAssignment(5L, 103L))
				.thenThrow(new ConflictException(ErrorCodes.REVIEWER_INVALID, "not a candidate"));
		AiContext context = AiContext.of("import", "IMPORT", "PRECHECK", 5L, "ACTIVE", Map.of());

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				new TenantUser(1L, 101L), RequestContext.EN)) {
			ToolPreflightService.PreflightReport ready = preflight.inspectStartReviewConfirmation(context, 102L);
			ToolPreflightService.PreflightReport assigned = preflight.inspectStartReviewConfirmation(context, 102L);

			assertThat(ready.pass()).isTrue();
			assertThat(assigned.pass()).isFalse();
			assertThat(assigned.checks().stream()
					.filter(item -> "REVIEW_ASSIGNMENT".equals(item.code())).findFirst().orElseThrow().args())
					.containsEntry("errorCode", ErrorCodes.REVIEW_STATE_INVALID);
			assertThat(assigned.target()).containsOnlyKeys("review");
			assertThat(reviewTarget(assigned)).doesNotContainKey("reviewerId");
			assertThat(ready.target()).containsOnlyKeys("review");
			Map<String, Object> review = reviewTarget(ready);
			assertThat(review).containsEntry("taskId", "5").containsEntry("precheckJobId", "9")
					.doesNotContainKey("reviewerId");
			assertThat((List<Map<String, Object>>) review.get("options")).hasSize(2)
					.extracting(option -> option.get("value")).containsExactly("102", "103");
			ToolPreflightService.PreflightReport.Check assignment = ready.checks().stream()
					.filter(item -> "REVIEW_ASSIGNMENT".equals(item.code())).findFirst().orElseThrow();
			assertThat(assignment.pass()).isTrue();
			assertThat(assignment.args()).containsEntry("reviewerId", "102");

			ToolPreflightService.PreflightReport invalid = preflight.inspectStartReviewConfirmation(context, 103L);
			assertThat(invalid.pass()).isFalse();
			ToolPreflightService.PreflightReport.Check rejected = invalid.checks().stream()
					.filter(item -> "REVIEW_ASSIGNMENT".equals(item.code())).findFirst().orElseThrow();
			assertThat(rejected.args()).containsEntry("errorCode", ErrorCodes.REVIEWER_INVALID);
			assertThat(reviewTarget(invalid)).doesNotContainKey("reviewerId");
		}
	}

	@Test
	void startReviewPreflightUsesReadinessBlockReasonForDetailAndNextStep() {
		Task task = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		stubTask(task);
		ReviewService reviewService = mock(ReviewService.class);
		TestService preflight = new TestService(this.jobService, this.taskFileRepository, null);
		preflight.setReviewService(reviewService);
		when(reviewService.listReviewers()).thenReturn(List.of(reviewer("101", "当前用户"),
				reviewer("102", "复核人02")));
		when(this.jobService.latestPrecheck(5L)).thenReturn(Optional.empty());
		AiContext context = AiContext.of("import", "IMPORT", "REVIEW", 5L, "COMPLETED", Map.of());
		Map<ReviewService.ReviewBlockReason, String> zhDetails = Map.ofEntries(
				Map.entry(ReviewService.ReviewBlockReason.PENDING_REVIEW, "待复核，无需重复提交"),
				Map.entry(ReviewService.ReviewBlockReason.APPROVED, "已通过复核"),
				Map.entry(ReviewService.ReviewBlockReason.PUBLISHED, "已发布"),
				Map.entry(ReviewService.ReviewBlockReason.CANCELLED, "已取消"),
				Map.entry(ReviewService.ReviewBlockReason.NO_PRECHECK, "请先完成预检"),
				Map.entry(ReviewService.ReviewBlockReason.PRECHECK_PENDING, "等待预检完成"),
				Map.entry(ReviewService.ReviewBlockReason.PRECHECK_RUNNING, "等待预检完成"),
				Map.entry(ReviewService.ReviewBlockReason.PRECHECK_FAILED, "重新完成有效预检"),
				Map.entry(ReviewService.ReviewBlockReason.PRECHECK_ERRORS, "重新完成有效预检"),
				Map.entry(ReviewService.ReviewBlockReason.STALE_ROUND, "旧预检已失效"),
				Map.entry(ReviewService.ReviewBlockReason.INPUT_DRIFT, "核对输入"),
				Map.entry(ReviewService.ReviewBlockReason.IN_FLIGHT, "等待当前执行结束"),
				Map.entry(ReviewService.ReviewBlockReason.NOT_IMPORT, "不支持提交复核"));

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				new TenantUser(1L, 101L), RequestContext.ZH)) {
			for (Map.Entry<ReviewService.ReviewBlockReason, String> entry : zhDetails.entrySet()) {
				String errorCode = entry.getKey() == ReviewService.ReviewBlockReason.INPUT_DRIFT
						? ErrorCodes.REVIEW_IMPORT_STALE
						: entry.getKey() == ReviewService.ReviewBlockReason.IN_FLIGHT
						? ErrorCodes.JOB_ALREADY_RUNNING : ErrorCodes.REVIEW_STATE_INVALID;
				when(reviewService.reviewReadiness(any(Task.class))).thenReturn(
						ReviewService.ReviewReadiness.blocked(entry.getKey(), errorCode));
				ToolPreflightService.PreflightReport report = preflight.inspect("start_review", "{}", context);
				ToolPreflightService.PreflightReport.Check assignment = report.checks().stream()
						.filter(item -> "REVIEW_ASSIGNMENT".equals(item.code())).findFirst().orElseThrow();
				assertThat(report.pass()).isFalse();
				assertThat(report.isExpectedReviewStateConflict()).as("blockReason=%s", entry.getKey()).isTrue();
				assertThat(assignment.args()).containsEntry("reviewBlockReason", entry.getKey().name())
						.containsEntry("errorCode", errorCode);
				assertThat(assignment.detail()).as("blockReason=%s", entry.getKey())
						.contains(entry.getKey().name()).contains(entry.getValue());
				assertThat(report.failureMessage()).contains(entry.getKey().name())
						.doesNotContain("修正后重试", "重新上传");
			}
		}
		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				new TenantUser(1L, 101L), RequestContext.EN)) {
			when(reviewService.reviewReadiness(any(Task.class))).thenReturn(ReviewService.ReviewReadiness.blocked(
					ReviewService.ReviewBlockReason.PENDING_REVIEW, ErrorCodes.REVIEW_STATE_INVALID));
			ToolPreflightService.PreflightReport report = preflight.inspect("start_review", "{}", context);
			assertThat(report.checks().stream().filter(item -> "REVIEW_ASSIGNMENT".equals(item.code()))
					.findFirst().orElseThrow().detail()).contains("pending review", "do not submit again");
			assertThat(report.failureMessage()).doesNotContain("Fix the reasons above", "upload them again");
		}
	}

	@Test
	void startReviewPreflightPropagatesRunnerStateUnknownForVisibleUnavailableChannel() {
		Task task = task(Task.TaskType.IMPORT, Task.TaskStatus.ACTIVE);
		stubTask(task);
		ReviewService reviewService = mock(ReviewService.class);
		TestService preflight = new TestService(this.jobService, this.taskFileRepository, null);
		preflight.setReviewService(reviewService);
		when(reviewService.reviewReadiness(any(Task.class)))
				.thenThrow(new IllegalStateException("runner state is unavailable"));
		AiContext context = AiContext.of("import", "IMPORT", "PRECHECK", 5L, "ACTIVE", Map.of());

		try (RequestContextUtils.SafeCloseable ignored = RequestContextUtils.useContext(
				new TenantUser(1L, 101L), RequestContext.ZH)) {
			assertThatThrownBy(() -> preflight.inspect("start_review", "{}", context))
					.isInstanceOf(IllegalStateException.class)
					.hasMessageContaining("runner state is unavailable");
		}
	}

	@SuppressWarnings("unchecked")
	private static Map<String, Object> reviewTarget(ToolPreflightService.PreflightReport report) {
		return (Map<String, Object>) report.target().get("review");
	}

	private static Reviewer reviewer(String id, String name) {
		Reviewer reviewer = new Reviewer();
		reviewer.setId(id);
		reviewer.setName(name);
		return reviewer;
	}

	// ── helpers ────────────────────────────────────────────────────────────

	private ToolPreflightService prepareExportService(ExportFilterSchemaService schemas) {
		return prepareExportService(schemas, mockOptionService(), exportTask(List.of("CURRENCY")));
	}

	private ToolPreflightService prepareExportService(ExportFilterSchemaService schemas,
			ExportFilterOptionService options) {
		return prepareExportService(schemas, options, exportTask(List.of("CURRENCY")));
	}

	private ToolPreflightService prepareExportService(ExportFilterSchemaService schemas, Task task) {
		return prepareExportService(schemas, mockOptionService(), task);
	}

	private static ExportFilterOptionService mockOptionService() {
		ExportFilterOptionService options = mock(ExportFilterOptionService.class);
		when(options.taxUnits()).thenReturn(new TaxUnitCatalog().enabledUnits());
		return options;
	}

	private ToolPreflightService prepareExportService(ExportFilterSchemaService schemas,
			ExportFilterOptionService options, Task task) {
		when(this.jobService.findTask(42L)).thenReturn(Optional.of(task));
		TestService preflight = new TestService(this.jobService, this.taskFileRepository,
				mock(DefinitionService.class));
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
		when(definitions.findAll()).thenReturn(List.of(configDefinition("MERP_HTAX_SS_140"),
				configDefinition("MERP_HTAX_SS_030")));
		TestService service = new TestService(this.jobService, this.taskFileRepository, definitions);
		ExportFilterSchemaService schemas = mock(ExportFilterSchemaService.class);
		this.summarySchemas = schemas;
		service.setExportFilterSchemaService(schemas);
		when(schemas.displayNameFor(any(), eq("MERP_HTAX_SS_140"))).thenReturn("税则配置");
		when(schemas.displayNameFor(any(), eq("MERP_HTAX_SS_030"))).thenReturn("计税单元配置");
		when(schemas.schemaFor(any(), eq("MERP_HTAX_SS_140"))).thenReturn(List.of(new ExportFilterDefinition(
				"taxCalcCommunityCode", "计税单元A", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.schemaFor(any(), eq("MERP_HTAX_SS_030"))).thenReturn(List.of(new ExportFilterDefinition(
				"taxCalcCommunityCode", "计税单元B", ExportFilterControl.MULTI_SELECT, null, false)));
		when(schemas.commonFilters()).thenReturn(List.of(new ExportFilterDefinition(
				TaxUnitCatalog.COMMON_FIELD_CODE, "计税单元", ExportFilterControl.MULTI_SELECT, null, false)));
		return service;
	}

	private ToolPreflightService createConditionValidationService() {
		DefinitionService definitions = mock(DefinitionService.class);
		when(definitions.findAll()).thenReturn(List.of(configDefinition("CURRENCY")));
		TestService validated = new TestService(this.jobService, this.taskFileRepository, definitions);
		com.example.configmgr.export.filter.ExportFilterSchemaService schemas =
				mock(com.example.configmgr.export.filter.ExportFilterSchemaService.class);
		validated.setExportFilterSchemaService(schemas);
		validated.setExportFilterConditionValidator(new com.example.configmgr.export.filter.ExportFilterConditionValidator(
				schemas, mock(com.example.configmgr.export.filter.ExportFilterOptionService.class)));
		when(schemas.schemaFor(any(), eq("CURRENCY"))).thenReturn(List.of(new com.example.configmgr.export.filter.ExportFilterDefinition(
				"code", "编码", com.example.configmgr.export.filter.ExportFilterControl.EXACT_TEXT, null, false)));
		return validated;
	}

	private void stubTask(Task task) {
		when(this.jobService.findTask(task.getId())).thenReturn(Optional.of(task));
		when(this.jobService.finalizedConflict(task, Job.JobType.EXPORT)).thenReturn(null);
		when(this.jobService.finalizedConflict(task, Job.JobType.PRECHECK)).thenReturn(null);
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

	private static ConfigDefinition configDefinition(String code) {
		ConfigDefinition definition = new ConfigDefinition();
		definition.setCode(code);
		return definition;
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
							DefinitionService definitionService) {
			super(jobService, taskFileRepository, definitionService);
		}

		private PreflightReport inspect(String toolName, String argumentsJson) {
			return super.inspect(toolName, argumentsJson, null);
		}
	}

}
