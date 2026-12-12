package com.example.configmgr.ai.config;

import com.example.configmgr.common.ErrorCodes;
import com.example.configmgr.ai.observe.LogSampling;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.databind.JsonNode;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.collections4.CollectionUtils;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.Strings;
import org.apache.commons.lang3.StringUtils;
import org.springframework.lang.NonNull;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 上游连通性探活／模型拉取（模型配置专项 §3.5 的 {@code /test} 与 {@code /models/fetch}）。
 *
 * <h2>为什么用 JDK {@link HttpClient}</h2>
 * 零新依赖（本仓"依赖引入需显式裁决"），且这是一个<b>一次性的 GET</b>：不需要 Spring 的
 * WebClient/连接池，也不需要把 chat 那套 WebClient 配置（重试/观测/网关）带进来。
 *
 * <h2>响应体上限</h2>
 * 按字节收（{@code ofByteArray}），解析前截断到 {@value #MAX_BODY_BYTES} 字节 —— 上游回一个
 * 超大 /models 不会把解析器拖死；被截断的 JSON 解析失败 ⇒ {@code MODELS_INVALID}（可判定）。
 *
 * <h2>四档错误面（设计稿 §3.5 的稳定 code，禁止自由文本）</h2>
 * <table>
 * <tr><th>上游事实</th><th>code</th></tr>
 * <tr><td>200 且 {@code {data:[{id}]}}（或顶层数组）</td><td>{@code null} + ok=true</td></tr>
 * <tr><td>401 / 403</td><td>{@code AUTH_FAILED}</td></tr>
 * <tr><td>404 / 405 / 其它非 2xx（含 5xx）</td><td>{@code MODELS_UNSUPPORTED}（该端点没实现 /models，可手填）</td></tr>
 * <tr><td>200 但不是数组/没有 data</td><td>{@code MODELS_INVALID}</td></tr>
 * <tr><td>超时 / 连接失败 / IO</td><td>{@code UNREACHABLE}</td></tr>
 * <tr><td>私网且开关未开（或 seed 例外未命中）</td><td>{@code BLOCKED_PRIVATE_ENDPOINT}（<b>不发请求</b>）</td></tr>
 * </table>
 *
 * <p>
 * 5xx 归 {@code MODELS_UNSUPPORTED} 而非单列：从"能不能用它拉模型"这个产品问题看，5xx 与 404
 * 是同一个结论（这个端点现在不可用，改手填）；单列一个 {@code UPSTREAM_ERROR} 只会让前端多一条
 * 文案而行动不变。
 */
@Slf4j
@Component
public class AiConnectionProbe {

    public static final String CODE_MODELS_UNSUPPORTED = ErrorCodes.MODELS_UNSUPPORTED;

    public static final String CODE_AUTH_FAILED = ErrorCodes.AUTH_FAILED;

    public static final String CODE_UNREACHABLE = ErrorCodes.UNREACHABLE;

    public static final String CODE_MODELS_INVALID = ErrorCodes.MODELS_INVALID;

    /**
     * 与设计稿 §3.5 的文案一致：后端 message 只是中文兜底，前端按 code 查文案。
     */
    public static final String MESSAGE_MODELS_UNSUPPORTED = "该端点未实现 /models，可手填模型 ID";

    public static final String MESSAGE_AUTH_FAILED = "鉴权失败，请检查 key";

    public static final String MESSAGE_UNREACHABLE = "网络不可达/超时";

    public static final String MESSAGE_MODELS_INVALID = "上游 /models 返回的不是模型数组";

    /**
     * 解析前的响应体字节上限（N-1）：1 MiB ≈ 数万个模型 id，远超任何真实 /models。
     */
    public static final int MAX_BODY_BYTES = 1024 * 1024;

    private final AiProperties properties;

    private final AiEndpointGuard guard;

    /**
     * 复用一个 JDK HttpClient：每次 {@code /test} 新建一个会让"点十次测试连接"留下十个 selector 线程
     * 等着被 GC。连接超时取自配置（{@code app.ai.config.probe-timeout}）。
     *
     * <p><b>超时面治理批① 第 10 项</b>：此前 {@code HttpClient} 在<b>首次构造时固化</b>了当时的
     * {@code probe-timeout}，之后改配置（或测试把它调到 150ms 触发超时档）仍跑旧值 —— 连接超时与
     * 请求超时来自两个不同时刻的配置，是"配置面与运行面说两套话"的典型形态。现在每次调用都读当前值，
     * 值与缓存实例不一致就重建（单实例进程里这是一次启动期抖动，不是热路径）。
     */
    private volatile HttpClient client;

    /**
     * 当前缓存实例所用的连接超时（与 {@link #client} 同一把锁下更新）。
     */
    private volatile Duration clientTimeout;

    public AiConnectionProbe(AiProperties properties, AiEndpointGuard guard) {
        this.properties = properties;
        this.guard = guard;
    }

    /**
     * 取（必要时重建）HttpClient：连接超时 = <b>本次调用读到的</b> {@code probe-timeout}。
     */
    HttpClient client(Duration timeout) {
        HttpClient existing = this.client;
        if (existing != null && Objects.equals(timeout, this.clientTimeout)) {
            return existing;
        }
        synchronized (this) {
            if (this.client != null && Objects.equals(timeout, this.clientTimeout)) {
                return this.client;
            }
            HttpClient rebuilt = HttpClient.newBuilder()
                    .connectTimeout(timeout)
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
            this.client = rebuilt;
            this.clientTimeout = timeout;
            return rebuilt;
        }
    }

    /**
     * 拉一次 {@code GET {baseUrl}{modelsPath}}。
     *
     * @param apiKey  明文 key；空 ⇒ 不发 Authorization（让上游自己回 401，交给 AUTH_FAILED 档）
     * @param trusted 种子行（{@code source=ENV_SEED}）为 true ⇒ 跳过私网判定
     */
    public ProbeResult fetchModels(String baseUrl, String modelsPath, String apiKey, boolean trusted) {
        String base;
        try {
            base = this.guard.checkForOutbound(baseUrl, trusted);
        } catch (AiEndpointGuard.GuardException ex) {
            String message = Strings.CS.equals(AiEndpointGuard.CODE_BLOCKED_PRIVATE_ENDPOINT, ex.getCode())
                    ? "模型服务地址不符合安全要求，请检查配置" : "模型服务地址不合法，请检查配置";
            return new ProbeResult(false, null, 0L, ex.getCode(), message, 0, List.of());
        }
        String path = normalisePath(modelsPath);
        URI uri;
        try {
            uri = URI.create(base + path);
        } catch (IllegalArgumentException ex) {
            return new ProbeResult(false, null, 0L, AiEndpointGuard.CODE_INVALID_BASE_URL,
                    "模型服务地址不合法，请检查配置", 0, List.of());
        }
        return executeModelsRequest(uri, apiKey);
    }

    private ProbeResult executeModelsRequest(URI uri, String apiKey) {
        Duration timeout = this.properties.getConfig().getProbeTimeout();
        long startedAt = System.nanoTime();
        try {
            HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
                    .timeout(timeout)
                    .header("Accept", "application/json")
                    .GET();
            if (StringUtils.isNotBlank(apiKey)) {
                builder.header("Authorization", "Bearer " + apiKey);
            }
            HttpClient client = client(timeout);
            // 同步等一个 future：HttpClient 的 send() 在超时上跨越"连接"与"读取"两段，
            // 但部分平台（代理/慢 DNS）仍会把 connectTimeout 拉长 ⇒ 再用 get(timeout) 兜一道硬闸。
            // N-1（复审）：按字节收（ofByteArray）而不是 ofString —— 解析前先按上限截断，
            // 避免"上游回一个上百 MB 的 /models"把 JSON 解析器与内存拖死。
            CompletableFuture<HttpResponse<byte[]>> future = client.sendAsync(builder.build(),
                    HttpResponse.BodyHandlers.ofByteArray());
            HttpResponse<byte[]> response = future.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
            long latencyMs = (System.nanoTime() - startedAt) / 1_000_000L;
            String body = boundedBody(response.body());
            return interpret(response.statusCode(), body, latencyMs);
        } catch (TimeoutException ex) {
            long elapsed = elapsedMs(startedAt);
            warnProbeFailure("timeout", elapsed, ex);
            return new ProbeResult(false, null, elapsed, CODE_UNREACHABLE, MESSAGE_UNREACHABLE, 0,
                    List.of());
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            long elapsed = elapsedMs(startedAt);
            warnProbeFailure("interrupted", elapsed, ex);
            return new ProbeResult(false, null, elapsed, CODE_UNREACHABLE, MESSAGE_UNREACHABLE, 0,
                    List.of());
        } catch (ExecutionException ex) {
            long elapsed = elapsedMs(startedAt);
            warnProbeFailure("execution", elapsed, ex);
            return new ProbeResult(false, null, elapsed, CODE_UNREACHABLE, MESSAGE_UNREACHABLE, 0,
                    List.of());
        } catch (RuntimeException ex) {
            // URI/客户端装配期的 IllegalArgument 等：仍然只回稳定 code（绝不把上游异常文本漏给前端）
            long elapsed = elapsedMs(startedAt);
            warnProbeFailure("runtime", elapsed, ex);
            return new ProbeResult(false, null, elapsed, CODE_UNREACHABLE, MESSAGE_UNREACHABLE, 0,
                    List.of());
        }
    }

    /**
     * 探活网络层失败的采样告警：只带阶段、耗时与稳定 code，绝不带 URL/key/上游原文。
     * 异常经 {@link LogSafeThrowables#forLog} 脱敏：保留栈帧、去掉可能夹带 host/key 的 message 与 cause。
     */
    private static void warnProbeFailure(String stage, long elapsedMs, Throwable error) {
        if (!LogSampling.canAcquire("ai-probe-" + stage)) {
            return;
        }
        log.warn("model probe request failed stage={} elapsedMs={} code={}", stage, elapsedMs, CODE_UNREACHABLE,
                LogSafeThrowables.forLog("model probe " + stage, error));
    }

    private static long elapsedMs(long startedAt) {
        return (System.nanoTime() - startedAt) / 1_000_000L;
    }

    /**
     * 响应体截断（N-1）：最多解析 {@value #MAX_BODY_BYTES} 字节。
     *
     * <p>
     * 截断的后果是<b>可判定</b>的：一段被切断的 JSON 解析失败 ⇒ {@code MODELS_INVALID}（前端文案
     * "该端点的 /models 返回格式不认识，请手填模型 ID"），不会落成 UNREACHABLE 或 500。
     * 已知残余：JDK HttpClient 仍会把整段 body 读进内存后才交给我们（没有响应体上限配置项）；
     * 截断保护的是<b>解析器与返回列表</b>，不是 RSS —— 真正的字节级上限要换
     * {@code ofInputStream} + 自管读循环与截止时间，当前不实现。
     */
    private static String boundedBody(byte[] body) {
        if (ArrayUtils.isEmpty(body)) {
            return "";
        }
        int length = Math.min(ArrayUtils.getLength(body), MAX_BODY_BYTES);
        if (length < ArrayUtils.getLength(body) && log.isDebugEnabled()) {
            log.debug("probe response body {} bytes, truncating to {} bytes before parsing (MODELS_INVALID is an acceptable outcome)",
                    ArrayUtils.getLength(body), MAX_BODY_BYTES);
        }
        return new String(body, 0, length, StandardCharsets.UTF_8);
    }

    private static String normalisePath(String modelsPath) {
        String path = StringUtils.isNotBlank(modelsPath) ? StringUtils.trim(modelsPath) : "/models";
        return Strings.CS.prependIfMissing(path, "/");
    }

    /**
     * 状态码 + 体 → 结果（把"上游事实"翻译成稳定 code）。
     */
    ProbeResult interpret(int status, String body, long latencyMs) {
        if (status == 401 || status == 403) {
            return new ProbeResult(false, status, latencyMs, CODE_AUTH_FAILED, MESSAGE_AUTH_FAILED, 0, List.of());
        }
        if (status < 200 || status >= 300) {
            return new ProbeResult(false, status, latencyMs, CODE_MODELS_UNSUPPORTED, MESSAGE_MODELS_UNSUPPORTED, 0,
                    List.of());
        }
        ParsedModelIds parsed = parseModelIds(body);
        if (!parsed.isValid()) {
            return new ProbeResult(false, status, latencyMs, CODE_MODELS_INVALID, MESSAGE_MODELS_INVALID, 0,
                    List.of());
        }
        return new ProbeResult(true, status, latencyMs, null, null, CollectionUtils.size(parsed.ids()), parsed.ids());
    }

    /**
     * 从 {@code {data:[{id:"..."}]}} 抽 id；也容 {@code {data:["..."]}} 与顶层数组。
     *
     * @return {@code isValid=false} = 200 但不是模型数组（MODELS_INVALID）
     */
    private ParsedModelIds parseModelIds(String body) {
        if (StringUtils.isBlank(body)) {
            return ParsedModelIds.invalid();
        }
        try {
            JsonNode root = AiJsonUtils.OBJECT_MAPPER.readTree(body);
            JsonNode array = root.isArray() ? root : root.path("data");
            if (!array.isArray()) {
                return ParsedModelIds.invalid();
            }
            List<String> ids = new ArrayList<>();
            for (JsonNode item : array) {
                String id = item.isTextual() ? item.asText() : item.path("id").asText(null);
                if (StringUtils.isNotBlank(id)) {
                    ids.add(id);
                }
            }
            return new ParsedModelIds(true, ids);
        } catch (Exception ex) {
            if (LogSampling.canAcquire("ai-probe-models-json")) {
                log.warn("model list response could not be parsed; treating it as MODELS_INVALID chars={}",
                        StringUtils.length(body), ex);
            }
            return ParsedModelIds.invalid();
        }
    }

    private record ParsedModelIds(boolean isValid, List<String> ids) {

        private ParsedModelIds {
            ids = List.copyOf(CollectionUtils.emptyIfNull(ids));
        }

        private static ParsedModelIds invalid() {
            return new ParsedModelIds(false, List.of());
        }
    }

    /**
     * 一次探活的结果。
     *
     * @param ok         是否拿到合法的模型列表
     * @param status     上游 HTTP 状态（网络层失败为 null）
     * @param latencyMs  端到端耗时
     * @param code       稳定错误码（ok=true 时为 null）
     * @param modelCount 模型数量（ok=false 时为 0）
     * @param models     模型 id 列表（ok=false 时为空）
     */
    public record ProbeResult(@JsonProperty("ok") boolean ok, @JsonProperty("status") Integer status,
                              @JsonProperty("latencyMs") @JsonFormat(shape = JsonFormat.Shape.STRING) long latencyMs,
                              @JsonProperty("code") String code, @JsonProperty("message") String message,
                              @JsonProperty("modelCount") int modelCount,
                              @JsonProperty("models") @NonNull List<String> models) {

        public ProbeResult {
            models = List.copyOf(Objects.requireNonNull(models, "models must not be null"));
        }
    }
}
