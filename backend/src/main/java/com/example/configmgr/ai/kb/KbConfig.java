package com.example.configmgr.ai.kb;

import com.example.configmgr.ai.config.AiProperties;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.nio.file.Path;

/**
 * 知识源装配：按租户创建独立的 local/http 知识源，并在其外套一层租户隔离的 Redis cache-aside。
 */
@Slf4j
@Configuration
public class KbConfig {

    @Bean
    public KbService.KbSourceProvider kbSourceProvider(AiProperties properties,
                                                       ObjectProvider<StringRedisTemplate> redisProvider) {
        AiProperties.Kb kb = properties.getKb();
        boolean http = "http".equalsIgnoreCase(kb.getSource());
        StringRedisTemplate redis = redisProvider.getIfAvailable();
        boolean cacheEnabled = kb.getCache().isEnabled() && redis != null;
        if (kb.getCache().isEnabled() && redis == null) {
            log.info("KB cache layer not wired (no StringRedisTemplate in context); using per-tenant source directly");
        } else if (cacheEnabled) {
            log.info("KB cache layer wired: source={} lock-ttl={} version-poll={}", kb.getSource(),
                    kb.getCache().getLockTtl(), kb.getCache().getVersionPollInterval());
        }
        return tenantId -> {
            KbSource base;
            if (http) {
                AiProperties.Kb.Http httpConfig = kb.getHttp();
                base = new HttpKbSource(httpConfig.getBaseUrl(), httpConfig.getConnectTimeout(),
                        httpConfig.getReadTimeout(), httpConfig.getAuthEnv());
            } else {
                Path tenantDir = Path.of(kb.getDir()).resolve("tenant-" + tenantId);
                base = new LocalDirKbSource(tenantDir);
            }
            if (!cacheEnabled) {
                return base;
            }
            KbCache cache = new KbCache(new RedisKbCacheStore(redis), tenantId);
            return new CachedKbSource(base, cache, kb);
        };
    }
}
