package com.example.configmgr.ai.gate;

import com.example.configmgr.ai.gate.CreateTaskReferenceResolver.DiscardedCondition;
import com.example.configmgr.ai.gate.CreateTaskReferenceResolver.Kind;
import com.example.configmgr.ai.gate.CreateTaskReferenceResolver.Reason;
import com.example.configmgr.ai.gate.CreateTaskReferenceResolver.Resolution;
import com.example.configmgr.ai.gate.CreateTaskReferenceResolver.ResolutionAudit;
import com.example.configmgr.ai.gate.CreateTaskReferenceResolver.Status;
import com.example.configmgr.ai.gate.CreateTaskReferenceResolver.UnresolvedReference;
import com.example.configmgr.ai.run.CreateTaskDraftStore;
import com.example.configmgr.ai.tenant.TenantUserDirectory.TenantView;
import com.example.configmgr.ai.tenant.TenantUserDirectory.UserView;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Constructor;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P01-G1 C04：五个 record 的列表组件统一走
 * {@code List.copyOf(CollectionUtils.emptyIfNull(x))} 后的不变性口径。
 *
 * <p>每个 record 都必须直接构造断言：null → 不可变空表、源列表隔离、返回表不可修改、非空顺序不变。
 */
class CreateTaskRecordNullnessTest {

    @Test
    void recordListComponentsNormalizeNullToImmutableEmptyAndIsolateSources() throws Exception {
        List<DiscardedCondition> discardedSource = new ArrayList<>(
                List.of(new DiscardedCondition(1, "FIELD", "blank", "x")));
        List<ResolutionAudit> auditSource = new ArrayList<>(
                List.of(new ResolutionAudit(1, "FIELD", "blank", "ref", "DEF", "cond", true)));
        Resolution resolution = new Resolution(Status.RESOLVED, "{}", null, null, discardedSource, auditSource);
        assertThat(resolution.discardedConditions()).hasSize(1);
        assertThat(resolution.resolutionAudits()).hasSize(1);
        discardedSource.clear();
        auditSource.clear();
        assertThat(resolution.discardedConditions()).as("源列表后改不影响 record").hasSize(1);
        assertThat(resolution.resolutionAudits()).as("源列表后改不影响 record").hasSize(1);
        assertThatThrownBy(() -> resolution.discardedConditions().add(new DiscardedCondition(2, "k", "r", "c")))
                .isInstanceOf(UnsupportedOperationException.class);
        Resolution emptyResolution = new Resolution(Status.FAILED, "{}", "CODE", null, null, null);
        assertThat(emptyResolution.discardedConditions()).isEmpty();
        assertThat(emptyResolution.resolutionAudits()).isEmpty();
        assertThatThrownBy(() -> emptyResolution.resolutionAudits().add(
                new ResolutionAudit(0, "k", "r", "ref", "def", "cond", false)))
                .isInstanceOf(UnsupportedOperationException.class);

        List<String> optionsSource = new ArrayList<>(List.of("A", "B"));
        List<String> resolvedSource = new ArrayList<>(List.of("A"));
        UnresolvedReference unresolved = new UnresolvedReference(Kind.FIELD, 0, 1, "ref", optionsSource,
                Reason.NOT_FOUND, false, resolvedSource);
        assertThat(unresolved.options()).containsExactly("A", "B");
        assertThat(unresolved.resolvedValues()).containsExactly("A");
        optionsSource.clear();
        resolvedSource.clear();
        assertThat(unresolved.options()).as("源列表后改不影响 record").containsExactly("A", "B");
        assertThat(unresolved.resolvedValues()).as("源列表后改不影响 record").containsExactly("A");
        assertThatThrownBy(() -> unresolved.options().add("C")).isInstanceOf(UnsupportedOperationException.class);
        UnresolvedReference emptyUnresolved = new UnresolvedReference(Kind.DEFINITION, 0, 0, "ref", null,
                Reason.BLANK, true, null);
        assertThat(emptyUnresolved.options()).isEmpty();
        assertThat(emptyUnresolved.resolvedValues()).isEmpty();

        List<String> defCodesSource = new ArrayList<>(List.of("CURRENCY", "DOC_TYPE"));
        CreateTaskDraftStore.Draft draft = new CreateTaskDraftStore.Draft(defCodesSource, 9L);
        assertThat(draft.defCodes()).containsExactly("CURRENCY", "DOC_TYPE");
        defCodesSource.clear();
        assertThat(draft.defCodes()).as("源列表后改不影响 record").containsExactly("CURRENCY", "DOC_TYPE");
        assertThatThrownBy(() -> draft.defCodes().add("ROLE")).isInstanceOf(UnsupportedOperationException.class);
        assertThat(new CreateTaskDraftStore.Draft(null, 0L).defCodes()).isEmpty();

        List<UserView> usersSource = new ArrayList<>(List.of(new UserView(101L, "用户101")));
        TenantView tenant = new TenantView(1L, "租户一", usersSource);
        assertThat(tenant.users()).containsExactly(new UserView(101L, "用户101"));
        usersSource.clear();
        assertThat(tenant.users()).as("源列表后改不影响 record").hasSize(1);
        assertThatThrownBy(() -> tenant.users().add(new UserView(102L, "用户102")))
                .isInstanceOf(UnsupportedOperationException.class);
        assertThat(new TenantView(2L, "租户二", null).users()).isEmpty();

        Class<?> settledType = Class.forName("com.example.configmgr.ai.gate.SpToolCallingManager$SettledBatchRead");
        Constructor<?> settledConstructor = settledType.getDeclaredConstructor(boolean.class, List.class);
        settledConstructor.setAccessible(true);
        Object emptySettled = settledConstructor.newInstance(false, null);
        assertThat((List<?>) settledType.getMethod("entries").invoke(emptySettled)).isEmpty();
        List<Object> entriesSource = new ArrayList<>(List.of("first", "second"));
        Constructor<?> listConstructor = settledType.getDeclaredConstructor(boolean.class, List.class);
        listConstructor.setAccessible(true);
        Object twoSettled = listConstructor.newInstance(true, entriesSource);
        entriesSource.clear();
        @SuppressWarnings("unchecked")
        List<Object> settledEntries = (List<Object>) settledType.getMethod("entries").invoke(twoSettled);
        assertThat(settledEntries).as("非空顺序不变且源列表隔离").containsExactly("first", "second");
        assertThatThrownBy(() -> settledEntries.add("third")).isInstanceOf(UnsupportedOperationException.class);
    }

}
