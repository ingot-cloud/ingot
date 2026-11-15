package com.ingot.cloud.iam.application.identity;

import java.math.BigInteger;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.github.yulichang.wrapper.MPJLambdaWrapper;
import com.ingot.cloud.iam.api.model.dto.user.*;
import com.ingot.cloud.iam.domain.organization.MemberStatus;
import com.ingot.cloud.iam.infrastructure.persistence.AccountCredentialRepository;
import com.ingot.cloud.iam.infrastructure.persistence.IdentityRepository;
import com.ingot.cloud.iam.infrastructure.persistence.entity.IamTenantEntity;
import com.ingot.cloud.iam.infrastructure.persistence.entity.IamTenantMemberEntity;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamTenantMapper;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamTenantMemberMapper;
import com.ingot.framework.commons.error.BizException;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.common.TenantMainDTO;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import com.ingot.framework.commons.model.iam.IamReasonCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

/**
 * <p>为已通过 token 认证的账号读取实时组织关系，不要求原组织成员仍有效。</p>
 * @author jy
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor
public class OrganizationSwitchIdentityService {
    private static final String ACCOUNT_ID_PATTERN = "[1-9][0-9]{0,18}";
    private final AccountCredentialRepository accounts;
    private final IdentityRepository identities;
    private final IamTenantMapper tenants;
    private final IamTenantMemberMapper members;

    /** 账号状态实时查询；关系在 SQL 中过滤并分页，不缓存零候选或故障。 */
    public OrganizationPage query(OrganizationAccountQuery request) {
        if (request == null || request.query() == null) throw new BizException(IamReasonCode.INVALID_ARGUMENT);
        requireAccount(request.accountId());
        OrganizationQuery query = request.query();
        var currentId = new BigInteger(request.currentTenantId());
        var current = tenants.selectById(currentId);
        boolean accessible = identities.selectActive(request.accountId(), AuthorizationDomain.TENANT,
                request.currentTenantId()).isPresent();
        var all = relation(request.accountId(), currentId);
        long switchableTotal = members.selectJoinCount(all);
        var filtered = relation(request.accountId(), currentId);
        if (!query.keyword().isBlank()) filtered.like(IamTenantEntity::getName, query.keyword());
        filtered.selectAs(IamTenantEntity::getId, TenantMainDTO::getId)
                .selectAs(IamTenantEntity::getName, TenantMainDTO::getName).orderByAsc(IamTenantEntity::getId);
        var result = members.selectJoinPage(new Page<TenantMainDTO>(query.page(), query.pageSize()),
                TenantMainDTO.class, filtered);
        return new OrganizationPage(new OrganizationSummary(request.currentTenantId(), current == null ? null : current.getName()),
                accessible, result.getRecords().stream().map(t -> new OrganizationSummary(t.getId(), t.getName())).toList(),
                result.getTotal(), switchableTotal, query.page(), query.pageSize());
    }

    /** 重新绑定目标成员；账号状态、目标组织与成员任一失效均拒绝。 */
    public OrganizationIdentity identity(OrganizationIdentityQuery request) {
        if (request == null) throw new BizException(IamReasonCode.INVALID_ARGUMENT);
        var account = requireAccount(request.accountId());
        var identity = identities.selectActive(request.accountId(), AuthorizationDomain.TENANT, request.tenantId())
                .orElseThrow(() -> new BizException(IamReasonCode.ACTION_DENIED));
        return new OrganizationIdentity(identity.context(), account.username(),
                accounts.departments(request.tenantId(), identity.context().memberId()));
    }

    /** 激活前实时校验账号与成员；初次登录允许进入强制改密门禁，组织切换保持拒绝。 */
    public OrganizationIdentity sessionIdentity(SessionIdentityQuery request) {
        if (request == null || request.domain() == null || request.accountId() == null
                || (request.domain() == AuthorizationDomain.PLATFORM && request.tenantId() != null)
                || (request.domain() == AuthorizationDomain.TENANT && request.tenantId() == null))
            throw new BizException(IamReasonCode.INVALID_ARGUMENT);
        var account = requireAccount(request.accountId(), request.initialCredentialLogin());
        var identity = identities.selectActive(request.accountId(), request.domain(), request.tenantId())
                .orElseThrow(() -> new BizException(IamReasonCode.ACTION_DENIED));
        return new OrganizationIdentity(identity.context(), account.username(), request.domain() == AuthorizationDomain.PLATFORM
                ? java.util.List.of() : accounts.departments(request.tenantId(), identity.context().memberId()));
    }

    /** 恢复仅校验账号安全，不把成员停用误作账号失效；原初始凭证登录保留受限改密入口。 */
    public boolean recoveryAccount(RecoveryAccountQuery request) {
        if (request == null || request.accountId() == null || (!request.accountId().matches(ACCOUNT_ID_PATTERN) || new BigInteger(request.accountId()).compareTo(BigInteger.valueOf(Long.MAX_VALUE)) > 0))
            throw new BizException(IamReasonCode.INVALID_ARGUMENT);
        requireAccount(request.accountId(), request.initialCredentialLogin());
        return true;
    }

    private AccountCredentialRepository.AccountCredentials requireAccount(String accountId) {
        return requireAccount(accountId, false);
    }

    private AccountCredentialRepository.AccountCredentials requireAccount(String accountId, boolean initialCredentialLogin) {
        var account = accounts.findById(Long.parseLong(accountId))
                .orElseThrow(() -> new BizException(IamReasonCode.IDENTITY_INVALID));
        if (!account.enabled() || accounts.locked(account.id())) throw new BizException(IamReasonCode.IDENTITY_INVALID);
        if (account.mustChangePassword() && !initialCredentialLogin) throw new BizException(IamReasonCode.PASSWORD_CHANGE_REQUIRED);
        return account;
    }

    private MPJLambdaWrapper<IamTenantMemberEntity> relation(String accountId, BigInteger currentId) {
        return new MPJLambdaWrapper<IamTenantMemberEntity>()
                .innerJoin(IamTenantEntity.class, IamTenantEntity::getId, IamTenantMemberEntity::getTenantId)
                .eq(IamTenantMemberEntity::getAccountId, new BigInteger(accountId))
                .eq(IamTenantMemberEntity::getStatus, MemberStatus.ACTIVE)
                .ne(IamTenantEntity::getId, currentId)
                .eq(IamTenantEntity::getEnabled, true).isNull(IamTenantEntity::getDeletedAt);
    }
}
