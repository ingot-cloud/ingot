package com.ingot.cloud.iam.infrastructure.persistence;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.baomidou.mybatisplus.extension.plugins.pagination.Page;
import com.ingot.cloud.iam.infrastructure.persistence.entity.IamTenantEntity;
import com.ingot.cloud.iam.infrastructure.persistence.entity.IamTenantMemberEntity;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamTenantMapper;
import com.ingot.cloud.iam.infrastructure.persistence.mapper.IamTenantMemberMapper;
import com.ingot.cloud.iam.domain.shared.IamFilters;
import com.ingot.cloud.iam.infrastructure.storage.IamOssPaths;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Repository;

/**
 * <p>持久化组织设置，租户身份操作始终绑定授权后的组织 ID。</p>
 * @author jy
 * @since 1.0.0
 */
@Repository
@RequiredArgsConstructor
public class TenantRepository {
    private static final int ID_BATCH = 200;
    private final IamTenantMapper tenants;
    private final IamTenantMemberMapper members;

    /**
     * 分页读取平台有权管理的未删除组织。
     *
     * @param page 页码，从一开始
     * @param size 每页大小
     * @param name 组织名称包含匹配，空白表示不限制
     * @param enabled 启用状态，空表示不限制
     * @return 组织页及总数
     */
    public Page<IamTenantEntity> page(int page, int size, String name, Boolean enabled) {
        String keyword = IamFilters.containsName(name);
        return tenants.selectPage(new Page<>(page, size), Wrappers.<IamTenantEntity>lambdaQuery()
                .isNull(IamTenantEntity::getDeletedAt)
                .like(keyword != null, IamTenantEntity::getName, keyword)
                .eq(enabled != null, IamTenantEntity::getEnabled, enabled)
                .orderByAsc(IamTenantEntity::getId));
    }

    /**
     * 读取未删除组织。
     * @param id 已授权组织 ID
     * @return 组织记录或空
     */
    public IamTenantEntity findActive(long id) {
        return tenants.selectOne(Wrappers.<IamTenantEntity>lambdaQuery()
                .eq(IamTenantEntity::getId, BigInteger.valueOf(id)).isNull(IamTenantEntity::getDeletedAt));
    }

    /**
     * 按 ID 集合读取会员可用的组织。
     *
     * @param ids 组织 ID
     * @return 启用且未删除的组织
     */
    public List<IamTenantEntity> listByIds(Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return List.of();
        }
        return tenants.selectList(Wrappers.<IamTenantEntity>lambdaQuery()
                .in(IamTenantEntity::getId, ids.stream().map(BigInteger::valueOf).toList())
                .eq(IamTenantEntity::getEnabled, true)
                .isNull(IamTenantEntity::getDeletedAt)
                .orderByAsc(IamTenantEntity::getId));
    }

    /**
     * 在调用方事务中锁定未删除组织。
     * @param id 已授权组织 ID
     * @return 组织记录或空
     */
    public IamTenantEntity lockActive(long id) {
        return tenants.lockActive(BigInteger.valueOf(id));
    }

    /**
     * 按持锁读到的版本条件更新已锁定组织的设置并递增版本。
     * @param id 已授权组织 ID
     * @param name 组织名称
     * @param avatar 头像引用标识，可清空
     * @param supplied 本次是否写入头像
     * @param enabled 启用状态，为空时保持原值
     * @param version 持锁读到的版本
     * @return 受影响行数；为 0 表示版本已被并发改写
     */
    /**
     * 回写组织最近一次提交的套餐，不递增组织版本。
     *
     * @param tenantId 组织 ID
     * @param planId 套餐 ID，空表示清除
     */
    public void updatePlanId(long tenantId, Long planId) {
        tenants.update(Wrappers.<IamTenantEntity>lambdaUpdate()
                .eq(IamTenantEntity::getId, BigInteger.valueOf(tenantId))
                .set(IamTenantEntity::getPlanId, planId == null ? null : BigInteger.valueOf(planId)));
    }

    public int update(long id, String name, String avatar, boolean supplied, Boolean enabled, BigInteger version) {
        return tenants.update(Wrappers.<IamTenantEntity>lambdaUpdate()
                .eq(IamTenantEntity::getId, BigInteger.valueOf(id))
                .eq(IamTenantEntity::getVersion, version)
                .set(IamTenantEntity::getName, name).set(supplied, IamTenantEntity::getAvatar, IamOssPaths.store(avatar))
                .set(enabled != null, IamTenantEntity::getEnabled, enabled)
                .set(IamTenantEntity::getVersion, version.add(BigInteger.ONE)));
    }

    /**
     * 在调用方事务中锁定指定组织的成员行。
     * @param tenantId 已授权组织 ID
     * @param memberId 成员 ID
     * @return 锁定行，不存在时为空
     */
    public IamTenantMemberEntity lockMember(long tenantId, long memberId) {
        return members.lock(BigInteger.valueOf(tenantId), BigInteger.valueOf(memberId));
    }

    /**
     * 按持锁读到的版本条件转交所有者并递增版本。
     * @param tenantId 已授权组织 ID
     * @param memberId 已验证的有效成员 ID
     * @param version 持锁读到的版本
     * @return 受影响行数；为 0 表示版本已被并发改写
     */
    public int transferOwner(long tenantId, long memberId, BigInteger version) {
        return tenants.update(Wrappers.<IamTenantEntity>lambdaUpdate()
                .eq(IamTenantEntity::getId, BigInteger.valueOf(tenantId))
                .eq(IamTenantEntity::getVersion, version)
                .set(IamTenantEntity::getOwnerMemberId, BigInteger.valueOf(memberId))
                .set(IamTenantEntity::getVersion, version.add(BigInteger.ONE)));
    }

    /**
     * 按成员 ID 批量读取所有者展示资料，供组织列表与详情展示。
     *
     * @param memberIds 所有者成员 ID，可含空值与重复
     * @return 至少有一项非空资料的成员；找不到成员时不入表
     */
    public Map<BigInteger, OwnerContact> ownerContacts(Collection<BigInteger> memberIds) {
        Map<BigInteger, OwnerContact> contacts = new LinkedHashMap<>();
        if (memberIds == null || memberIds.isEmpty()) {
            return contacts;
        }
        List<BigInteger> batch = new ArrayList<>();
        for (BigInteger memberId : memberIds) {
            if (memberId == null) {
                continue;
            }
            batch.add(memberId);
            if (batch.size() == ID_BATCH) {
                putOwnerContacts(contacts, batch);
                batch.clear();
            }
        }
        if (!batch.isEmpty()) {
            putOwnerContacts(contacts, batch);
        }
        return contacts;
    }

    private void putOwnerContacts(Map<BigInteger, OwnerContact> contacts, Collection<BigInteger> memberIds) {
        List<BigInteger> ids = memberIds.stream().filter(Objects::nonNull).distinct().toList();
        if (ids.isEmpty()) {
            return;
        }
        for (IamTenantMemberEntity row : members.selectList(Wrappers.<IamTenantMemberEntity>lambdaQuery()
                .select(IamTenantMemberEntity::getId, IamTenantMemberEntity::getTenantId, IamTenantMemberEntity::getDisplayName,
                        IamTenantMemberEntity::getPhone, IamTenantMemberEntity::getEmail)
                .in(IamTenantMemberEntity::getId, ids))) {
            OwnerContact contact = OwnerContact.of(row);
            if (contact.displayName() != null || contact.phone() != null || contact.email() != null) {
                contacts.put(row.getId(), contact);
            }
        }
    }

    /**
     * <p>承载组织所有者在该组织内的展示资料，空白字段省略。</p>
     *
     * @author jy
     * @since 1.0.0
     * @param displayName 显示名，可空
     * @param phone 手机号，可空
     * @param email 邮箱，可空
     */
    public record OwnerContact(String displayName, String phone, String email) {
        static OwnerContact of(IamTenantMemberEntity row) {
            return new OwnerContact(blankToNull(row.getDisplayName()), blankToNull(row.getPhone()),
                    blankToNull(row.getEmail()));
        }

        private static String blankToNull(String value) {
            return value == null || value.isBlank() ? null : value;
        }
    }
}
