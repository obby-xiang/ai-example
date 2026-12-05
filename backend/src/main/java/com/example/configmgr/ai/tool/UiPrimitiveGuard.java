package com.example.configmgr.ai.tool;

import com.example.configmgr.ai.config.AiJsonUtils;
import com.fasterxml.jackson.databind.JsonNode;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 上传交接工具（{@code ui_request_upload}）的下发前 / 回灌前复核。
 *
 * <h2>为什么需要（复用 {@link FrontendToolGuard} 扩展点）</h2>
 * 上传交接与生成式表单、表格写工具同属 {@link ToolMeta.Channel#FRONTEND}：后端方法体是哨兵桩，
 * 模型给的参数<b>一路直达浏览器</b>。它要驱动的是一张"等人手势选文件"的对话卡，因此必须在
 * <b>下发之前</b>把"选择器形态的入参"与"文件路径一类入参"整条拒掉，而不是指望前端在解析阶段拦。
 *
 * <p>挂起机制一行不改：{@code SpToolCallingManager#inspectFrontendArguments} 按
 * {@link #supports(String)} 首个命中即返回，本复核器只认领上传交接一个工具名。
 *
 * <h2>入参三项</h2>
 * <ol>
 * <li><b>禁键</b>：出现 {@code selector/xpath/html/css/path/filePath/filename/file/dir} 任一键 ⇒ 整条拒绝
 *   （"模型产选择器"与"接受文件路径"是本设计明文不做的两件事）；</li>
 * <li><b>ref</b>：{@code ^[A-Za-z0-9_-]+(\.[A-Za-z0-9_-]+){2,}$} —— <b>段字符集含大写与下划线</b>
 *   （真实 defCode 可能是 {@code CONFIG_CODE} / {@code TEST_CODE}）；</li>
 * <li><b>accept</b>：只能收窄到 {@code xlsx/zip} 的子集（放宽页面的上传白名单不是模型的权利）。</li>
 * </ol>
 *
 * <h2>回灌一项</h2>
 * 结果文本不得含盘符路径、{@code file://}、HTML/脚本片段（`<script` / `<iframe` / `javascript:`）——
 * 回灌文本会进模型上下文与台账，任何可执行片段都不该从这条通道流出去。
 */
@Component
public class UiPrimitiveGuard implements FrontendToolGuard {

    /**
     * 入参里**永不接受**的键（出现即整条拒绝）。
     */
    static final Set<String> FORBIDDEN_KEYS = Set.of(
            "selector", "xpath", "html", "css", "path", "filePath", "filename", "file", "dir", "directory");

    private static final Set<String> ACCEPT_EXTENSIONS = Set.of("xlsx", "zip");

    /**
     * ref：段字符集 `[A-Za-z0-9_-]+`，至少三段（`page.region.name`）。
     */
    static final Pattern REF_PATTERN = Pattern.compile("^[A-Za-z0-9_-]+(\\.[A-Za-z0-9_-]+){2,}$");

    /**
     * 盘符路径 / file 协议 / 脚本片段（回灌文本的禁用形态）。
     */
    private static final Pattern RESULT_FORBIDDEN = Pattern.compile(
            "([A-Za-z]:[\\\\/])|(file://)|(<script)|(<iframe)|(javascript:)", Pattern.CASE_INSENSITIVE);

    @Override
    public boolean supports(String toolName) {
        return isSupported(toolName);
    }

    @Override
    public boolean isSupported(String toolName) {
        return AiToolNames.UI_REQUEST_UPLOAD.equals(toolName);
    }

    @Override
    public Verdict inspectArguments(String argumentsJson) {
        JsonNode root;
        try {
            String text = StringUtils.defaultIfBlank(argumentsJson, "{}");
            root = AiJsonUtils.OBJECT_MAPPER.readTree(text);
        } catch (Exception ex) {
            return Verdict.reject("UI_PRIMITIVE_ARGUMENTS_REJECTED", "入参不是合法 JSON，未下发到前端",
                    List.of("入参原文无法解析为 JSON 对象（工具未挂起、界面未被操作）"));
        }
        if (root == null || !root.isObject()) {
            return Verdict.reject("UI_PRIMITIVE_ARGUMENTS_REJECTED", "入参必须是 JSON 对象，未下发到前端",
                    List.of("顶层应为 {...}"));
        }
        List<String> reasons = new ArrayList<>();
        inspectForbiddenFields(root, reasons);
        inspectRef(root, reasons);
        inspectAccept(root, reasons);
        if (!reasons.isEmpty()) {
            return Verdict.reject("UI_PRIMITIVE_ARGUMENTS_REJECTED",
                    "上传交接参数不合法，未下发到前端（没有挂起、界面未被操作）", reasons);
        }
        return Verdict.accept();
    }

    private static void inspectForbiddenFields(JsonNode root, List<String> reasons) {
        root.fieldNames().forEachRemaining(key -> {
            if (FORBIDDEN_KEYS.contains(key)) {
                reasons.add("禁止键 `" + key + "`：本工具只接受 ref/accept 一类语义参数，不接受选择器或文件路径");
            }
        });
    }

    private static void inspectRef(JsonNode root, List<String> reasons) {
        String ref = text(root, "ref");
        if (ref != null && !REF_PATTERN.matcher(ref).matches()) {
            reasons.add("`ref` 形如 import.upload.choose（至少三段，段字符集 [A-Za-z0-9_-]，实际：" + ref + "）");
        }
    }

    private static void inspectAccept(JsonNode root, List<String> reasons) {
        JsonNode accept = root.get("accept");
        if (accept == null || accept.isNull()) {
            return;
        }
        if (!accept.isArray()) {
            reasons.add("`accept` 必须是扩展名数组（只能收窄到 xlsx / zip）");
            return;
        }
        for (JsonNode item : accept) {
            String ext = item.isTextual() ? StringUtils.lowerCase(StringUtils.removeStart(item.asText(), ".")) : "";
            if (!ACCEPT_EXTENSIONS.contains(ext)) {
                reasons.add("`accept` 只能收窄到 xlsx / zip（收到：" + item + "）");
            }
        }
    }

    @Override
    public Verdict inspectResult(String argumentsJson, String resultJson) {
        String text = StringUtils.defaultString(resultJson);
        if (RESULT_FORBIDDEN.matcher(text).find()) {
            return Verdict.reject("UI_PRIMITIVE_RESULT_REJECTED", "回灌结果含路径或可执行片段，已拒绝采用",
                    List.of("结果里出现了盘符路径 / file:// / <script> / <iframe> / javascript: 之一；"
                            + "上传交接的回灌只允许纯文本描述（不含任何文件路径与可执行片段）"));
        }
        return Verdict.accept();
    }

    private static String text(JsonNode root, String field) {
        JsonNode node = root.get(field);
        return node != null && node.isTextual() ? node.asText() : null;
    }
}
