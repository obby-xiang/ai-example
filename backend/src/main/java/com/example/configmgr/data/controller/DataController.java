package com.example.configmgr.data.controller;

import com.example.configmgr.common.ApiResponse;
import com.example.configmgr.common.LogThrottler;
import com.example.configmgr.data.entity.ConfigDataRow;
import com.example.configmgr.data.repo.ConfigDataRowRepository;
import com.example.configmgr.data.service.ConfigDataService;
import com.example.configmgr.data.service.QueryCondition;
import com.example.configmgr.definition.entity.ConfigDefinition;
import com.example.configmgr.definition.service.DefinitionService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.data.domain.Page;
import org.springframework.data.domain.PageRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

@Slf4j
@RestController
@RequestMapping("/api/data")
@RequiredArgsConstructor
public class DataController {

    private final ConfigDataRowRepository dataRowRepository;
    private final DefinitionService definitionService;
    private final ConfigDataService configDataService;

    /**
     * scopeType 未传时按配置定义的层级推导（而非写死 GLOBAL）
     */
    private String effectiveScopeType(String defCode, String scopeType) {
        if (StringUtils.isNotBlank(scopeType)) {
            return scopeType;
        }
        try {
            return definitionService.findByCode(defCode).getLevel().name();
        } catch (Exception e) {
            LogThrottler.warn(log, "DataController.scopeFallback", "Definition scope lookup failed; using GLOBAL", e);
            return "GLOBAL";
        }
    }

    /**
     * 数据列表（分页）。
     *
     * <p>新增 {@code conditions} 入参（{@link QueryCondition} 的 JSON）：无条件时走 DB 分页
     * （scopeType + scopeKey 收窄），有条件时按同口径逐行求值后再分页，
     * 故前端不再需要"只筛当前页"的镜像求值器。
     *
     * <p><b>分页缺省 20</b>：与数据浏览器（{@code frontend/src/views/DataBrowserView.vue} 的
     * {@code const size = ref(20)}）一致。依据业界依据 §8「分页大小主流默认」：GitHub 默认 30 /
     * 上限 100、Stripe 默认 10 / 范围 1–100。
     *
     * <p><b>后端未强制硬上限</b>：本端点对 {@code size} 无 clamp、无校验，直通 {@code PageRequest.of}，
     * 任意大值不会被拒也不会被截断。若要强制，可选 {@code Math.min(size, 100)}（静默夹取）或
     * {@code @Max(100)} 校验 + 400（显式拒绝）。
     *
     * <p><b>改分页缺省值须连带复核</b>：{@code frontend/src/views/DataBrowserView.vue} 的
     * {@code const size = ref(20)} 与同页 {@code :page-sizes} 选项表（20/50/100）—— 三者须同口径。
     */
    @GetMapping("/{defCode}")
    public ApiResponse<Page<ConfigDataRow>> list(@PathVariable String defCode,
                                                 @RequestParam(required = false) String scopeType,
                                                 @RequestParam(required = false) String scopeKey,
                                                 @RequestParam(required = false) String conditions,
                                                 @RequestParam(defaultValue = "0") int page,
                                                 @RequestParam(defaultValue = "20") int size) {
        QueryCondition cond = configDataService.parseCondition(conditions);
        if (cond != null) {
            return ApiResponse.ok(configDataService.findPagedFiltered(defCode, scopeKey, cond, page, size));
        }
        return ApiResponse.ok(dataRowRepository.findRowsInScopePaged(
                defCode, effectiveScopeType(defCode, scopeType), scopeKey,
                PageRequest.of(page, size)));
    }

    /**
     * 与导出作业一致的真实行数：定义的全部已发布行，再应用同一查询条件。
     */
    @GetMapping("/{defCode}/count")
    public ApiResponse<Map<String, Long>> count(@PathVariable String defCode,
                                                @RequestParam(required = false) String scopeType,
                                                @RequestParam(required = false) String scopeKey,
                                                @RequestParam(required = false) String conditions) {
        QueryCondition cond = configDataService.parseCondition(conditions);
        long count = cond == null
                ? configDataService.count(defCode, effectiveScopeType(defCode, scopeType), null)
                : configDataService.countFiltered(defCode, null, cond);
        return ApiResponse.ok(Map.of("count", count));
    }
}
