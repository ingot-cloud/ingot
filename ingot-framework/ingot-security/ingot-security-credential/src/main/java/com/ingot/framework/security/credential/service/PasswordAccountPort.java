package com.ingot.framework.security.credential.service;

import java.time.Instant;

/**
 * <p>由账号所有者提供口令周期内的宽限事实，独立凭证实现可继续使用原过期表。</p>
 * @author jy
 * @since 1.0.0
 */
public interface PasswordAccountPort {
    /** 仅在兼容期以旧表为源。 */
    boolean legacyAdmission();
    /** 切读后只在兼容窗口继续镜像旧表。 */
    boolean mirrorLegacy();
    /** 当且仅当密码已到期才查询对应周期。 */
    int remaining(long id, Instant changedAt, int limit);
    /** 基于同一份配置判断登录，调用方只传账号事实。 */
    PasswordWindow window();
    /** 仅旧准入期间镜像原异步扣减，策略和代次不能漂移。 */
    int consumeLegacy(long id, Instant changedAt, int limit);
    /** 兼容期同一写事务内重建旧行。 */
    void mirrorPassword(long id, int days, int warning, int remaining);
}
