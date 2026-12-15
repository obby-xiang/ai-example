package com.example.configmgr.ai.fact;

import com.example.configmgr.ai.config.ProtocolJson;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.RedisKeyCommands;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.HashOperations;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.data.redis.core.script.RedisScript;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * B1 事实存储的进程内 Redis 替身：只建模产品实际发出的 HASH / ZSET / STRING / TTL / pipeline 命令。
 *
 * <p>脚本按首行标记在 Java 侧执行同一语义；pipeline 只用于批量 HMGET。
 */
@SuppressWarnings({"unchecked", "rawtypes"})
public final class FakeFactRedis {

    final Map<String, Map<String, String>> hashes = new ConcurrentHashMap<>();

    final Map<String, Map<String, Double>> zsets = new ConcurrentHashMap<>();

    final Map<String, String> strings = new ConcurrentHashMap<>();

    final Map<String, Duration> ttls = new ConcurrentHashMap<>();

    final List<String> commands = new ArrayList<>();

    final List<String> hMGetFields = new ArrayList<>();

    final List<String> entryKeysRead = new java.util.concurrent.CopyOnWriteArrayList<>();

    volatile String failDeleteContaining;

    volatile boolean failDueRegister;

    volatile Runnable beforeZCard;

    /**
     * 脚本<b>入口</b>的一次性注入点：在替身按标记执行脚本语义之前运行。
     *
     * <p>用途是把"Java 侧 claim 预检通过之后、Lua 真正执行之前"的接管确定性地插进来 ——
     * 这条缝只能存在于两次 Redis 交互之间，真实环境靠网络/调度抖动复现。
     */
    volatile Runnable beforeScript;

    public final StringRedisTemplate redis = mock(StringRedisTemplate.class);

    private final HashOperations<String, Object, Object> hashOps = mock(HashOperations.class);

    private final ZSetOperations<String, String> zSetOps = mock(ZSetOperations.class);

    private final ValueOperations<String, String> valueOps = mock(ValueOperations.class);

    private final SetOperations<String, String> setOps = mock(SetOperations.class);

    private final RedisConnection pipelineConnection = mock(RedisConnection.class);

    private final List<Object> pipelineResults = new ArrayList<>();

    public FakeFactRedis() {
        when(this.redis.opsForHash()).thenReturn(this.hashOps);
        when(this.redis.opsForZSet()).thenReturn(this.zSetOps);
        when(this.redis.opsForValue()).thenReturn(this.valueOps);
        when(this.redis.opsForSet()).thenReturn(this.setOps);
        when(this.setOps.members(anyString())).thenReturn(Set.of());

        when(this.hashOps.entries(anyString())).thenAnswer(invocation -> {
            String key = String.valueOf((Object) invocation.getArgument(0));
            this.entryKeysRead.add(key);
            return new LinkedHashMap<>(this.hashes.getOrDefault(key, Map.of()));
        });
        when(this.hashOps.get(anyString(), any())).thenAnswer(invocation ->
                this.hashes.getOrDefault(String.valueOf((Object) invocation.getArgument(0)), Map.of())
                        .get(String.valueOf((Object) invocation.getArgument(1))));
        doAnswer(invocation -> {
            hash(String.valueOf((Object) invocation.getArgument(0)))
                    .put(String.valueOf((Object) invocation.getArgument(1)),
                            String.valueOf((Object) invocation.getArgument(2)));
            return null;
        }).when(this.hashOps).put(anyString(), any(), any());
        when(this.hashOps.hasKey(anyString(), any())).thenAnswer(invocation ->
                this.hashes.getOrDefault(String.valueOf((Object) invocation.getArgument(0)), Map.of())
                        .containsKey(String.valueOf((Object) invocation.getArgument(1))));

        when(this.zSetOps.add(anyString(), any(), org.mockito.ArgumentMatchers.anyDouble()))
                .thenAnswer(invocation -> {
                    Map<String, Double> target = zset(String.valueOf((Object) invocation.getArgument(0)));
                    String member = String.valueOf((Object) invocation.getArgument(1));
                    double score = ((Number) invocation.getArgument(2)).doubleValue();
                    synchronized (target) {
                        return target.put(member, score) == null;
                    }
                });
        when(this.zSetOps.range(anyString(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong())).thenAnswer(invocation -> {
            Map<String, Double> target = this.zsets.getOrDefault(
                    String.valueOf((Object) invocation.getArgument(0)), Map.of());
            long start = ((Number) invocation.getArgument(1)).longValue();
            long end = ((Number) invocation.getArgument(2)).longValue();
            List<Map.Entry<String, Double>> ordered = new ArrayList<>(target.entrySet());
            ordered.sort(Comparator.<Map.Entry<String, Double>>comparingDouble(Map.Entry::getValue)
                    .thenComparing(Map.Entry::getKey));
            int from = (int) Math.max(0, start);
            int to = end < 0 ? ordered.size() + (int) end : (int) end;
            Set<String> out = new LinkedHashSet<>();
            for (int i = from; i <= to && i < ordered.size(); i++) {
                out.add(ordered.get(i).getKey());
            }
            return out;
        });
        when(this.zSetOps.reverseRange(anyString(), org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyLong())).thenAnswer(invocation -> {
            Map<String, Double> target = this.zsets.getOrDefault(
                    String.valueOf((Object) invocation.getArgument(0)), Map.of());
            long start = ((Number) invocation.getArgument(1)).longValue();
            long end = ((Number) invocation.getArgument(2)).longValue();
            List<Map.Entry<String, Double>> ordered = new ArrayList<>(target.entrySet());
            ordered.sort(Comparator.<Map.Entry<String, Double>>comparingDouble(Map.Entry::getValue)
                    .thenComparing(Map.Entry::getKey).reversed());
            int from = (int) Math.max(0, start);
            int to = end < 0 ? ordered.size() + (int) end : (int) end;
            Set<String> out = new LinkedHashSet<>();
            for (int i = from; i <= to && i < ordered.size(); i++) {
                out.add(ordered.get(i).getKey());
            }
            return out;
        });
        when(this.zSetOps.score(anyString(), any())).thenAnswer(invocation ->
                this.zsets.getOrDefault(String.valueOf((Object) invocation.getArgument(0)), Map.of())
                        .get(String.valueOf((Object) invocation.getArgument(1))));
        when(this.zSetOps.zCard(anyString())).thenAnswer(invocation -> {
            Runnable hook = this.beforeZCard;
            if (hook != null) {
                this.beforeZCard = null;
                hook.run();
            }
            return (long) this.zsets.getOrDefault(
                    String.valueOf((Object) invocation.getArgument(0)), Map.of()).size();
        });
        when(this.zSetOps.remove(anyString(), any())).thenAnswer(invocation -> {
            String key = String.valueOf((Object) invocation.getArgument(0));
            Map<String, Double> target = zset(key);
            Object[] members = invocation.getArguments();
            int start = 1;
            if (members.length == 2 && members[1] instanceof Object[] nested) {
                members = nested;
                start = 0;
            }
            long removed = 0L;
            synchronized (target) {
                for (int i = start; i < members.length; i++) {
                    if (target.remove(String.valueOf(members[i])) != null) {
                        removed++;
                    }
                }
            }
            return removed;
        });

        when(this.valueOps.get(anyString())).thenAnswer(invocation ->
                this.strings.get(String.valueOf((Object) invocation.getArgument(0))));
        when(this.valueOps.setIfAbsent(anyString(), anyString(), any(Duration.class)))
                .thenAnswer(invocation -> {
                    String key = String.valueOf((Object) invocation.getArgument(0));
                    synchronized (this.strings) {
                        if (this.strings.containsKey(key)) {
                            return false;
                        }
                        this.strings.put(key, String.valueOf((Object) invocation.getArgument(1)));
                        this.ttls.put(key, (Duration) invocation.getArgument(2));
                        return true;
                    }
                });
        doAnswer(invocation -> {
            this.strings.put(String.valueOf((Object) invocation.getArgument(0)),
                    String.valueOf((Object) invocation.getArgument(1)));
            return null;
        }).when(this.valueOps).set(anyString(), anyString());
        doAnswer(invocation -> {
            String key = String.valueOf((Object) invocation.getArgument(0));
            this.strings.put(key, String.valueOf((Object) invocation.getArgument(1)));
            this.ttls.put(key, (Duration) invocation.getArgument(2));
            return null;
        }).when(this.valueOps).set(anyString(), anyString(), any(Duration.class));

        when(this.redis.hasKey(anyString())).thenAnswer(invocation ->
                exists(String.valueOf((Object) invocation.getArgument(0))));
        when(this.redis.countExistingKeys(anyCollection())).thenAnswer(invocation -> {
            Collection<String> keys = invocation.getArgument(0);
            long count = 0L;
            for (String key : keys) {
                if (exists(key)) {
                    count++;
                }
            }
            return count;
        });
        when(this.redis.delete(anyString())).thenAnswer(invocation -> {
            String key = String.valueOf((Object) invocation.getArgument(0));
            failIfRequested(key);
            this.commands.add("DEL " + key);
            return delete(key) ? Boolean.TRUE : Boolean.FALSE;
        });
        when(this.redis.delete(anyCollection())).thenAnswer(invocation -> {
            Collection<String> keys = invocation.getArgument(0);
            long removed = 0L;
            for (String key : keys) {
                failIfRequested(key);
                this.commands.add("DEL " + key);
                if (delete(key)) {
                    removed++;
                }
            }
            return removed;
        });
        when(this.redis.expire(anyString(), any(Duration.class))).thenAnswer(invocation -> {
            String key = String.valueOf((Object) invocation.getArgument(0));
            Duration ttl = invocation.getArgument(1);
            this.commands.add("EXPIRE " + key + " " + ttl.toMillis());
            if (!exists(key)) {
                return Boolean.FALSE;
            }
            this.ttls.put(key, ttl);
            return Boolean.TRUE;
        });
        when(this.redis.getExpire(anyString())).thenAnswer(invocation -> {
            Duration ttl = this.ttls.get(String.valueOf((Object) invocation.getArgument(0)));
            return ttl == null ? Duration.ofSeconds(-1) : ttl;
        });
        when(this.redis.execute(any(RedisScript.class), anyList(), any(Object[].class)))
                .thenAnswer(invocation -> {
                    Runnable hook = this.beforeScript;
                    if (hook != null) {
                        this.beforeScript = null;
                        hook.run();
                    }
                    Object[] all = invocation.getArguments();
                    Object[] args = java.util.Arrays.copyOfRange(all, 2, all.length);
                    return executeScript(invocation.getArgument(0), invocation.getArgument(1), args);
                });
        when(this.redis.executePipelined(any(RedisCallback.class))).thenAnswer(invocation -> {
            RedisCallback<?> callback = invocation.getArgument(0);
            synchronized (this.pipelineResults) {
                this.pipelineResults.clear();
                callback.doInRedis(this.pipelineConnection);
                return new ArrayList<>(this.pipelineResults);
            }
        });
        when(this.pipelineConnection.hMGet(any(byte[].class), any(byte[][].class)))
                .thenAnswer(invocation -> {
                    String key = new String((byte[]) invocation.getArgument(0), StandardCharsets.UTF_8);
                    Object[] all = invocation.getArguments();
                    List<byte[]> values = new ArrayList<>(all.length - 1);
                    Map<String, String> map = this.hashes.getOrDefault(key, Map.of());
                    List<String> requested = new ArrayList<>();
                    for (int i = 1; i < all.length; i++) {
                        byte[] field = (byte[]) all[i];
                        String fieldName = new String(field, StandardCharsets.UTF_8);
                        requested.add(fieldName);
                        String value = map.get(fieldName);
                        values.add(value == null ? null : value.getBytes(StandardCharsets.UTF_8));
                    }
                    synchronized (this.hMGetFields) {
                        this.hMGetFields.clear();
                        this.hMGetFields.addAll(requested);
                    }
                    this.pipelineResults.add(values);
                    return null;
                });

        RedisConnectionFactory connectionFactory = mock(RedisConnectionFactory.class);
        RedisConnection connection = mock(RedisConnection.class);
        RedisKeyCommands keyCommands = mock(RedisKeyCommands.class);
        when(this.redis.getConnectionFactory()).thenReturn(connectionFactory);
        when(connectionFactory.getConnection()).thenReturn(connection);
        when(connection.keyCommands()).thenReturn(keyCommands);
        when(keyCommands.scan(any(ScanOptions.class))).thenAnswer(invocation -> {
            ScanOptions options = invocation.getArgument(0);
            String glob = options == null ? null : options.getPattern();
            List<byte[]> matched = new ArrayList<>();
            for (String key : new LinkedHashSet<>(allKeys())) {
                if (glob == null || globMatches(glob, key)) {
                    matched.add(key.getBytes(StandardCharsets.UTF_8));
                }
            }
            Cursor<byte[]> cursor = mock(Cursor.class);
            java.util.concurrent.atomic.AtomicInteger index = new java.util.concurrent.atomic.AtomicInteger();
            when(cursor.hasNext()).thenAnswer(next -> index.get() < matched.size());
            when(cursor.next()).thenAnswer(next -> matched.get(index.getAndIncrement()));
            return cursor;
        });
    }

    private Set<String> allKeys() {
        Set<String> keys = new LinkedHashSet<>();
        keys.addAll(this.strings.keySet());
        keys.addAll(this.hashes.keySet());
        keys.addAll(this.zsets.keySet());
        return keys;
    }

    private static boolean globMatches(String glob, String key) {
        StringBuilder regex = new StringBuilder();
        for (int i = 0; i < glob.length(); i++) {
            char ch = glob.charAt(i);
            if (ch == '*') {
                regex.append(".*");
            } else {
                regex.append(java.util.regex.Pattern.quote(String.valueOf(ch)));
            }
        }
        return key.matches(regex.toString());
    }

    Map<String, String> hash(String key) {
        return this.hashes.computeIfAbsent(key, ignored -> new ConcurrentHashMap<>());
    }

    public void putStringValue(String key, String value) {
        this.strings.put(key, value);
    }

    public void putHashValue(String key, String field, String value) {
        hash(key).put(field, value);
    }

    public void setFailDeleteContaining(String marker) {
        this.failDeleteContaining = marker;
    }

    Map<String, Double> zset(String key) {
        return this.zsets.computeIfAbsent(key, ignored -> new ConcurrentHashMap<>());
    }

    boolean exists(String key) {
        return this.strings.containsKey(key) || this.hashes.containsKey(key) || this.zsets.containsKey(key);
    }

    private void failIfRequested(String key) {
        String marker = this.failDeleteContaining;
        if (marker != null && key.contains(marker)) {
            throw new IllegalStateException("simulated delete failure: " + key);
        }
    }

    private boolean delete(String key) {
        this.ttls.remove(key);
        boolean removed = this.strings.remove(key) != null;
        removed |= this.hashes.remove(key) != null;
        removed |= this.zsets.remove(key) != null;
        return removed;
    }

    Object executeScript(RedisScript<?> script, List<String> keys, Object[] args) {
        String text = String.valueOf(script.getScriptAsString());
        if (text.contains("FACT_ZSCORE_EXISTS")) {
            return this.zsets.getOrDefault(keys.get(0), Map.of())
                    .containsKey(String.valueOf(args[0])) ? "1" : "0";
        }
        if (text.contains("RUN_INDEX_TOTALS")) {
            return runIndexTotals(keys);
        }
        if (text.contains("DUE_PUT_FORWARD")) {
            if (this.failDueRegister) {
                throw new IllegalStateException("simulated due register failure");
            }
            return duePutForward(keys, args);
        }
        if (text.contains("FACT_ARTIFACT_PUT")) {
            return factArtifactPut(keys, args);
        }
        if (text.contains("FACT_CREATE")) {
            return factCreate(keys, args);
        }
        if (text.contains("FACT_REPLACE")) {
            return factReplace(keys, args);
        }
        if (text.contains("FACT_APPEND")) {
            return factAppend(keys, args);
        }
        if (text.contains("FACT_SUMMARY_PUBLISH")) {
            return factSummaryPublish(keys, args);
        }
        if (text.contains("FACT_SUMMARY_PUT")) {
            return factSummaryPut(keys, args);
        }
        if (text.contains("FACT_SUMMARY_ADVANCE")) {
            return factSummaryAdvance(keys, args);
        }
        if (text.contains("FACT_FEEDBACK_PUT")) {
            return factFeedbackPut(keys, args);
        }
        if (text.contains("FACT_FEEDBACK_REMOVE")) {
            return factFeedbackRemove(keys, args);
        }
        if (text.contains("FACT_PENDING_PUT")) {
            return factPendingPut(keys, args);
        }
        if (text.contains("FACT_PENDING_CLOSE_VERSIONED")) {
            return factPendingCloseVersioned(keys, args);
        }
        if (text.contains("FACT_PENDING_CLOSE")) {
            return factPendingClose(keys, args);
        }
        if (text.contains("FACT_GUARD_ACQUIRE")) {
            return factGuardAcquire(keys, args);
        }
        if (text.contains("FACT_GUARD_FINISH")) {
            return factGuardFinish(keys, args);
        }
        throw new UnsupportedOperationException("unmodelled script");
    }

    private List<Object> runIndexTotals(List<String> keys) {
        String raw = this.strings.get(keys.get(1));
        if (raw == null) {
            return List.of(-1L, "count-missing");
        }
        long count;
        try {
            count = Long.parseLong(raw);
        } catch (NumberFormatException ex) {
            return List.of(-1L, "count-invalid");
        }
        if (count < 0L) {
            return List.of(-1L, "count-invalid");
        }
        int zcard = this.zsets.getOrDefault(keys.get(0), Map.of()).size();
        if ((long) zcard != count) {
            return List.of(-1L, "count-zcard-mismatch");
        }
        return List.of(0L, Long.toString(count));
    }

    private Long duePutForward(List<String> keys, Object[] args) {
        String conversationId = String.valueOf(args[0]);
        double target = Double.parseDouble(String.valueOf(args[1]));
        Map<String, Double> due = zset(keys.get(0));
        Double current = due.get(conversationId);
        if (current == null || current < target) {
            due.put(conversationId, target);
            this.ttls.put(keys.get(0), Duration.ofHours(48));
            return 1L;
        }
        return 0L;
    }

    private Long factCreate(List<String> keys, Object[] args) {
        if (exists(keys.get(1))) {
            return -1L;
        }
        Map<String, String> metaHash = hash(keys.get(0));
        String owner = metaHash.get("tenantId");
        if (owner != null) {
            if (!owner.equals(String.valueOf(args[0]))
                    || !String.valueOf(args[1]).equals(metaHash.get("userId"))) {
                return -2L;
            }
            return "1".equals(metaHash.get("schemaVersion")) ? 0L : -3L;
        }
        long created = Long.parseLong(String.valueOf(args[2]));
        metaHash.put("tenantId", String.valueOf(args[0]));
        metaHash.put("userId", String.valueOf(args[1]));
        metaHash.put("createdAt", Long.toString(created));
        metaHash.put("lastUserActivityAt", Long.toString(created));
        metaHash.put("expiresAt", String.valueOf(args[3]));
        metaHash.put("state", "ACTIVE");
        metaHash.put("schemaVersion", "1");
        metaHash.put("epoch", "1");
        metaHash.put("version", "0");
        metaHash.put("turnSeq", "0");
        metaHash.put("messageSeq", "0");
        Duration createTtl = Duration.ofMillis(Long.parseLong(String.valueOf(args[4])));
        this.ttls.put(keys.get(0), createTtl);
        if (keys.size() > 2) {
            this.strings.put(keys.get(2), "0");
            this.ttls.put(keys.get(2), createTtl);
        }
        return 1L;
    }

    private Long factArtifactPut(List<String> keys, Object[] args) {
        String metaKey = keys.get(0);
        String refsKey = keys.get(1);
        String guardKey = keys.get(2);
        if (exists(guardKey)) {
            return -1L;
        }
        Map<String, String> metaHash = hash(metaKey);
        long now = Long.parseLong(String.valueOf(args[2]));
        String currentExpires = metaHash.get("expiresAt");
        if (currentExpires == null) {
            return -2L;
        }
        if (now >= Long.parseLong(currentExpires)) {
            return -5L;
        }
        if (!String.valueOf(args[0]).equals(metaHash.get("tenantId"))
                || !String.valueOf(args[1]).equals(metaHash.get("userId"))) {
            return -2L;
        }
        if (!"1".equals(metaHash.get("schemaVersion"))) {
            return -6L;
        }
        synchronized (metaHash) {
            long epoch = Long.parseLong(metaHash.getOrDefault("epoch", "1"));
            long ttl = Long.parseLong(currentExpires)
                    + Long.parseLong(String.valueOf(args[6])) - now;
            Map<String, String> refs = hash(refsKey);
            String field = String.valueOf(args[4]);
            String value = String.valueOf(args[5]);
            String existing = refs.get(field);
            if (existing != null) {
                if (!existing.equals(value)) {
                    return -3L;
                }
                this.ttls.put(refsKey, Duration.ofMillis(ttl));
                return epoch;
            }
            long expectedEpoch = Long.parseLong(String.valueOf(args[3]));
            if (expectedEpoch <= 0 || expectedEpoch != epoch) {
                return -4L;
            }
            refs.put(field, value);
            this.ttls.put(refsKey, Duration.ofMillis(ttl));
            metaHash.put("epoch", Long.toString(epoch + 1));
            metaHash.put("version", Long.toString(Long.parseLong(
                    metaHash.getOrDefault("version", "0")) + 1));
            return epoch + 1;
        }
    }

    private Long factAppend(List<String> keys, Object[] args) {
        String expectedClaim = args.length > 10 ? String.valueOf(args[10]) : "-";
        if (!"-".equals(expectedClaim) && !expectedClaim.equals(this.strings.get(keys.get(4)))) {
            return -13L;
        }
        String meta = keys.get(0);
        String turns = keys.get(1);
        String turnKey = keys.get(2);
        String guard = keys.get(3);
        if (exists(guard)) {
            return -1L;
        }
        Map<String, String> metaHash = hash(meta);
        long now = Long.parseLong(String.valueOf(args[2]));
        String currentExpires = metaHash.get("expiresAt");
        if (currentExpires != null && now >= Long.parseLong(currentExpires)) {
            return -5L;
        }
        String ownerTenant = metaHash.get("tenantId");
        if (ownerTenant == null
                || !ownerTenant.equals(String.valueOf(args[0]))
                || !String.valueOf(args[1]).equals(metaHash.get("userId"))) {
            return -2L;
        }
        if (!"1".equals(metaHash.get("schemaVersion"))) {
            return -6L;
        }
        synchronized (metaHash) {
            long expiresAt = Long.parseLong(currentExpires);
            long currentEpoch = Long.parseLong(metaHash.getOrDefault("epoch", "1"));
            String clientRequestId = String.valueOf(args[9]);
            if (!clientRequestId.isEmpty()) {
                String prior = metaHash.get("req:" + clientRequestId);
                if (prior != null) {
                    if (!prior.equals(String.valueOf(args[6]))) {
                        return -3L;
                    }
                    return Long.parseLong(hash(turnKey).getOrDefault("epoch", "1"));
                }
            }
            long requestedEpoch = Long.parseLong(String.valueOf(args[8]));
            if (requestedEpoch <= 0 || requestedEpoch != currentEpoch) {
                return -4L;
            }
            TurnFact fact = read(String.valueOf(args[7]), TurnFact.class);
            java.util.Map<String, Boolean> calls = new java.util.HashMap<>();
            java.util.Map<String, Boolean> results = new java.util.HashMap<>();
            String previousKind = null;
            String previousId = null;
            for (MessageFact message : fact.messages()) {
                for (PartFact part : message.parts()) {
                    if ("tool_call".equals(part.kind())) {
                        if (calls.put(part.partId(), Boolean.TRUE) != null) {
                            return -10L;
                        }
                        String priorTurn = metaHash.get("tool:" + part.partId());
                        if (priorTurn != null && !priorTurn.equals(fact.turnId())) {
                            return -7L;
                        }
                    } else if ("tool_result".equals(part.kind())
                            || "artifact_ref".equals(part.kind())) {
                        if (results.put(part.partId(), Boolean.TRUE) != null) {
                            return -8L;
                        }
                        if (!calls.containsKey(part.partId())) {
                            return -9L;
                        }
                        if (!"tool_call".equals(previousKind)
                                || !part.partId().equals(previousId)) {
                            return -12L;
                        }
                    }
                    previousKind = part.kind();
                    previousId = part.partId();
                }
            }
            if ("DONE".equals(fact.status()) || "FINAL".equals(fact.status())) {
                for (String callId : calls.keySet()) {
                    if (!results.containsKey(callId)
                            && !metaHash.containsKey("pendingTool:" + callId)) {
                        return -11L;
                    }
                }
            }
            long nextEpoch = currentEpoch + 1;
            long seq = Long.parseLong(metaHash.getOrDefault("turnSeq", "0")) + 1;
            List<MessageFact> messages = new ArrayList<>();
            long messageSeq = 0L;
            for (MessageFact message : fact.messages()) {
                messageSeq++;
                List<PartFact> parts = new ArrayList<>();
                int partSeq = 0;
                for (PartFact part : message.parts()) {
                    parts.add(part.withPartSeq(++partSeq));
                }
                messages.add(new MessageFact(message.messageId(), messageSeq,
                        message.role(), message.status(), parts, message.metadata()));
            }
            TurnFact stored = new TurnFact(fact.turnId(), seq, nextEpoch,
                    fact.clientRequestId(), fact.startedAt(), fact.status(), messages);
            metaHash.put("turnSeq", Long.toString(seq));
            hash(turnKey).put("fact", write(stored));
            hash(turnKey).put("turnSeq", Long.toString(seq));
            hash(turnKey).put("epoch", Long.toString(nextEpoch));
            zset(turns).put(String.valueOf(args[6]), (double) seq);
            for (String callId : calls.keySet()) {
                metaHash.put("tool:" + callId, fact.turnId());
            }
            if (!clientRequestId.isEmpty()) {
                metaHash.put("req:" + clientRequestId, String.valueOf(args[6]));
            }
            metaHash.put("epoch", Long.toString(nextEpoch));
            metaHash.put("version", Long.toString(Long.parseLong(
                    metaHash.getOrDefault("version", "0")) + 1));
            this.ttls.put(meta, Duration.ofMillis(expiresAt
                    + Long.parseLong(String.valueOf(args[4])) - now));
            this.ttls.put(turns, Duration.ofMillis(expiresAt
                    + Long.parseLong(String.valueOf(args[5])) - now));
            this.ttls.put(turnKey, Duration.ofMillis(expiresAt
                    + Long.parseLong(String.valueOf(args[5])) - now));
            return nextEpoch;
        }
    }

    private Long factReplace(List<String> keys, Object[] args) {
        String expectedClaim = args.length > 10 ? String.valueOf(args[10]) : "-";
        if (!"-".equals(expectedClaim) && !expectedClaim.equals(this.strings.get(keys.get(4)))) {
            return -13L;
        }
        String meta = keys.get(0);
        String turns = keys.get(1);
        String turnKey = keys.get(2);
        String guard = keys.get(3);
        if (exists(guard)) {
            return -1L;
        }
        Map<String, String> metaHash = hash(meta);
        long now = Long.parseLong(String.valueOf(args[2]));
        String currentExpires = metaHash.get("expiresAt");
        if (currentExpires != null && now >= Long.parseLong(currentExpires)) {
            return -5L;
        }
        String ownerTenant = metaHash.get("tenantId");
        if (ownerTenant == null
                || !ownerTenant.equals(String.valueOf(args[0]))
                || !String.valueOf(args[1]).equals(metaHash.get("userId"))) {
            return -2L;
        }
        if (!"1".equals(metaHash.get("schemaVersion"))) {
            return -6L;
        }
        synchronized (metaHash) {
            long expiresAt = Long.parseLong(currentExpires);
            long currentEpoch = Long.parseLong(metaHash.getOrDefault("epoch", "1"));
            String clientRequestId = String.valueOf(args[9]);
            long requestedEpoch = Long.parseLong(String.valueOf(args[8]));
            if (requestedEpoch <= 0 || requestedEpoch != currentEpoch) {
                return -4L;
            }
            TurnFact fact = read(String.valueOf(args[7]), TurnFact.class);
            java.util.Map<String, Boolean> calls = new java.util.HashMap<>();
            java.util.Map<String, Boolean> results = new java.util.HashMap<>();
            String previousKind = null;
            String previousId = null;
            for (MessageFact message : fact.messages()) {
                for (PartFact part : message.parts()) {
                    if ("tool_call".equals(part.kind())) {
                        if (calls.put(part.partId(), Boolean.TRUE) != null) {
                            return -10L;
                        }
                        String priorTurn = metaHash.get("tool:" + part.partId());
                        if (priorTurn != null && !priorTurn.equals(fact.turnId())) {
                            return -7L;
                        }
                    } else if ("tool_result".equals(part.kind())
                            || "artifact_ref".equals(part.kind())) {
                        if (results.put(part.partId(), Boolean.TRUE) != null) {
                            return -8L;
                        }
                        if (!calls.containsKey(part.partId())) {
                            return -9L;
                        }
                        if (!"tool_call".equals(previousKind)
                                || !part.partId().equals(previousId)) {
                            return -12L;
                        }
                    }
                    previousKind = part.kind();
                    previousId = part.partId();
                }
            }
            if ("DONE".equals(fact.status()) || "FINAL".equals(fact.status())) {
                for (String callId : calls.keySet()) {
                    if (!results.containsKey(callId)
                            && !metaHash.containsKey("pendingTool:" + callId)) {
                        return -11L;
                    }
                }
            }
            long nextEpoch = currentEpoch + 1;
            String existingSeq = hash(turnKey).get("turnSeq");
            long seq = existingSeq != null ? Long.parseLong(existingSeq)
                    : Long.parseLong(metaHash.getOrDefault("turnSeq", "0")) + 1;
            List<MessageFact> messages = new ArrayList<>();
            long messageSeq = 0L;
            for (MessageFact message : fact.messages()) {
                messageSeq++;
                List<PartFact> parts = new ArrayList<>();
                int partSeq = 0;
                for (PartFact part : message.parts()) {
                    parts.add(part.withPartSeq(++partSeq));
                }
                messages.add(new MessageFact(message.messageId(), messageSeq,
                        message.role(), message.status(), parts, message.metadata()));
            }
            TurnFact stored = new TurnFact(fact.turnId(), seq, nextEpoch,
                    fact.clientRequestId(), fact.startedAt(), fact.status(), messages);
            metaHash.put("turnSeq", Long.toString(seq));
            hash(turnKey).put("fact", write(stored));
            hash(turnKey).put("turnSeq", Long.toString(seq));
            hash(turnKey).put("epoch", Long.toString(nextEpoch));
            zset(turns).put(fact.turnId(), (double) seq);
            for (String callId : calls.keySet()) {
                metaHash.put("tool:" + callId, fact.turnId());
            }
            if (!clientRequestId.isEmpty()) {
                metaHash.put("req:" + clientRequestId, fact.turnId());
            }
            metaHash.put("epoch", Long.toString(nextEpoch));
            metaHash.put("version", Long.toString(Long.parseLong(
                    metaHash.getOrDefault("version", "0")) + 1));
            this.ttls.put(meta, Duration.ofMillis(expiresAt
                    + Long.parseLong(String.valueOf(args[4])) - now));
            this.ttls.put(turns, Duration.ofMillis(expiresAt
                    + Long.parseLong(String.valueOf(args[5])) - now));
            this.ttls.put(turnKey, Duration.ofMillis(expiresAt
                    + Long.parseLong(String.valueOf(args[5])) - now));
            return nextEpoch;
        }
    }

    private Object factSummaryPublish(List<String> keys, Object[] args) {
        if (exists(keys.get(2))) {
            return List.of(-1L);
        }
        Map<String, String> meta = hash(keys.get(0));
        if (meta.isEmpty()) {
            return List.of(-2L);
        }
        if (!String.valueOf(args[4]).equals(meta.get("tenantId"))
                || !String.valueOf(args[5]).equals(meta.get("userId"))) {
            return List.of(-3L);
        }
        if (!String.valueOf(args[6]).equals(meta.get("schemaVersion"))) {
            return List.of(-4L);
        }
        long now = Long.parseLong(String.valueOf(args[7]));
        String expires = meta.get("expiresAt");
        if (expires == null || now >= Long.parseLong(expires)) {
            return List.of(-2L);
        }
        long epoch = Long.parseLong(meta.getOrDefault("epoch", "0"));
        long metaVersion = Long.parseLong(meta.getOrDefault("version", "0"));
        String leaseVal = this.strings.get(keys.get(3));
        String fenceVal = this.strings.get(keys.get(4));
        if (leaseVal == null || !leaseVal.equals(String.valueOf(args[8]))
                || fenceVal == null || Long.parseLong(fenceVal) != Long.parseLong(String.valueOf(args[9]))) {
            return List.of(-5L);
        }
        Map<String, Object> candidate;
        try {
            candidate = ProtocolJson.READER.forType(Map.class).readValue(String.valueOf(args[0]));
        } catch (Exception ex) {
            return List.of(-10L);
        }
        Object candidateReason = candidate.get("reason");
        if (!"AUTO".equals(candidateReason) && !"MANUAL".equals(candidateReason)
                && !"OVERFLOW".equals(candidateReason)) {
            return List.of(-11L);
        }
        String summaryId = String.valueOf(args[1]);
        Map<String, String> summary = hash(keys.get(1));
        String storedRaw = summary.get("v:" + summaryId);
        String[] fields = {"summaryId", "version", "summaryCoveredSeq", "coveredHash", "model",
                "promptVersion", "inputTokens", "outputTokens", "createdAt", "reason", "content"};
        if (storedRaw != null) {
            Map<String, Object> stored;
            try {
                stored = ProtocolJson.READER.forType(Map.class).readValue(storedRaw);
            } catch (Exception ex) {
                return List.of(-8L);
            }
            String status = String.valueOf(stored.get("status"));
            if (!"ACTIVE".equals(status) && !"SUPERSEDED".equals(status)) {
                return List.of(-8L);
            }
            Object storedReason = stored.get("reason");
            if (!"AUTO".equals(storedReason) && !"MANUAL".equals(storedReason)
                    && !"OVERFLOW".equals(storedReason)) {
                return List.of(-11L);
            }
            for (String field : fields) {
                Object a = stored.get(field);
                Object b = candidate.get(field);
                if (!java.util.Objects.equals(a, b)) {
                    return List.of(-7L);
                }
            }
            long version = ((Number) stored.getOrDefault("version", 0)).longValue();
            return List.of(1L, version, epoch, 1L);
        }
        if (!"ACTIVE".equals(String.valueOf(candidate.get("status")))) {
            return List.of(-8L);
        }
        if (String.valueOf(candidate.getOrDefault("coveredHash", "")).isEmpty()
                || String.valueOf(candidate.getOrDefault("content", "")).isEmpty()) {
            return List.of(-10L);
        }
        long expectedVersion = Long.parseLong(String.valueOf(args[2]));
        long expectedEpoch = Long.parseLong(String.valueOf(args[3]));
        if (expectedEpoch <= 0L || expectedEpoch != epoch) {
            return List.of(-9L);
        }
        long candidateVersion = ((Number) candidate.get("version")).longValue();
        if (candidateVersion != expectedVersion + 1L) {
            return List.of(-6L);
        }
        long candidateSeq = ((Number) candidate.get("summaryCoveredSeq")).longValue();
        String activeId = summary.get("activeId");
        if (activeId != null && !activeId.isEmpty()) {
            String oldRaw = summary.get("v:" + activeId);
            if (oldRaw == null) {
                return List.of(-8L);
            }
            Map<String, Object> old;
            try {
                old = ProtocolJson.READER.forType(Map.class).readValue(oldRaw);
            } catch (Exception ex) {
                return List.of(-8L);
            }
            if (!"ACTIVE".equals(String.valueOf(old.get("status")))) {
                return List.of(-8L);
            }
            long oldVersion = ((Number) old.get("version")).longValue();
            long oldSeq = ((Number) old.get("summaryCoveredSeq")).longValue();
            if (oldVersion != expectedVersion) {
                return List.of(-6L);
            }
            if (candidateSeq <= oldSeq) {
                return List.of(-9L);
            }
            old.put("status", "SUPERSEDED");
            try {
                summary.put("v:" + activeId, ProtocolJson.WRITER.writeValueAsString(old));
            } catch (Exception ex) {
                return List.of(-8L);
            }
        } else {
            if (expectedVersion != 0L) {
                return List.of(-6L);
            }
            if (candidateSeq <= 0L) {
                return List.of(-9L);
            }
        }
        candidate.put("status", "ACTIVE");
        try {
            summary.put("v:" + summaryId, ProtocolJson.WRITER.writeValueAsString(candidate));
        } catch (Exception ex) {
            return List.of(-10L);
        }
        summary.put("activeId", summaryId);
        this.ttls.put(keys.get(1), Duration.ofMillis(Long.parseLong(expires)
                + Long.parseLong(String.valueOf(args[10])) - now));
        meta.put("epoch", Long.toString(epoch + 1));
        meta.put("version", Long.toString(metaVersion + 1));
        return List.of(1L, expectedVersion + 1L, epoch + 1L, 0L);
    }

    private Long factSummaryPut(List<String> keys, Object[] args) {
        if (exists(keys.get(2))) {
            return -1L;
        }
        Map<String, String> meta = hash(keys.get(0));
        long now = Long.parseLong(String.valueOf(args[2]));
        String expires = meta.get("expiresAt");
        if (expires == null || now >= Long.parseLong(expires)) {
            return -2L;
        }
        long epoch = Long.parseLong(meta.get("epoch"));
        if (Long.parseLong(String.valueOf(args[4])) <= 0
                || Long.parseLong(String.valueOf(args[4])) != epoch) {
            return -4L;
        }
        Map<String, String> summary = hash(keys.get(1));
        long requested = Long.parseLong(String.valueOf(args[1]));
        String current = summary.get("coveredSeq");
        if (current != null && requested < Long.parseLong(current)) {
            return -3L;
        }
        summary.put("view", String.valueOf(args[0]));
        summary.put("coveredSeq", Long.toString(requested));
        this.ttls.put(keys.get(1), Duration.ofMillis(Long.parseLong(expires)
                + Long.parseLong(String.valueOf(args[3])) - now));
        meta.put("epoch", Long.toString(epoch + 1));
        meta.put("version", Long.toString(Long.parseLong(meta.getOrDefault("version", "0")) + 1));
        return epoch + 1;
    }

    private Long factSummaryAdvance(List<String> keys, Object[] args) {
        if (exists(keys.get(2))) {
            return -1L;
        }
        Map<String, String> meta = hash(keys.get(0));
        long now = Long.parseLong(String.valueOf(args[1]));
        String expires = meta.get("expiresAt");
        if (expires == null || now >= Long.parseLong(expires)) {
            return -2L;
        }
        long epoch = Long.parseLong(meta.get("epoch"));
        if (Long.parseLong(String.valueOf(args[3])) <= 0
                || Long.parseLong(String.valueOf(args[3])) != epoch) {
            return -4L;
        }
        Map<String, String> summary = hash(keys.get(1));
        if (!summary.containsKey("view")) {
            return -3L;
        }
        long next = Long.parseLong(String.valueOf(args[0]));
        long current = Long.parseLong(summary.getOrDefault("coveredSeq", "0"));
        if (next <= current) {
            return epoch;
        }
        summary.put("coveredSeq", Long.toString(next));
        this.ttls.put(keys.get(1), Duration.ofMillis(Long.parseLong(expires)
                + Long.parseLong(String.valueOf(args[2])) - now));
        meta.put("epoch", Long.toString(epoch + 1));
        meta.put("version", Long.toString(Long.parseLong(meta.getOrDefault("version", "0")) + 1));
        return epoch + 1;
    }

    private Long factFeedbackPut(List<String> keys, Object[] args) {
        if (exists(keys.get(2))) {
            return -1L;
        }
        Map<String, String> meta = hash(keys.get(0));
        long now = Long.parseLong(String.valueOf(args[5]));
        String expires = meta.get("expiresAt");
        if (expires == null || now >= Long.parseLong(expires)) {
            return -2L;
        }
        long epoch = Long.parseLong(meta.get("epoch"));
        if (Long.parseLong(String.valueOf(args[7])) <= 0
                || Long.parseLong(String.valueOf(args[7])) != epoch) {
            return -4L;
        }
        Map<String, String> feedback = hash(keys.get(1));
        String messageId = String.valueOf(args[0]);
        String existingRaw = feedback.get(messageId);
        if (existingRaw != null) {
            FeedbackFact existing = read(existingRaw, FeedbackFact.class);
            if (existing.rating() == Integer.parseInt(String.valueOf(args[2]))
                    && String.valueOf(args[3]).equals(StringUtilsDefault.of(existing.reasonCode()))) {
                this.ttls.put(keys.get(1), Duration.ofMillis(Long.parseLong(expires)
                        + Long.parseLong(String.valueOf(args[6])) - now));
                return epoch;
            }
            FeedbackFact updated = new FeedbackFact(existing.feedbackId(), messageId,
                    Integer.parseInt(String.valueOf(args[2])), String.valueOf(args[3]),
                    existing.createdAt());
            feedback.put(messageId, write(updated));
        } else {
            FeedbackFact created = new FeedbackFact(String.valueOf(args[1]), messageId,
                    Integer.parseInt(String.valueOf(args[2])), String.valueOf(args[3]),
                    java.time.Instant.ofEpochMilli(Long.parseLong(String.valueOf(args[4]))));
            feedback.put(messageId, write(created));
        }
        this.ttls.put(keys.get(1), Duration.ofMillis(Long.parseLong(expires)
                + Long.parseLong(String.valueOf(args[6])) - now));
        meta.put("epoch", Long.toString(epoch + 1));
        meta.put("version", Long.toString(Long.parseLong(meta.getOrDefault("version", "0")) + 1));
        return epoch + 1;
    }

    private Long factFeedbackRemove(List<String> keys, Object[] args) {
        if (exists(keys.get(2))) {
            return -1L;
        }
        Map<String, String> meta = hash(keys.get(0));
        long now = Long.parseLong(String.valueOf(args[1]));
        String expires = meta.get("expiresAt");
        if (expires == null || now >= Long.parseLong(expires)) {
            return -2L;
        }
        long epoch = Long.parseLong(meta.get("epoch"));
        if (Long.parseLong(String.valueOf(args[3])) <= 0
                || Long.parseLong(String.valueOf(args[3])) != epoch) {
            return -4L;
        }
        Map<String, String> feedback = hash(keys.get(1));
        boolean removed = feedback.remove(String.valueOf(args[0])) != null;
        if (exists(keys.get(1))) {
            this.ttls.put(keys.get(1), Duration.ofMillis(Long.parseLong(expires)
                    + Long.parseLong(String.valueOf(args[2])) - now));
        }
        if (!removed) {
            return epoch;
        }
        meta.put("epoch", Long.toString(epoch + 1));
        meta.put("version", Long.toString(Long.parseLong(meta.getOrDefault("version", "0")) + 1));
        return epoch + 1;
    }

    private Long factPendingPut(List<String> keys, Object[] args) {
        String expectedClaim = args.length > 7 ? String.valueOf(args[7]) : "-";
        if (!"-".equals(expectedClaim) && !expectedClaim.equals(this.strings.get(keys.get(3)))) {
            return -13L;
        }
        if (exists(keys.get(2))) {
            return -1L;
        }
        Map<String, String> meta = hash(keys.get(0));
        long now = Long.parseLong(String.valueOf(args[3]));
        String expires = meta.get("expiresAt");
        if (expires == null || now >= Long.parseLong(expires)) {
            return -2L;
        }
        if (!"PENDING".equals(String.valueOf(args[2]))) {
            return -3L;
        }
        long epoch = Long.parseLong(meta.get("epoch"));
        if (Long.parseLong(String.valueOf(args[5])) <= 0
                || Long.parseLong(String.valueOf(args[5])) != epoch) {
            return -4L;
        }
        if (hash(keys.get(1)).containsKey(String.valueOf(args[0]))) {
            return epoch;
        }
        hash(keys.get(1)).put(String.valueOf(args[0]), String.valueOf(args[1]));
        if (args.length > 6 && !String.valueOf(args[6]).isEmpty()) {
            meta.put("pendingTool:" + args[6], String.valueOf(args[0]));
        }
        this.ttls.put(keys.get(1), Duration.ofMillis(Long.parseLong(expires)
                + Long.parseLong(String.valueOf(args[4])) - now));
        meta.put("epoch", Long.toString(epoch + 1));
        meta.put("version", Long.toString(Long.parseLong(meta.getOrDefault("version", "0")) + 1));
        return epoch + 1;
    }

    private Long factPendingClose(List<String> keys, Object[] args) {
        String expectedClaim = args.length > 6 ? String.valueOf(args[6]) : "-";
        if (!"-".equals(expectedClaim) && !expectedClaim.equals(this.strings.get(keys.get(3)))) {
            return -13L;
        }
        if (exists(keys.get(2))) {
            return -1L;
        }
        Map<String, String> meta = hash(keys.get(0));
        long now = Long.parseLong(String.valueOf(args[3]));
        String expires = meta.get("expiresAt");
        if (expires == null || now >= Long.parseLong(expires)) {
            return -2L;
        }
        long epoch = Long.parseLong(meta.get("epoch"));
        if (Long.parseLong(String.valueOf(args[5])) <= 0
                || Long.parseLong(String.valueOf(args[5])) != epoch) {
            return -4L;
        }
        Map<String, String> pending = hash(keys.get(1));
        synchronized (pending) {
            String raw = pending.get(String.valueOf(args[0]));
            if (raw == null) {
                return -3L;
            }
            PendingCardFact card = read(raw, PendingCardFact.class);
            if (card.status() != PendingStatus.PENDING) {
                return epoch;
            }
            PendingCardFact closed = card.withStatus(PendingStatus.valueOf(String.valueOf(args[1])),
                    String.valueOf(args[2]));
            pending.put(String.valueOf(args[0]), write(closed));
            if (closed.toolCallId() != null && !closed.toolCallId().isEmpty()) {
                meta.remove("pendingTool:" + closed.toolCallId());
            }
            this.ttls.put(keys.get(1), Duration.ofMillis(Long.parseLong(expires)
                    + Long.parseLong(String.valueOf(args[4])) - now));
            meta.put("epoch", Long.toString(epoch + 1));
            meta.put("version", Long.toString(Long.parseLong(meta.getOrDefault("version", "0")) + 1));
            return epoch + 1;
        }
    }

    /**
     * 版本化卡关闭：与产品脚本同语义（owner/epoch/卡版本/PENDING/精确重放）。
     */
    private Long factPendingCloseVersioned(List<String> keys, Object[] args) {
        String expectedClaim = args.length > 7 ? String.valueOf(args[7]) : "-";
        if (!"-".equals(expectedClaim) && !expectedClaim.equals(this.strings.get(keys.get(3)))) {
            return -13L;
        }
        if (exists(keys.get(2))) {
            return -1L;
        }
        Map<String, String> meta = hash(keys.get(0));
        long now = Long.parseLong(String.valueOf(args[3]));
        String expires = meta.get("expiresAt");
        if (expires == null || now >= Long.parseLong(expires)) {
            return -2L;
        }
        long epoch = Long.parseLong(meta.get("epoch"));
        long expectedEpoch = Long.parseLong(String.valueOf(args[5]));
        Map<String, String> pending = hash(keys.get(1));
        synchronized (pending) {
            String cardId = String.valueOf(args[0]);
            String raw = pending.get(cardId);
            if (raw == null) {
                return -3L;
            }
            PendingCardFact card = read(raw, PendingCardFact.class);
            int expectedVersion = Integer.parseInt(String.valueOf(args[6]));
            if (card.status() != PendingStatus.PENDING) {
                boolean exactReplay = card.status().name().equals(String.valueOf(args[1]))
                        && card.version() == expectedVersion;
                if (!exactReplay) {
                    return -6L;
                }
                String closedEpoch = meta.get("cardClosedEpoch:" + cardId);
                return closedEpoch == null ? epoch : Long.parseLong(closedEpoch);
            }
            if (expectedEpoch <= 0 || expectedEpoch != epoch) {
                return -4L;
            }
            if (card.version() != expectedVersion) {
                return -5L;
            }
            PendingCardFact closed = card.withStatus(PendingStatus.valueOf(String.valueOf(args[1])),
                    String.valueOf(args[2]));
            pending.put(cardId, write(closed));
            if (closed.toolCallId() != null && !closed.toolCallId().isEmpty()) {
                meta.remove("pendingTool:" + closed.toolCallId());
            }
            meta.put("cardClosedEpoch:" + cardId, Long.toString(epoch + 1));
            this.ttls.put(keys.get(1), Duration.ofMillis(Long.parseLong(expires)
                    + Long.parseLong(String.valueOf(args[4])) - now));
            meta.put("epoch", Long.toString(epoch + 1));
            meta.put("version", Long.toString(Long.parseLong(meta.getOrDefault("version", "0")) + 1));
            return epoch + 1;
        }
    }

    private Long factGuardAcquire(List<String> keys, Object[] args) {
        String fence = String.valueOf(args[0]);
        String tenant = String.valueOf(args[1]);
        String existing = this.strings.get(keys.get(0));
        if (existing != null) {
            String[] parts = existing.split(":");
            if (parts.length != 3 || !parts[1].matches("\\d+") || !parts[2].matches("\\d+")) {
                return -2L;
            }
            if ("PURGED".equals(parts[0])) {
                return fence.equals(parts[1]) && tenant.equals(parts[2]) ? 0L : -2L;
            }
            if ("PURGING".equals(parts[0])) {
                return fence.equals(parts[1]) && tenant.equals(parts[2]) ? 1L : -1L;
            }
            return -2L;
        }
        this.strings.put(keys.get(0), "PURGING:" + fence + ":" + tenant);
        this.ttls.put(keys.get(0), Duration.ofMillis(Long.parseLong(String.valueOf(args[2]))));
        return 1L;
    }

    private Long factGuardFinish(List<String> keys, Object[] args) {
        String fence = String.valueOf(args[0]);
        String tenant = String.valueOf(args[1]);
        String expected = "PURGING:" + fence + ":" + tenant;
        if (!expected.equals(this.strings.get(keys.get(0)))) {
            return 0L;
        }
        Duration ttl = this.ttls.get(keys.get(0));
        if (ttl == null || ttl.toMillis() <= 0L) {
            return 0L;
        }
        this.strings.put(keys.get(0), "PURGED:" + fence + ":" + tenant);
        this.ttls.put(keys.get(0), ttl);
        return 1L;
    }

    private <T> T read(String raw, Class<T> type) {
        try {
            return ProtocolJson.READER.forType(type).readValue(raw);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private String write(Object value) {
        try {
            return ProtocolJson.WRITER.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    private static final class StringUtilsDefault {
        private StringUtilsDefault() {
        }

        static String of(String value) {
            return value == null ? "" : value;
        }
    }
}
