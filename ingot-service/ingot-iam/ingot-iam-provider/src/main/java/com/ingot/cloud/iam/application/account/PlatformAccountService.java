package com.ingot.cloud.iam.application.account;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ingot.cloud.iam.application.authorization.evaluation.ObjectCapabilities;
import com.ingot.cloud.iam.domain.authorization.ObjectScope;
import com.ingot.cloud.iam.application.authorization.evaluation.ResourceScopeAccessService;
import com.ingot.cloud.iam.application.authorization.extension.BuiltinResourceProviders;
import com.ingot.cloud.iam.application.authorization.extension.RoleFieldPermissionService;
import com.ingot.framework.authorization.FieldPolicyProcessor;
import com.ingot.framework.commons.model.iam.FieldAccess;
import com.ingot.framework.commons.model.iam.FieldVisibility;
import com.ingot.cloud.iam.domain.policy.MemberFieldKey;
import com.ingot.framework.commons.model.iam.extension.ScopeTarget;
import com.ingot.cloud.iam.domain.identity.ActiveIdentity;
import com.ingot.cloud.iam.infrastructure.persistence.AccountCredentialRepository;
import com.ingot.cloud.iam.infrastructure.persistence.AccountQueryRepository;
import com.ingot.cloud.iam.infrastructure.persistence.AccountWriteRepository;
import com.ingot.cloud.iam.infrastructure.persistence.MemberRepository;
import com.ingot.cloud.iam.infrastructure.persistence.entity.IamAccountEntity;
import com.ingot.cloud.iam.application.authorization.IamAccess;
import com.ingot.cloud.iam.application.audit.AuthorizationAuditWriter;
import com.ingot.cloud.iam.application.shared.ResourceDetailFactory;
import com.ingot.cloud.iam.domain.shared.IamIds;
import com.ingot.cloud.iam.application.shared.IamPages;
import com.ingot.framework.commons.error.BizException;
import com.ingot.cloud.iam.application.account.model.AccountCreateInput;
import com.ingot.cloud.iam.application.account.model.AccountLockInput;
import com.ingot.cloud.iam.application.account.model.AccountLookupInput;
import com.ingot.cloud.iam.domain.account.AccountLookupPurpose;
import com.ingot.cloud.iam.application.account.model.AccountRecord;
import com.ingot.cloud.iam.application.account.model.AccountSecret;
import com.ingot.cloud.iam.application.account.model.AccountUpdateInput;
import com.ingot.cloud.iam.domain.audit.AuditChangeType;
import com.ingot.cloud.iam.domain.audit.AuditField;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.cloud.iam.application.shared.model.CreatedResource;
import com.ingot.framework.commons.model.iam.IamAction;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import com.ingot.framework.commons.model.iam.PageResponse;
import com.ingot.cloud.iam.application.catalog.model.ResourceDetail;
import com.ingot.cloud.iam.domain.shared.VersionInput;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.security.account.domain.model.enums.EventSource;
import com.ingot.framework.security.account.domain.model.enums.LockReason;
import com.ingot.framework.security.account.domain.port.inbound.ChangePasswordUseCase;
import com.ingot.framework.security.account.domain.port.inbound.LockAccountUseCase;
import com.ingot.framework.security.account.domain.port.inbound.ManageAccountStatusUseCase;
import com.ingot.framework.security.account.domain.port.inbound.RegisterUserUseCase;
import com.ingot.framework.security.account.domain.port.inbound.UnlockAccountUseCase;
import com.ingot.framework.security.credential.service.InitialPasswordService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * <p>提供平台全局账号查询与安全命令，复用框架注册/锁定/改密用例，不返回组织关系。</p>
 *
 * @author jy
 * @since 1.0.0
 */
@Service
public class PlatformAccountService {
    private static final String ACCOUNT_NOT_FOUND = "账号不存在";
    private static final String MEMBERSHIP_EXISTS = "该账号已是平台成员";
    private static final FieldAccess HIDDEN_FIELD = new FieldAccess(FieldVisibility.HIDDEN, false);
    private final com.ingot.framework.security.account.domain.port.outbound.AccountMutationPort mutations;
    private final IamAccess access;
    private final ResourceScopeAccessService scopes;
    private final ObjectCapabilities capabilities;
    private final AccountQueryRepository accounts;
    private final AccountWriteRepository writes;
    private final AccountCredentialRepository credentials;
    private final MemberRepository members;
    private final AuthorizationAuditWriter audits;
    private final RegisterUserUseCase registerUser;
    private final ManageAccountStatusUseCase statuses;
    private final LockAccountUseCase locks;
    private final UnlockAccountUseCase unlocks;
    private final ChangePasswordUseCase passwords;
    private final InitialPasswordService initialPasswords;
    private final RoleFieldPermissionService memberFields;
    private final com.ingot.framework.authorization.field.MaskStrategy masks;
    private final TransactionTemplate transaction;

    /**
     * 绑定身份、范围、账号持久化与安全用例。
     * <p>TransactionTemplate 无法由 Lombok 从 PlatformTransactionManager 直接生成，保留显式构造器。</p>
     *
     * @param access 当前身份
     * @param scopes 对象范围
     * @param capabilities 列表展示能力
     * @param accounts 账号查询
     * @param writes 账号写入
     * @param credentials 锁定事实
     * @param members 成员引用
     * @param audits 同事务审计
     * @param registerUser 注册用例
     * @param statuses 启停用例
     * @param locks 锁定用例
     * @param unlocks 解锁用例
     * @param passwords 密码用例
     * @param initialPasswords 初始密码
     * @param transactionManager 同一数据源事务
     * @param memberFields 平台成员创建用途的字段投影
     * @param masks 公共脱敏执行策略
     * @param mutations 持久跨库账号安全变更边界
     */
    public PlatformAccountService(IamAccess access, ResourceScopeAccessService scopes, ObjectCapabilities capabilities,
                          AccountQueryRepository accounts, AccountWriteRepository writes,
                          AccountCredentialRepository credentials, MemberRepository members,
                          AuthorizationAuditWriter audits, RegisterUserUseCase registerUser,
                          ManageAccountStatusUseCase statuses, LockAccountUseCase locks,
                          UnlockAccountUseCase unlocks, ChangePasswordUseCase passwords,
                          InitialPasswordService initialPasswords, PlatformTransactionManager transactionManager,
                          RoleFieldPermissionService memberFields, com.ingot.framework.authorization.field.MaskStrategy masks,
                          com.ingot.framework.security.account.domain.port.outbound.AccountMutationPort mutations) {
        this.mutations = mutations;
        this.access = access;
        this.scopes = scopes;
        this.capabilities = capabilities;
        this.accounts = accounts;
        this.writes = writes;
        this.credentials = credentials;
        this.members = members;
        this.audits = audits;
        this.registerUser = registerUser;
        this.statuses = statuses;
        this.locks = locks;
        this.unlocks = unlocks;
        this.passwords = passwords;
        this.initialPasswords = initialPasswords;
        this.memberFields = memberFields;
        this.masks = masks;
        this.transaction = new TransactionTemplate(transactionManager);
    }

    /**
     * 分页列出全局账号。
     *
     * @param page 页码
     * @param pageSize 页大小
     * @return 账号页
     */
    public PageResponse<ResourceDetail<AccountRecord>> list(int page, int pageSize) {
        return list(page, pageSize, false);
    }

    /**
     * 分页读取账号，启用成员候选过滤时核对查找范围和创建资格。
     *
     * @param page 页码
     * @param pageSize 页大小
     * @param excludePlatformMembers 是否排除所有已有平台成员资格的账号
     * @return 当前账号页及同一查询条件下的总数
     */
    public PageResponse<ResourceDetail<AccountRecord>> list(int page, int pageSize, boolean excludePlatformMembers) {
        IamPages.require(page, pageSize);
        ActiveIdentity actor = access.require(AuthorizationDomain.PLATFORM, IamAction.PLATFORM_ACCOUNT_READ);
        ObjectScope scope = scopes.objects(actor.context(), IamAction.PLATFORM_ACCOUNT_READ);
        Page<IamAccountEntity> result;
        if (excludePlatformMembers) {
            access.require(AuthorizationDomain.PLATFORM, IamAction.PLATFORM_ACCOUNT_LOOKUP);
            requirePlatformMemberCreation(actor);
            ObjectScope lookupScope = scopes.objects(actor.context(), IamAction.PLATFORM_ACCOUNT_LOOKUP);
            result = accounts.pageWithoutPlatformMembers(scope, lookupScope, page, pageSize);
        } else {
            result = accounts.page(scope, page, pageSize);
        }
        ObjectCapabilities.Snapshot caps = capabilities.snapshot(actor.context());
        List<ResourceDetail<AccountRecord>> items = result.getRecords().stream()
                .map(row -> detail(caps, row))
                .toList();
        return IamPages.details(items, result.getTotal(), page, pageSize);
    }

    private void requirePlatformMemberCreation(ActiveIdentity actor) {
        access.require(AuthorizationDomain.PLATFORM, IamAction.PLATFORM_MEMBER_CREATE);
        scopes.requireCreate(actor.context(), IamAction.PLATFORM_MEMBER_CREATE, Set.of());
    }

    /**
     * 读取全局账号详情。
     *
     * @param id 账号 ID
     * @return 安全投影
     */
    public ResourceDetail<AccountRecord> get(String id) {
        ActiveIdentity actor = access.require(AuthorizationDomain.PLATFORM, IamAction.PLATFORM_ACCOUNT_READ);
        long accountId = IamIds.require(id);
        scopes.requireVisibleObject(actor.context(), IamAction.PLATFORM_ACCOUNT_READ, accountId);
        IamAccountEntity row = accounts.find(accountId);
        if (row == null) {
            throw new BizException(IamReasonCode.OBJECT_NOT_FOUND);
        }
        return detail(capabilities.snapshot(actor.context()), row);
    }

    private String projectContact(String value, String key, Map<String, FieldAccess> fields,
            com.ingot.framework.commons.model.iam.extension.FieldPolicyDecision policy) {
        var access = fields.getOrDefault(key, HIDDEN_FIELD);
        if (access.visibility() == com.ingot.framework.commons.model.iam.FieldVisibility.HIDDEN) return null;
        if (access.visibility() == com.ingot.framework.commons.model.iam.FieldVisibility.FULL) return value;
        var mask = policy.masks().get(key);
        if (mask == null) throw new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
        return masks.mask(value, mask);
    }

    /**
     * 按用途精确查找一个账号，未命中或不可见时按账号不存在处理。
     *
     * @param input 单一查找条件
     * @return 受限投影
     * @throws BizException 添加平台成员时该账号已有成员资格
     */
    public ResourceDetail<AccountRecord> lookup(AccountLookupInput input) {
        ActiveIdentity actor = access.require(AuthorizationDomain.PLATFORM, IamAction.PLATFORM_ACCOUNT_LOOKUP);
        IamAccountEntity row = resolveLookup(input);
        if (row == null) {
            throw accountNotFound();
        }
        long accountId = row.getId().longValueExact();
        try {
            scopes.requireVisibleObject(actor.context(), IamAction.PLATFORM_ACCOUNT_LOOKUP, accountId);
        } catch (BizException exception) {
            if (IamReasonCode.OBJECT_NOT_FOUND.getCode().equals(exception.getCode())) {
                throw accountNotFound();
            }
            throw exception;
        }
        if (input.purpose() == AccountLookupPurpose.MEMBER_CREATE) {
            if (input.domain() == AuthorizationDomain.PLATFORM) {
                requirePlatformMemberCreation(actor);
                var policy = memberFields.previewAll(BuiltinResourceProviders.PLATFORM_MEMBER_RESOURCE,
                        actor.context(), List.of(IamAction.PLATFORM_MEMBER_CREATE)).get(IamAction.PLATFORM_MEMBER_CREATE);
                var fields = FieldPolicyProcessor.access(policy, new ScopeTarget(null, null, null, List.of()));
                if (members.findPlatformByAccount(accountId) != null)
                    throw new BizException(IamReasonCode.INVALID_ARGUMENT.getCode(), MEMBERSHIP_EXISTS);
                AccountRecord record = new AccountRecord(IamIds.text(accountId), row.getUsername(),
                        projectContact(row.getPhone(), MemberFieldKey.VALUE_PHONE, fields, policy),
                        projectContact(row.getEmail(), MemberFieldKey.VALUE_EMAIL, fields, policy),
                        Boolean.TRUE.equals(row.getEnabled()), credentials.locked(accountId),
                        Boolean.TRUE.equals(row.getMustChangePassword()), null);
                return ResourceDetailFactory.of(record, fields, Map.of(), version(row));
            }
            AccountRecord record = new AccountRecord(IamIds.text(accountId), row.getUsername(),
                    row.getPhone(), row.getEmail(), Boolean.TRUE.equals(row.getEnabled()),
                    credentials.locked(accountId), Boolean.TRUE.equals(row.getMustChangePassword()), null);
            return ResourceDetailFactory.of(record, version(row));
        }
        return detail(capabilities.snapshot(actor.context()), row);
    }

    /**
     * 创建全局账号，初始密码由安全框架生成，不自动授予成员资格。
     *
     * @param input 登录名与可选联系方式
     * @return 一次性初始密码
     * @throws BizException 登录名已存在或注册用例拒绝时使用 InvalidArgument
     */
    public AccountSecret create(AccountCreateInput input) {
        ActiveIdentity actor = access.require(AuthorizationDomain.PLATFORM, IamAction.PLATFORM_ACCOUNT_CREATE);
        if (accounts.findByUsername(input.username()) != null) {
            throw new BizException(IamReasonCode.INVALID_ARGUMENT.getCode(), "登录名已存在");
        }
        long operatorId = IamIds.require(actor.context().accountId());
        String password = initialPasswords.generate();
        try {
            registerUser.register(RegisterUserUseCase.RegisterUserCommand.builder()
                    .creationSource(RegisterUserUseCase.CreationSource.ADMIN_CREATE)
                    .userType(UserTypeEnum.ADMIN)
                    .username(input.username())
                    .password(password)
                    .phone(blankToNull(input.phone()))
                    .email(blankToNull(input.email()))
                    .createdBy(operatorId)
                    .eventSource(EventSource.IAM)
                    .build());
        } catch (IllegalArgumentException exception) {
            String detail = exception.getMessage();
            throw new BizException(IamReasonCode.INVALID_ARGUMENT.getCode(),
                    detail == null || detail.isBlank() ? IamReasonCode.INVALID_ARGUMENT.getText() : detail);
        }
        IamAccountEntity row = accounts.findByUsername(input.username());
        if (row == null) {
            throw new BizException(IamReasonCode.AUTHORIZATION_UNAVAILABLE);
        }
        transaction.executeWithoutResult(status -> audits.write(actor.context(), access.nextId(), "account",
                row.getId().toString(), AuditChangeType.CREATE, Map.of(),
                Map.of(AuditField.NAME, row.getUsername(), AuditField.STATUS, enabled(row)),
                Map.of("account", version(row))));
        return new AccountSecret(password);
    }

    /**
     * 更新全局账号联系资料。
     *
     * @param id 账号 ID
     * @param input 联系资料
     * @return 更新后投影
     */
    public ResourceDetail<AccountRecord> update(String id, AccountUpdateInput input) {
        ActiveIdentity actor = access.require(AuthorizationDomain.PLATFORM, IamAction.PLATFORM_ACCOUNT_UPDATE);
        long accountId = IamIds.require(id);
        return transaction.execute(status -> {
            access.lockPlatformAuthorization();
            IamAccountEntity locked = requireLocked(actor, IamAction.PLATFORM_ACCOUNT_UPDATE, accountId,
                    input.expectedVersion());
            if (writes.updateContacts(accountId, input.phone(), input.email(),
                    locked.getVersion().longValueExact()) != 1) {
                throw new BizException(IamReasonCode.REVISION_CONFLICT);
            }
            IamAccountEntity next = accounts.find(accountId);
            access.authorizationChanged();
            audits.write(actor.context(), access.nextId(), "account", IamIds.text(accountId),
                    AuditChangeType.UPDATE, Map.of(AuditField.NAME, locked.getUsername()),
                    Map.of(AuditField.NAME, next.getUsername()), Map.of("account", version(next)));
            return detail(capabilities.snapshot(actor.context()), next);
        });
    }

    /**
     * 删除未被成员引用的全局账号。
     *
     * @param id 账号 ID
     * @param input 期望版本
     * @return 删除后的版本信封
     */
    public CreatedResource delete(String id, VersionInput input) {
        ActiveIdentity actor = access.require(AuthorizationDomain.PLATFORM, IamAction.PLATFORM_ACCOUNT_DELETE);
        long accountId = IamIds.require(id);
        return securityMutation(actor, IamAction.PLATFORM_ACCOUNT_DELETE, accountId, input.expectedVersion(), com.ingot.framework.commons.model.security.SecurityMutationType.DELETE, () -> transaction.execute(status -> {
            access.lockPlatformAuthorization();
            IamAccountEntity locked = requireLocked(actor, IamAction.PLATFORM_ACCOUNT_DELETE, accountId,
                    input.expectedVersion());
            if (members.hasMembership(accountId)) {
                throw new BizException(IamReasonCode.OBJECT_IN_USE);
            }
            if (writes.delete(accountId) != 1) {
                throw new BizException(IamReasonCode.REVISION_CONFLICT);
            }
            access.authorizationChanged();
            audits.write(actor.context(), access.nextId(), "account", IamIds.text(accountId),
                    AuditChangeType.REMOVE, Map.of(AuditField.NAME, locked.getUsername()), Map.of(),
                    Map.of("account", version(locked)));
            return new CreatedResource(IamIds.text(accountId), version(locked));
        }));
    }

    /**
     * 启用全局账号。
     *
     * @param id 账号 ID
     * @param input 期望版本
     * @return 版本信封
     */
    public CreatedResource enable(String id, VersionInput input) {
        return changeStatus(id, input, true, IamAction.PLATFORM_ACCOUNT_ENABLE, AuditChangeType.ENABLE);
    }

    /**
     * 停用全局账号。
     *
     * @param id 账号 ID
     * @param input 期望版本
     * @return 版本信封
     */
    public CreatedResource disable(String id, VersionInput input) {
        return changeStatus(id, input, false, IamAction.PLATFORM_ACCOUNT_DISABLE, AuditChangeType.DISABLE);
    }

    /**
     * 手动锁定全局账号。
     *
     * @param id 账号 ID
     * @param input 原因与期限
     * @return 版本信封
     */
    public CreatedResource lock(String id, AccountLockInput input) {
        ActiveIdentity actor = access.require(AuthorizationDomain.PLATFORM, IamAction.PLATFORM_ACCOUNT_LOCK);
        long accountId = IamIds.require(id);
        return securityMutation(actor, IamAction.PLATFORM_ACCOUNT_LOCK, accountId, input.expectedVersion(), com.ingot.framework.commons.model.security.SecurityMutationType.LOCK, () -> transaction.execute(status -> {
            access.lockPlatformAuthorization();
            IamAccountEntity locked = requireLocked(actor, IamAction.PLATFORM_ACCOUNT_LOCK, accountId,
                    input.expectedVersion());
            locks.lockManually(LockAccountUseCase.LockCommand.builder()
                    .userId(accountId)
                    .userType(UserTypeEnum.ADMIN)
                    .reason(LockReason.MANUAL_LOCK)
                    .reasonDetail(input.reasonDetail())
                    .lockedUntil(input.lockedUntil() == null ? null
                            : LocalDateTime.ofInstant(input.lockedUntil(), ZoneOffset.UTC))
                    .operatorId(IamIds.require(actor.context().accountId()))
                    .operatorName(actor.context().memberId())
                    .source(EventSource.IAM)
                    .build());
            access.requireAvailableAdministrator();
            access.authorizationChanged();
            audits.write(actor.context(), access.nextId(), "account", IamIds.text(accountId),
                    AuditChangeType.UPDATE, Map.of(AuditField.STATUS, enabled(locked)),
                    Map.of(AuditField.STATUS, "LOCKED"), Map.of("account", version(locked)));
            return new CreatedResource(IamIds.text(accountId), version(locked));
        }));
    }

    /**
     * 手动解锁全局账号。
     *
     * @param id 账号 ID
     * @param input 期望版本
     * @return 版本信封
     */
    public CreatedResource unlock(String id, VersionInput input) {
        ActiveIdentity actor = access.require(AuthorizationDomain.PLATFORM, IamAction.PLATFORM_ACCOUNT_UNLOCK);
        long accountId = IamIds.require(id);
        return securityMutation(actor, IamAction.PLATFORM_ACCOUNT_UNLOCK, accountId, input.expectedVersion(), com.ingot.framework.commons.model.security.SecurityMutationType.UNLOCK, () -> transaction.execute(status -> {
            access.lockPlatformAuthorization();
            IamAccountEntity locked = requireLocked(actor, IamAction.PLATFORM_ACCOUNT_UNLOCK, accountId,
                    input.expectedVersion());
            unlocks.unlockManually(UnlockAccountUseCase.UnlockCommand.builder()
                    .userId(accountId)
                    .userType(UserTypeEnum.ADMIN)
                    .operatorId(IamIds.require(actor.context().accountId()))
                    .operatorName(actor.context().memberId())
                    .source(EventSource.IAM)
                    .build());
            access.authorizationChanged();
            audits.write(actor.context(), access.nextId(), "account", IamIds.text(accountId),
                    AuditChangeType.UPDATE, Map.of(AuditField.STATUS, "LOCKED"),
                    Map.of(AuditField.STATUS, enabled(locked)), Map.of("account", version(locked)));
            return new CreatedResource(IamIds.text(accountId), version(locked));
        }));
    }

    /**
     * 重置全局账号密码并一次性返回明文初始密码。
     *
     * @param id 账号 ID
     * @param input 期望版本
     * @return 初始密码
     */
    public AccountSecret resetPassword(String id, VersionInput input) {
        ActiveIdentity actor = access.require(AuthorizationDomain.PLATFORM, IamAction.PLATFORM_ACCOUNT_RESET_PASSWORD);
        long accountId = IamIds.require(id);
        var action = IamAction.PLATFORM_ACCOUNT_RESET_PASSWORD;
        requireMutable(actor, action, accountId, input.expectedVersion());
        var reset = prepareReset(actor, accountId);
        return mutations.execute(accountId, UserTypeEnum.ADMIN,
                com.ingot.framework.commons.model.security.SecurityMutationType.PASSWORD_RESET, () -> transaction.execute(status -> {
            access.lockPlatformAuthorization();
            IamAccountEntity locked = requireLocked(actor, action, accountId, input.expectedVersion());
            reset.apply().run();
            access.authorizationChanged();
            audits.write(actor.context(), access.nextId(), "account", IamIds.text(accountId),
                    AuditChangeType.UPDATE, Map.of(AuditField.NAME, locked.getUsername()),
                    Map.of(AuditField.NAME, locked.getUsername()), Map.of("account", version(locked)));
            return reset.secret();
        }));
    }

    private CreatedResource changeStatus(String id, VersionInput input, boolean enabled, IamAction action,
                                         AuditChangeType changeType) {
        ActiveIdentity actor = access.require(AuthorizationDomain.PLATFORM, action);
        long accountId = IamIds.require(id);
        return securityMutation(actor, action, accountId, input.expectedVersion(), enabled ? com.ingot.framework.commons.model.security.SecurityMutationType.ENABLE : com.ingot.framework.commons.model.security.SecurityMutationType.DISABLE, () -> transaction.execute(status -> {
            access.lockPlatformAuthorization();
            IamAccountEntity locked = requireLocked(actor, action, accountId, input.expectedVersion());
            ManageAccountStatusUseCase.StatusCommand command = ManageAccountStatusUseCase.StatusCommand.builder()
                    .userId(accountId)
                    .userType(UserTypeEnum.ADMIN)
                    .targetStatus(enabled)
                    .operatorId(IamIds.require(actor.context().accountId()))
                    .operatorName(actor.context().memberId())
                    .source(EventSource.IAM)
                    .build();
            if (enabled) {
                statuses.enableAccount(command);
            } else {
                statuses.disableAccount(command);
            }
            if (!enabled) access.requireAvailableAdministrator();
            IamAccountEntity next = accounts.find(accountId);
            access.authorizationChanged();
            audits.write(actor.context(), access.nextId(), "account", IamIds.text(accountId), changeType,
                    Map.of(AuditField.STATUS, enabled(locked)), Map.of(AuditField.STATUS, enabled(next)),
                    Map.of("account", version(next)));
            return new CreatedResource(IamIds.text(accountId), version(next));
        }));
    }

    private <T> T securityMutation(ActiveIdentity actor, IamAction action, long accountId, String expectedVersion,
            com.ingot.framework.commons.model.security.SecurityMutationType type, java.util.function.Supplier<T> business) {
        requireMutable(actor, action, accountId, expectedVersion);
        return mutations.execute(accountId, UserTypeEnum.ADMIN, type, business);
    }

    private record PreparedReset(AccountSecret secret, Runnable apply) {
        @Override public String toString() { return "PreparedReset[redacted]"; }
    }

    private PreparedReset prepareReset(ActiveIdentity actor, long accountId) {
        for (int attempt = 1; ; attempt++) {
            String password = initialPasswords.generate();
            try {
                var apply = passwords.prepareResetPassword(ChangePasswordUseCase.ResetPasswordCommand.builder()
                        .userId(accountId).userType(UserTypeEnum.ADMIN).newPassword(password)
                        .operatorId(IamIds.require(actor.context().accountId()))
                        .operatorName(actor.context().memberId()).source(EventSource.IAM).build());
                return new PreparedReset(new AccountSecret(password), apply);
            } catch (BizException rejected) {
                if (attempt >= 3 || !com.ingot.framework.security.credential.model.CredentialErrorCode.HISTORY_REUSE
                        .getCode().equals(rejected.getCode()) || !initialPasswords.canRegenerate()) throw rejected;
            }
        }
    }

    private void requireMutable(ActiveIdentity actor, IamAction action, long accountId, String expectedVersion) {
        // 权限、对象可见性和版本先作无锁预检，避免拒绝请求先撤销无权管理的账号。
        scopes.requireVisibleObject(actor.context(), action, accountId);
        var row = accounts.find(accountId);
        if (row == null) throw new BizException(IamReasonCode.OBJECT_NOT_FOUND);
        if (!version(row).equals(expectedVersion)) throw new BizException(IamReasonCode.REVISION_CONFLICT);
    }

    private IamAccountEntity requireLocked(ActiveIdentity actor, IamAction action, long accountId,
                                           String expectedVersion) {
        access.require(AuthorizationDomain.PLATFORM, action);
        scopes.requireVisibleObject(actor.context(), action, accountId);
        IamAccountEntity locked = accounts.lock(accountId);
        if (locked == null) {
            throw new BizException(IamReasonCode.OBJECT_NOT_FOUND);
        }
        credentials.locked(accountId); // 账号行锁内重验，待自动锁定期间拒绝写入。
        IamIds.requireVersion(expectedVersion, version(locked));
        return locked;
    }

    private IamAccountEntity resolveLookup(AccountLookupInput input) {
        if (input.username() != null && !input.username().isBlank()) {
            return accounts.findByUsername(input.username());
        }
        if (input.phone() != null && !input.phone().isBlank()) {
            return accounts.findByPhone(input.phone());
        }
        return accounts.findByEmail(input.email());
    }

    private ResourceDetail<AccountRecord> detail(ObjectCapabilities.Snapshot caps, IamAccountEntity row) {
        long accountId = row.getId().longValueExact();
        return ResourceDetailFactory.of(record(row), capabilities.platformAccount(caps, IamIds.text(accountId)), version(row));
    }

    private AccountRecord record(IamAccountEntity row) {
        long accountId = row.getId().longValueExact();
        Instant lastLogin = row.getLastLoginAt() == null ? null : row.getLastLoginAt().toInstant(ZoneOffset.UTC);
        return new AccountRecord(IamIds.text(accountId), row.getUsername(), row.getPhone(), row.getEmail(),
                Boolean.TRUE.equals(row.getEnabled()), credentials.locked(accountId),
                Boolean.TRUE.equals(row.getMustChangePassword()), lastLogin);
    }

    private static String version(IamAccountEntity row) {
        return row.getVersion() == null ? "0" : row.getVersion().toString();
    }

    private static String enabled(IamAccountEntity row) {
        return Boolean.TRUE.equals(row.getEnabled()) ? "ENABLED" : "DISABLED";
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static BizException accountNotFound() {
        return new BizException(IamReasonCode.OBJECT_NOT_FOUND.getCode(), ACCOUNT_NOT_FOUND);
    }
}
