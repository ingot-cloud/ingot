package com.ingot.cloud.gateway.filter.auth.internal;

import com.ingot.framework.commons.model.bff.AuthorityIdentity;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import reactor.core.publisher.Mono;

/**
 * <p>网关身份由实际AT权威校验取得，不从Redis副本或未验签payload补造。</p>
 * @author jy
 * @since 1.0.0
 */
@Component @RequiredArgsConstructor
public class ReactiveOnlineTokenUserTypeReader {
    private final ReactiveSessionAuthority authority;
    /** 必须同时提供实际Bearer token和sid；故障交由网关返回503。 */
    public Mono<AuthorityIdentity> readIdentity(String token, String sid) { return authority.access(token, sid); }
}
