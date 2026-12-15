package com.example.configmgr.perf.production;

/**
 * 压测场景的租户固定测试适配器：所有场景使用租户 1 的隔离键，不提供无租户全局键。
 */
final class KbCache extends com.example.configmgr.ai.kb.KbCache {

    private static final long TENANT_ID = 1L;

    static final String DOC_IDS_KEY = com.example.configmgr.ai.kb.KbCache.docsKey(TENANT_ID);

    static final String MANIFEST_KEY = com.example.configmgr.ai.kb.KbCache.manifestKey(TENANT_ID);

    static final String GENERATION_KEY = com.example.configmgr.ai.kb.KbCache.generationKey(TENANT_ID);

    static final String LOCK_KEY = com.example.configmgr.ai.kb.KbCache.lockKey(TENANT_ID);

    KbCache(com.example.configmgr.ai.kb.KbCacheStore store) {
        super(store, TENANT_ID);
    }

    static String docKey(String docId) {
        return com.example.configmgr.ai.kb.KbCache.docKey(TENANT_ID, docId);
    }
}
