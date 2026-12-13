package com.example.configmgr.ai.fact;

/**
 * 事实存储的统一失败类型。未知会话与他人会话使用同一 NOT_FOUND，避免存在性泄露。
 */
public class FactAccessException extends RuntimeException {

    public enum Reason {
        NOT_FOUND,
        EXPIRED,
        PURGING,
        CONFLICT,
        STALE_EPOCH,
        SCHEMA_UNSUPPORTED,
        UNAUTHORIZED,
        VERSION_MISMATCH,
        STALE_CARD
    }

    private final Reason reason;

    public FactAccessException(Reason reason, String message) {
        super(message);
        this.reason = reason;
    }

    public Reason reason() {
        return this.reason;
    }

    public static FactAccessException notFound() {
        return new FactAccessException(Reason.NOT_FOUND, "conversation or card not found");
    }

    public static FactAccessException expired() {
        return new FactAccessException(Reason.EXPIRED, "conversation expired");
    }

    public static FactAccessException purging() {
        return new FactAccessException(Reason.PURGING, "conversation is purging");
    }

    public static FactAccessException conflict(String detail) {
        return new FactAccessException(Reason.CONFLICT, detail);
    }

    public static FactAccessException staleEpoch() {
        return new FactAccessException(Reason.STALE_EPOCH, "stale epoch");
    }

    public static FactAccessException unauthorized() {
        return new FactAccessException(Reason.UNAUTHORIZED, "system purge identity required");
    }

    public static FactAccessException schemaUnsupported(int version) {
        return new FactAccessException(Reason.SCHEMA_UNSUPPORTED,
                "unsupported schemaVersion: " + version);
    }

    /**
     * 卡版本与命令携带的 expectedVersion 不一致：现场已变化，不写卡。
     */
    public static FactAccessException versionMismatch(int expectedVersion) {
        return new FactAccessException(Reason.VERSION_MISMATCH,
                "card version mismatch: expected " + expectedVersion);
    }

    /**
     * 陈旧卡：卡不存在、已非 PENDING，或与命令指定的 run 不一致。
     */
    public static FactAccessException staleCard(String cardId) {
        return new FactAccessException(Reason.STALE_CARD, "card is stale or not actionable: " + cardId);
    }
}
