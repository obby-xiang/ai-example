-- R2：反馈改为每会话 Redis HASH（ai:fb:<tenant>:<user>:<sessionId>），不再落库。
-- 未上线、不做旧数据兼容：正常启动前进执行本迁移，删除既有表（如存在）。
DROP TABLE IF EXISTS ai_feedback;
