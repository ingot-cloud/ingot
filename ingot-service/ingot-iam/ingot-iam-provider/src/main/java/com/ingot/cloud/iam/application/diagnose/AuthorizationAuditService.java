package com.ingot.cloud.iam.application.diagnose;

import com.ingot.framework.audit.AuditUnavailable;
import com.ingot.cloud.iam.domain.authorization.AuthorizationView;

import java.math.BigInteger;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ingot.cloud.iam.application.authorization.evaluation.AuthorizationEvaluator;
import com.ingot.cloud.iam.domain.identity.ActiveIdentity;
import com.ingot.cloud.iam.infrastructure.persistence.entity.IamAuthorizationAuditEntity;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamAuthorizationAuditMapper;
import com.ingot.cloud.iam.application.authorization.IamAccess;
import com.ingot.cloud.iam.domain.audit.AuthorizationAuditValues;
import com.ingot.cloud.iam.application.shared.ResourceDetailFactory;
import com.ingot.cloud.iam.domain.shared.IamIds;
import com.ingot.cloud.file.api.FileManagement;
import com.ingot.framework.audit.AuditClient;
import com.ingot.framework.audit.AuditDocument;
import com.ingot.framework.audit.AuditMode;
import com.ingot.framework.audit.AuditSearch;
import com.ingot.framework.audit.AuditQuery;
import com.ingot.cloud.iam.domain.audit.AuditChangeType;
import com.ingot.framework.commons.error.BizException;
import com.ingot.cloud.iam.application.audit.model.AuditActor;
import com.ingot.framework.audit.IamAuditPolicies;
import com.ingot.cloud.iam.application.audit.model.AuditCursorPage;
import com.ingot.cloud.iam.application.audit.model.AuditEntry;
import com.ingot.cloud.iam.application.audit.model.AuditReference;
import com.ingot.cloud.iam.domain.audit.AuditReferenceState;
import com.ingot.cloud.iam.domain.audit.AuditReferenceType;
import com.ingot.cloud.iam.application.audit.model.AuditTarget;
import com.ingot.framework.commons.model.iam.AuthorizationContext;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.iam.IamAction;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.cloud.iam.application.catalog.model.ResourceDetail;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * <p>按 {@code occurred_at DESC, id DESC} 键集游标列出当前域脱敏审计，不计算总数，并附带页级对象名称。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor(onConstructor_ = @org.springframework.beans.factory.annotation.Autowired)
public class AuthorizationAuditService {
    /** 默认每页条数。 */
    public static final int DEFAULT_LIMIT = AuditQuery.DEFAULT_LIMIT;
    /** 最大每页条数。 */
    public static final int MAX_LIMIT = AuditQuery.MAX_LIMIT;
    private final IamAccess access;
    private final AuthorizationEvaluator evaluator;
    private final IamAuthorizationAuditMapper audits;
    private final AuditReferenceResolver resolver;
    private final IamAuditPolicies retention;
    private final AuditClient client;

    /** 沿用本地存储适配器。 */
    public AuthorizationAuditService(IamAccess access, AuthorizationEvaluator evaluator,
            IamAuthorizationAuditMapper audits, AuditReferenceResolver resolver, IamAuditPolicies retention) {
        this(access, evaluator, audits, resolver, retention, AuditClient.local());
    }

    /** 仅核验入口权限，无需读取日志或调用审计中心。 */
    public AuditMode capability(AuthorizationDomain domain) {
        requireReader(domain);
        return client.mode();
    }

    /** 当前实例在查询时使用的存储模式。 */
    public AuditMode mode() {
        return client.mode();
    }

    /**
     * 为已通过文件审计授权的页面批量解析平台成员。文件所属组织不改变操作者所在域。
     *
     * @param ids 当前页成员编号
     * @return 按引用键索引的可披露名称和状态
     */
    public Map<String, AuditReference> fileActors(List<String> ids) {
        var actor = access.requireCurrent();
        if (actor.context().domain() != AuthorizationDomain.PLATFORM || actor.context().tenantId() != null) {
            throw new BizException(IamReasonCode.ACTION_DENIED);
        }
        var view = evaluator.evaluate(actor.context());
        if (!view.actionCodes().contains(FileManagement.code(FileManagement.AUDIT, "read"))) {
            throw new BizException(IamReasonCode.ACTION_DENIED);
        }
        if (ids.isEmpty() || ids.size() > MAX_LIMIT || ids.stream().anyMatch(id -> !id.matches("[1-9][0-9]{0,19}"))) {
            throw new BizException(IamReasonCode.INVALID_ARGUMENT);
        }
        return resolver.members(actor, view, ids);
    }

    private ActiveIdentity requireReader(AuthorizationDomain domain) {
        return access.require(domain, domain == AuthorizationDomain.PLATFORM
                ? IamAction.PLATFORM_AUDIT_READ : IamAction.TENANT_AUDIT_READ);
    }

    /**
     * 在可信域与租户边界内按筛选条件和游标取一页审计；筛选、游标与排序在同一条 SQL 中生效。
     *
     * @param domain 接口管理域
     * @param limit 每页条数，1–{@value #MAX_LIMIT}
     * @param cursor 上一页的 {@code nextCursor}，空表示第一页
     * @param query 已校验的筛选条件
     * @return 游标页
     */
    public AuditCursorPage list(AuthorizationDomain domain, int limit, String cursor, AuthorizationAuditQuery query) {
        ActiveIdentity actor = requireReader(domain);
        if (client.mode() == AuditMode.OFF) return new AuditCursorPage(List.of(), null, false, Map.of(), null);
        if (limit < 1 || limit > MAX_LIMIT) {
            throw new BizException(IamReasonCode.INVALID_ARGUMENT);
        }
        AuditCursor after = AuditCursor.decode(cursor);
        LambdaQueryWrapper<IamAuthorizationAuditEntity> wrapper = condition(domain, actor, query);
        if (after != null) {
            wrapper.and(position -> position.lt(IamAuthorizationAuditEntity::getOccurredAt, after.occurredAt())
                    .or(tie -> tie.eq(IamAuthorizationAuditEntity::getOccurredAt, after.occurredAt())
                            .lt(IamAuthorizationAuditEntity::getId, after.id())));
        }
        wrapper.orderByDesc(IamAuthorizationAuditEntity::getOccurredAt, IamAuthorizationAuditEntity::getId);
        AuditQuery<IamAuthorizationAuditEntity> records = size -> client.mode() == AuditMode.CENTRAL
                ? central(domain, actor, query, after, size)
                : audits.selectPage(new Page<>(1, size, false), wrapper).getRecords();
        var page = records.page(limit, row -> new AuditCursor(row.getOccurredAt(), row.getId()).encode());
        List<AuditEntry> entries = page.items().stream().map(AuthorizationAuditService::entry).toList();
        AuthorizationView view = evaluator.evaluate(actor.context());
        Map<String, AuditReference> references = resolver.resolve(actor, view, entries);
        List<ResourceDetail<AuditEntry>> items = entries.stream()
                .map(entry -> ResourceDetailFactory.of(withActorName(entry, references), entry.id()))
                .toList();
        return new AuditCursorPage(items, page.nextCursor(), page.hasMore(), references,
                domain == AuthorizationDomain.PLATFORM ? retention.platform() : retention.tenant());
    }

    private List<IamAuthorizationAuditEntity> central(AuthorizationDomain domain, ActiveIdentity actor,
            AuthorizationAuditQuery query, AuditCursor after, int size) {
        String tenant = domain == AuthorizationDomain.PLATFORM ? null : actor.context().tenantId();
        var search = new AuditSearch(domain.name(), tenant, query.actorMemberId(), query.targetType(), query.targetId(),
                query.changeType() == null ? null : query.changeType().getValue(), null,
                query.from() == null ? null : AuditDocument.timestamp(query.from()),
                query.until() == null ? null : AuditDocument.timestamp(query.until()),
                after == null ? null : AuditDocument.timestamp(after.occurredAt().toInstant(ZoneOffset.UTC)),
                after == null ? null : after.id().toString(), size, null);
        return client.search(search).stream().map(event -> {
            if (!domain.name().equals(event.domain()) || !java.util.Objects.equals(tenant, event.tenant())) {
                throw new AuditUnavailable();
            }
            var row = new IamAuthorizationAuditEntity();
            var detail = event.detail();
            row.setId(new BigInteger(event.id()));
            row.setDomain(domain);
            row.setTenantId(tenant == null ? null : new BigInteger(tenant));
            row.setActorAccountId(new BigInteger(detail.get("account")));
            row.setActorMemberId(new BigInteger(event.actor()));
            row.setTargetType(event.targetType());
            row.setTargetId(event.targetId());
            row.setChangeType(AuditChangeType.getEnum(event.action()));
            row.setSafeBefore(detail.get("before"));
            row.setSafeAfter(detail.get("after"));
            row.setRevisions(detail.get("revisions"));
            if (detail.containsKey("assignment")) row.setAssignmentId(new BigInteger(detail.get("assignment")));
            if (detail.containsKey("delegation")) row.setDelegationId(new BigInteger(detail.get("delegation")));
            row.setOccurredAt(LocalDateTime.ofInstant(event.occurredAt(), ZoneOffset.UTC));
            row.setTraceId(event.trace());
            return row;
        }).toList();
    }

    private static LambdaQueryWrapper<IamAuthorizationAuditEntity> condition(AuthorizationDomain domain,
                                                                            ActiveIdentity actor,
                                                                            AuthorizationAuditQuery query) {
        var wrapper = Wrappers.<IamAuthorizationAuditEntity>lambdaQuery()
                .select(IamAuthorizationAuditEntity::getId, IamAuthorizationAuditEntity::getActorAccountId,
                        IamAuthorizationAuditEntity::getActorMemberId, IamAuthorizationAuditEntity::getDomain,
                        IamAuthorizationAuditEntity::getTenantId, IamAuthorizationAuditEntity::getTargetType,
                        IamAuthorizationAuditEntity::getTargetId, IamAuthorizationAuditEntity::getChangeType,
                        IamAuthorizationAuditEntity::getSafeBefore, IamAuthorizationAuditEntity::getSafeAfter,
                        IamAuthorizationAuditEntity::getRevisions, IamAuthorizationAuditEntity::getDelegationId,
                        IamAuthorizationAuditEntity::getAssignmentId, IamAuthorizationAuditEntity::getTraceId,
                        IamAuthorizationAuditEntity::getOccurredAt)
                .eq(IamAuthorizationAuditEntity::getDomain, domain);
        if (domain == AuthorizationDomain.PLATFORM) {
            wrapper.isNull(IamAuthorizationAuditEntity::getTenantId);
        } else {
            wrapper.eq(IamAuthorizationAuditEntity::getTenantId,
                    BigInteger.valueOf(IamIds.require(actor.context().tenantId())));
        }
        if (query.actorMemberId() != null) {
            wrapper.eq(IamAuthorizationAuditEntity::getActorMemberId,
                    BigInteger.valueOf(IamIds.require(query.actorMemberId())));
        }
        if (query.targetType() != null) {
            wrapper.eq(IamAuthorizationAuditEntity::getTargetType, query.targetType());
        }
        if (query.targetId() != null) {
            wrapper.eq(IamAuthorizationAuditEntity::getTargetId, query.targetId());
        }
        if (query.changeType() != null) {
            wrapper.eq(IamAuthorizationAuditEntity::getChangeType, query.changeType());
        }
        if (query.from() != null) {
            wrapper.ge(IamAuthorizationAuditEntity::getOccurredAt, LocalDateTime.ofInstant(query.from(), ZoneOffset.UTC));
        }
        if (query.until() != null) {
            wrapper.lt(IamAuthorizationAuditEntity::getOccurredAt, LocalDateTime.ofInstant(query.until(), ZoneOffset.UTC));
        }
        return wrapper;
    }

    private static AuditEntry entry(IamAuthorizationAuditEntity row) {
        String id = row.getId().toString();
        String tenantId = row.getTenantId() == null ? null : row.getTenantId().toString();
        return new AuditEntry(id,
                new AuditActor(row.getActorAccountId().toString(), row.getActorMemberId().toString(), null),
                new AuthorizationContext(row.getDomain(), tenantId, row.getActorAccountId().toString(),
                        row.getActorMemberId().toString()),
                new AuditTarget(row.getTargetType(), row.getTargetId()),
                row.getChangeType(),
                AuthorizationAuditValues.readFields(id, AuthorizationAuditValues.BEFORE_COLUMN, row.getSafeBefore()),
                AuthorizationAuditValues.readFields(id, AuthorizationAuditValues.AFTER_COLUMN, row.getSafeAfter()),
                AuthorizationAuditValues.readRevisions(id, row.getRevisions()),
                text(row.getDelegationId()), text(row.getAssignmentId()),
                row.getOccurredAt().toInstant(ZoneOffset.UTC), row.getTraceId());
    }

    private static AuditEntry withActorName(AuditEntry entry, Map<String, AuditReference> references) {
        AuditReference actor = references.get(AuditReferenceType.MEMBER.key(entry.actor().memberId()));
        if (actor == null || actor.state() != AuditReferenceState.VISIBLE) {
            return entry;
        }
        return new AuditEntry(entry.id(), new AuditActor(entry.actor().accountId(), entry.actor().memberId(),
                actor.name()), entry.context(), entry.target(), entry.changeType(), entry.before(), entry.after(),
                entry.revisions(), entry.delegationId(), entry.assignmentId(), entry.timestamp(), entry.traceId());
    }

    private static String text(BigInteger value) {
        return value == null ? null : value.toString();
    }
}
