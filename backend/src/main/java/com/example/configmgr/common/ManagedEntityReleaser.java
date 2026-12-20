package com.example.configmgr.common;

import jakarta.persistence.EntityManager;
import jakarta.persistence.PersistenceContext;
import org.apache.commons.collections4.CollectionUtils;
import org.springframework.stereotype.Component;

import java.util.Collection;

/**
 * 长事务内有界释放已处理实体的受管状态：只 detach 指定实体，绝不 clear 整个 PersistenceContext。
 */
@Component
public class ManagedEntityReleaser {

    @PersistenceContext
    private EntityManager entityManager;

    public void flush() {
        this.entityManager.flush();
    }

    public void detach(Object entity) {
        if (entity != null) {
            detachOne(entity);
        }
    }

    public void detachAll(Collection<?> entities) {
        if (CollectionUtils.isEmpty(entities)) {
            return;
        }
        for (Object entity : entities) {
            if (entity != null) {
                detachOne(entity);
            }
        }
    }

    private void detachOne(Object entity) {
        if (this.entityManager.contains(entity)) {
            this.entityManager.detach(entity);
        }
    }
}
