package com.ingot.cloud.auth.ledger;

import java.security.Principal;
import java.time.Instant;
import java.util.*;
import com.ingot.framework.commons.constants.InOAuth2ParameterNames;
import com.ingot.framework.commons.model.bff.BffSession;
import com.ingot.framework.commons.constants.RedisKeyConstants;
import com.ingot.framework.commons.model.bff.BffLoginStage;
import com.ingot.framework.commons.model.bff.LoginTransaction;
import com.ingot.framework.commons.model.bff.BffTransactionKind;
import com.ingot.framework.commons.model.security.TokenAuthTypeEnum;
import com.ingot.framework.commons.model.security.UserTypeEnum;
import com.ingot.framework.security.core.authority.InAuthorityUtils;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.core.OAuth2ErrorCodesExtension;
import com.ingot.framework.security.oauth2.server.authorization.*;
import com.ingot.framework.security.oauth2.server.authorization.authentication.AuthenticatedMemberBinder;
import com.ingot.framework.security.oauth2.server.authorization.authentication.OAuth2PreAuthorizationCodeRequestAuthenticationToken;
import com.ingot.framework.security.oauth2.server.authorization.session.concurrency.SessionConcurrencyPolicyResolver;
import com.ingot.framework.security.oauth2.server.authorization.session.concurrency.SessionConcurrencyRule;
import com.ingot.framework.security.oauth2.server.authorization.token.AbsoluteTokenExpiry;
import com.ingot.cloud.auth.api.model.vo.IssuedOrganizationSession;
import com.ingot.cloud.iam.api.model.dto.user.OrganizationIdentity;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.oauth2.jwt.JwtClaimNames;
import org.springframework.security.core.Authentication;
import org.springframework.security.oauth2.core.*;
import org.springframework.security.oauth2.core.endpoint.OAuth2AuthorizationRequest;
import org.springframework.security.oauth2.core.endpoint.OAuth2ParameterNames;
import org.springframework.security.oauth2.core.oidc.OidcIdToken;
import org.springframework.security.oauth2.server.authorization.*;
import org.springframework.security.oauth2.server.authorization.client.RegisteredClientRepository;

/**
 * <p>以事务账本保存 OAuth 授权、已提交凭据及会话代次，签名候选不提前获得身份。</p>
 * @author jy
 * @since 1.0.0
 */
@lombok.extern.slf4j.Slf4j
public final class LedgerAuthorizations implements OAuth2AuthorizationService, SessionTokenAuthority {
    /** 当前快照的乐观版本，仅由服务端读取时注入。 */
    public static final String VERSION = "ingot.ledger.authorizationVersion";
    /** 原登录上下文标识。 */
    public static final String ROOT = "ingot.ledger.root";
    /** 固定的组织代次。 */
    public static final String GENERATION = "ingot.ledger.generation";
    /** 当前会话的作用域撤销版本。 */
    public static final String SCOPES = "ingot.ledger.scopes";
    /** BFF/组织切换所属持久操作。 */
    public static final String OPERATION = "ingot.ledger.operation";
    /** 只有仍持有同一操作执行租约的签发者可以登记候选。 */
    public static final String ISSUANCE_FENCE = "ingot.ledger.issuanceFence";
    private static final String EMPTY = "{}";
    private static final int QUERY_BATCH = 1000;
    private static final long STATE_INDEX_SECONDS = 300;
    private static final long INITIAL_GENERATION = 0;
    private static final String SCOPE_ACCOUNT = "ledger-scope-account";
    private static final String SCOPE_TENANT = "ledger-scope-tenant";
    private static final String SCOPE_CLIENT = "ledger-scope-client";
    private static final List<LedgerTokenKind> REVOCABLE_KINDS = List.of(LedgerTokenKind.REFRESH, LedgerTokenKind.ACCESS);
    private final JdbcSecurityLedger ledger;
    private final LedgerAuthorizationCodec codec;
    private final RegisteredClientRepository clients;
    private final AuthenticatedMemberBinder binder;
    private final SessionConcurrencyPolicyResolver policies;
    private final Set<String> bffClients;
    @lombok.Setter private LedgerPasswordGrace grace;

    Instant deliverGrace(String payload) { return grace.deliver(payload); }

    LedgerPasswordGrace.Ticket prepareLogin(String sid, LedgerEntry operation) {
        var row = ledger.transaction(tx -> tx.read(LedgerTable.SESSION, sid, false).orElseThrow(this::invalid));
        var state = codec.decode(row.payload());
        String window = state.authorization().getAttribute(LedgerCredentialAdmission.WINDOW);
        if (window == null) return null;
        if (!operation.id().equals(state.authorization().getAttribute(OPERATION))) throw invalid();
        return grace.prepare(window, user(state.online()), state.authorization().getAttribute(LedgerCredentialAdmission.PROOF_ATTRIBUTE),
                sid, state.authorization().getRegisteredClientId(), operation, operation.version(),
                row.fields().get(LedgerField.ROOT_ID), earlier(row.expiresAt(), operation.expiresAt()));
    }

    void confirmLogin(JdbcSecurityLedger tx, LedgerEntry pending, LedgerEntry operation, LedgerPasswordGrace.Ticket ticket) {
        var state = codec.decode(pending.payload());
        String window = state.authorization().getAttribute(LedgerCredentialAdmission.WINDOW);
        if (window != null) {
            if (!operation.id().equals(state.authorization().getAttribute(OPERATION))) throw invalid();
            LedgerCredentialAdmission.validate(tx, user(state.online()),
                    state.authorization().getAttribute(LedgerCredentialAdmission.PROOF_ATTRIBUTE));
        }
        LedgerPasswordGrace.activate(tx, window, ticket, pending.fields().get(LedgerField.ROOT_ID), operation.version());
    }

    private final LedgerOperationCodec operationCodec = new LedgerOperationCodec();
    private final LedgerContextCodec contextCodec = new LedgerContextCodec();
    private final LedgerBffCodec bffCodec = new LedgerBffCodec();

    /** 显式构造以复制受信任 BFF 客户端集合，避免运行中改变待激活规则。 */
    public LedgerAuthorizations(JdbcSecurityLedger ledger, LedgerAuthorizationCodec codec,
            RegisteredClientRepository clients, AuthenticatedMemberBinder binder,
            SessionConcurrencyPolicyResolver policies, Set<String> bffClients) {
        this.ledger = ledger; this.codec = codec; this.clients = clients; this.binder = binder;
        this.policies = policies; this.bffClients = Set.copyOf(bffClients);
    }

    /** 在同一事务保存授权、凭据消费与在线身份；旧版本不能覆盖撤销。 */
    @Override
    public void save(OAuth2Authorization authorization) {
        InUser user = resolveUser(authorization);
        boolean hasAccess = authorization.getAccessToken() != null;
        // User-Agent规则首次装载/解析可能耗时，必须在账本事务与行锁之外完成。
        var loginInfo = hasAccess && user != null ? LoginInfoExtractor.extract(null) : LoginInfoExtractor.LoginInfo.builder().build();
        var existing = user == null ? null : ledger.transaction(tx -> tx.read(LedgerTable.SESSION, authorization.getId(), false).orElse(null));
        boolean newAdmission = hasAccess && user != null && (existing == null
                || !LedgerLifecycle.ACTIVE.getValue().equals(existing.fields().get(LedgerField.STATUS)));
        String window = existing == null ? (String) LedgerCredentialAdmission.requestAttribute(LedgerCredentialAdmission.WINDOW)
                : codec.decode(existing.payload()).authorization().getAttribute(LedgerCredentialAdmission.WINDOW);
        var candidate = window == null ? authorization
                : OAuth2Authorization.from(authorization).attribute(LedgerCredentialAdmission.WINDOW, window).build();
        boolean direct = newAdmission && window != null && candidate.getAttribute(OPERATION) == null
                && !bffClients.contains(clients.findById(candidate.getRegisteredClientId()).getClientId());
        Map<String, Long> proof = candidate.getAttribute(LedgerCredentialAdmission.PROOF_ATTRIBUTE);
        var ticket = direct ? grace.prepare(window, user, proof == null ? LedgerCredentialAdmission.currentProof() : proof,
                candidate.getId(), candidate.getRegisteredClientId(), null, existing == null ? -1 : existing.version(),
                candidate.getAttribute(ROOT), existing == null ? expiry(candidate) : existing.expiresAt()) : null;
        SessionConcurrencyRule rule = newAdmission ? policies.resolve(user) : SessionConcurrencyRule.unlimited();
        ledger.transaction(tx -> {
            save(tx, candidate, user, rule, loginInfo, ticket);
            return null;
        });
    }

    /** 撤销 sid；若它仍是 root 当前会话则同时关闭该上下文，不影响已替换的新组织。 */
    @Override
    public void remove(OAuth2Authorization authorization) { revoke(authorization.getId()); }

    /** 读取授权快照，并附加不可由旧工作者替换的版本及固定截止。 */
    @Override
    public OAuth2Authorization findById(String id) {
        return ledger.transaction(tx -> {
            LedgerEntry row = tx.read(LedgerTable.SESSION, id, false).orElse(null);
            return row == null || !readable(row, tx.now()) ? null : view(tx, row, codec.decode(row.payload()));
        });
    }

    /** 摘要仅定位凭据，消费、撤销与当前类型必须在账本中重新确认。 */
    @Override
    public OAuth2Authorization findByToken(String value, OAuth2TokenType tokenType) {
        return ledger.transaction(tx -> {
            for (LedgerTokenKind kind : tokenKinds(tokenType)) {
                var token = lookup(tx, kind, LedgerTable.TOKEN, digest(kind, value));
                if (token == null) continue;
                String sid = token.fields().get(LedgerField.SID);
                if (sid == null) continue;
                var row = lookup(tx, kind, LedgerTable.SESSION, sid);
                if (row == null) continue;
                var decoded = codec.decode(row.payload());
                OAuth2Authorization authorization = view(tx, row, decoded);
                if (kind != LedgerTokenKind.ACCESS) {
                    try { validateDerivation(tx, decoded); }
                    catch (org.springframework.security.authentication.BadCredentialsException changed) { continue; }
                }
                OAuth2Authorization.Token<?> current = token(authorization, kind);
                if (kind == LedgerTokenKind.STATE) {
                    String state = authorization.getAttribute(OAuth2ParameterNames.STATE);
                    OAuth2AuthorizationRequest request = authorization.getAttribute(OAuth2AuthorizationRequest.class.getName());
                    if (state == null && request != null) state = request.getState();
                    if (!value.equals(state)) continue;
                }
                if (kind != LedgerTokenKind.STATE && (current == null || !current.isActive()
                        || !value.equals(current.getToken().getTokenValue()))) continue;
                if (kind == LedgerTokenKind.REFRESH && activeSession(tx, row, decoded, token.expiresAt()).isEmpty()) continue;
                return authorization;
            }
            return null;
        });
    }

    private LedgerEntry lookup(JdbcSecurityLedger tx, LedgerTokenKind kind, LedgerTable table, String id) {
        // 仅刷新在后续 activeSession 中对凭据和会话一起复核最终时钟。
        var timed = kind == LedgerTokenKind.REFRESH ? tx.readAt(table, id)
                : tx.read(table, id, false).map(row -> new JdbcSecurityLedger.TimedEntry(row, tx.now()));
        return timed.filter(hit -> table == LedgerTable.TOKEN
                        ? credentialReadable(hit.entry(), hit.now()) : readable(hit.entry(), hit.now()))
                .map(JdbcSecurityLedger.TimedEntry::entry).orElse(null);
    }

    /** 资源请求必须同时持有实际获准 AT 和当前在线身份，不能只凭 sid 放行。 */
    @Override
    public Optional<OnlineToken> resolveAccessToken(String accessToken, String sid) {
        if (accessToken == null || sid == null) return Optional.empty();
        return ledger.onlineTransaction(() -> {
            var facts = ledger.readAccessFacts(digest(LedgerTokenKind.ACCESS, accessToken)).orElse(null);
            if (facts == null || facts.session() == null || !sid.equals(facts.session().id())) return Optional.empty();
            return active(ledger, facts.session(), facts.context(), facts.credential());
        });
    }

    /**
     * 由 Cookie 定位当前 AT。再次按 AT 摘要联查并验证三行密文，只允许复用完全一致的会话行解码。
     * 签发、替换、注销或代次变化均不重用先前结果。
     */
    Optional<LedgerAuthorizationCodec.State> currentBff(JdbcSecurityLedger tx, BffSession cookie,
                                                          String bindingDigest, Instant bffDeadline) {
        String sid = cookie.getSid();
        String appId = cookie.getAppId();
        String rootId = cookie.getRootId();
        long generation = cookie.getGeneration();
        var row = tx.read(LedgerTable.SESSION, sid, false).orElse(null);
        if (bffDeadline == null || row == null
                || !LedgerLifecycle.ACTIVE.getValue().equals(row.fields().get(LedgerField.STATUS))) return Optional.empty();
        var state = codec.decode(row.payload());
        var access = state.authorization().getAccessToken();
        if (access == null || state.online() == null || !sid.equals(state.online().getSid())) return Optional.empty();
        var facts = tx.readAccessFacts(digest(LedgerTokenKind.ACCESS, access.getToken().getTokenValue())).orElse(null);
        // 对实际 AT 联查出的同一根记录核对 Cookie 约束，防止前后两次读取使用不同代次。
        if (facts == null || !row.equals(facts.session()) || facts.context() == null
                || !facts.context().id().equals(rootId)
                || !appId.equals(facts.context().fields().get(LedgerField.APP_ID))
                || !sid.equals(facts.context().fields().get(LedgerField.CURRENT_SID))
                || !Long.toString(generation).equals(facts.context().fields().get(LedgerField.GENERATION))) return Optional.empty();
        return active(tx, row, facts.context(), facts.credential(), state, bffDeadline, cookie, bindingDigest).map(online -> state);
    }

    /** 内部查询仍必须返回当前权威会话，撤销事实不依赖清理任务执行。 */
    public Optional<OnlineToken> session(String sid) {
        return ledger.transaction(tx -> tx.read(LedgerTable.SESSION, sid, false).flatMap(row -> active(tx, row)));
    }

    /** 仅供受信任 BFF 提交前核对候选，不能用于资源认证。 */
    public Optional<OnlineToken> candidate(String sid, String accessToken) {
        return ledger.transaction(tx -> {
            LedgerEntry row = tx.read(LedgerTable.SESSION, sid, false).orElse(null);
            if (row == null || !readable(row, tx.now())) {
                log.debug("[SecurityLedger] candidate unavailable, rowPresent={}, lifecycle={}", row != null,
                        row == null ? null : row.fields().get(LedgerField.STATUS));
                return Optional.empty();
            }
            var state = codec.decode(row.payload());
            var at = state.authorization().getAccessToken();
            if (at == null || !at.isActive() || !at.getToken().getTokenValue().equals(accessToken) || state.online() == null)
                log.debug("[SecurityLedger] candidate rejected, accessPresent={}, invalidated={}, expired={}, beforeUse={}, matches={}, onlinePresent={}",
                        at != null, at != null && at.isInvalidated(), at != null && at.isExpired(), at != null && at.isBeforeUse(),
                        at != null && at.getToken().getTokenValue().equals(accessToken), state.online() != null);
            return at != null && at.isActive() && at.getToken().getTokenValue().equals(accessToken)
                    ? Optional.ofNullable(state.online()) : Optional.empty();
        });
    }

    /** 显式撤销是持久事务；重复清理旧 sid 不会关闭已替换的新会话。 */
    public boolean revoke(String sid) { return revoke(sid, com.ingot.framework.commons.model.security.SessionRevokeReason.ADMIN_REVOKE, null); }
    /** 显式撤销原因与审计事实在同一持久事务。 */
    public boolean revoke(String sid, com.ingot.framework.commons.model.security.SessionRevokeReason reason, Long actorId) {
        return revoke(sid, reason, actorId, null);
    }

    void revokeObserved(String sid, long version) {
        revoke(sid, com.ingot.framework.commons.model.security.SessionRevokeReason.ADMIN_REVOKE, null, version);
    }

    /** 按撤销锁序复核交付，拒绝使用后台线程之前看到的未交付快照关闭已交付结果。 */
    void expireUndelivered(JdbcSecurityLedger tx, LedgerEntry observed) {
        lockRevocationScopes(tx, observed);
        var root = tx.read(LedgerTable.CONTEXT, observed.fields().get(LedgerField.ROOT_ID), true).orElseThrow(this::invalid);
        if (!observed.id().equals(root.fields().get(LedgerField.CURRENT_SID))) return;
        var delivery = contextCodec.decode(root.payload());
        if (delivery.getDeliveredAt() == null && !delivery.getRecoveryExpiresAt().isAfter(tx.now()))
            revokeObserved(observed.id(), observed.version());
    }

    private void lockRevocationScopes(JdbcSecurityLedger tx, LedgerEntry observed) {
        for (String key : new TreeSet<>(scopes(codec.decode(observed.payload()).authorization()).keySet()))
            tx.read(LedgerTable.SCOPE, key, true).orElseThrow(this::invalid);
    }

    private boolean revoke(String sid, com.ingot.framework.commons.model.security.SessionRevokeReason reason,
            Long actorId, Long expectedVersion) {
        return ledger.transaction(tx -> {
            LedgerEntry observed = tx.read(LedgerTable.SESSION, sid, false).orElse(null);
            if (observed == null || (expectedVersion != null && observed.version() != expectedVersion)) return false;
            lockRevocationScopes(tx, observed);
            LedgerEntry root = tx.read(LedgerTable.CONTEXT, observed.fields().get(LedgerField.ROOT_ID), true).orElseThrow(this::invalid);
            LedgerEntry row = tx.read(LedgerTable.SESSION, sid, true).orElseThrow(this::invalid);
            if (expectedVersion != null && row.version() != expectedVersion) return false;
            boolean wasActive = LedgerLifecycle.ACTIVE.getValue().equals(row.fields().get(LedgerField.STATUS));
            retire(tx, row, LedgerLifecycle.REVOKED, reason, actorId);
            if (sid.equals(root.fields().get(LedgerField.CURRENT_SID))) updateStatus(tx, LedgerTable.CONTEXT, root, LedgerLifecycle.REVOKED.getValue());
            return wasActive;
        });
    }

    /**
     * 标准撤销只由已认证客户端和已登记凭据定位会话，不执行签发或验证旧密码证明。
     * <p>RT关闭固定sid族；AT失效自身，无其他有效AT/RT时关闭该sid释放名额。旧凭据不能影响替换后的身份。</p>
     * @param value 调用者持有的原始AT或RT，仅用于服务端摘要定位
     * @param registeredClientId 认证过滤链确定的注册客户端主键
     * @throws OAuth2AuthenticationException 已知凭据属于其他客户端时拒绝
     */
    public void revokeToken(String value, String registeredClientId) {
        ledger.transaction(tx -> {
            for (LedgerTokenKind kind : REVOCABLE_KINDS) {
                LedgerEntry credential = tx.read(LedgerTable.TOKEN, digest(kind, value), false).orElse(null);
                if (credential == null) continue;
                String sid = credential.fields().get(LedgerField.SID);
                LedgerEntry observed = tx.read(LedgerTable.SESSION, sid, false).orElse(null);
                if (observed == null) return null;
                var snapshot = codec.decode(observed.payload());
                if (!registeredClientId.equals(snapshot.authorization().getRegisteredClientId()))
                    throw new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_CLIENT);
                // 只锁定已有撤销范围，不验证或解除账号的凭据阻断/代次。
                for (String key : new TreeSet<>(scopes(snapshot.authorization()).keySet()))
                    tx.read(LedgerTable.SCOPE, key, true).orElseThrow(this::invalid);
                LedgerEntry root = tx.read(LedgerTable.CONTEXT, observed.fields().get(LedgerField.ROOT_ID), true).orElseThrow(this::invalid);
                LedgerEntry row = tx.read(LedgerTable.SESSION, sid, true).orElseThrow(this::invalid);
                credential = tx.read(LedgerTable.TOKEN, credential.id(), true).orElseThrow(this::invalid);
                if (kind == LedgerTokenKind.REFRESH) {
                    retire(tx, row, LedgerLifecycle.REVOKED, com.ingot.framework.commons.model.security.SessionRevokeReason.USER_LOGOUT, null);
                    if (sid.equals(root.fields().get(LedgerField.CURRENT_SID))
                            && !LedgerLifecycle.REVOKED.getValue().equals(root.fields().get(LedgerField.STATUS)))
                        updateStatus(tx, LedgerTable.CONTEXT, root, LedgerLifecycle.REVOKED.getValue());
                } else if (LedgerCredentialStatus.ACTIVE.getValue().equals(credential.fields().get(LedgerField.STATUS))
                        || LedgerCredentialStatus.PENDING.getValue().equals(credential.fields().get(LedgerField.STATUS))) {
                    updateStatus(tx, LedgerTable.TOKEN, credential, LedgerCredentialStatus.REVOKED.getValue());
                    var state = codec.decode(row.payload());
                    var current = state.authorization().getAccessToken();
                    if (current != null && value.equals(current.getToken().getTokenValue())) {
                        var changed = OAuth2Authorization.from(state.authorization()).invalidate(current.getToken()).build();
                        replace(tx, LedgerTable.SESSION, row, row.expiresAt(), codec.encode(changed, state.online()), row.fields());
                        row = tx.read(LedgerTable.SESSION, sid, true).orElseThrow(this::invalid);
                    }
                    if (!hasUsableCredentials(tx, sid)) {
                        retire(tx, row, LedgerLifecycle.REVOKED, com.ingot.framework.commons.model.security.SessionRevokeReason.USER_LOGOUT, null);
                        if (sid.equals(root.fields().get(LedgerField.CURRENT_SID))
                                && !LedgerLifecycle.REVOKED.getValue().equals(root.fields().get(LedgerField.STATUS)))
                            updateStatus(tx, LedgerTable.CONTEXT, root, LedgerLifecycle.REVOKED.getValue());
                    } else {
                        outbox(tx, row.fields().get(LedgerField.ROOT_ID), sid);
                    }
                }
                return null;
            }
            return null;
        });
    }

    private boolean hasUsableCredentials(JdbcSecurityLedger tx, String sid) {
        Instant now = tx.now();
        // root/session锁串行化同sid签发与消费；历史AT也可能有效，不能只查看当前授权快照。
        return all(tx, LedgerTable.TOKEN, Map.of(LedgerField.SID, sid)).stream()
                .filter(credential -> REVOCABLE_KINDS.stream().anyMatch(kind -> kind.getValue().equals(credential.fields().get(LedgerField.TOKEN_TYPE))))
                .anyMatch(credential -> alive(credential.expiresAt(), now)
                        && (LedgerCredentialStatus.ACTIVE.getValue().equals(credential.fields().get(LedgerField.STATUS))
                        || LedgerCredentialStatus.PENDING.getValue().equals(credential.fields().get(LedgerField.STATUS))));
    }

    /** 使用固定白名单条件读取候选在线记录，最终仍逐项核对 root 和撤销版本。 */
    public List<OnlineToken> sessions(Long tenantId, String clientId, Long userId) {
        var filters = new EnumMap<LedgerField, String>(LedgerField.class);
        filters.put(LedgerField.TENANT_ID, RedisKeyConstants.OnlineToken.indexTenantId(tenantId).toString());
        if (clientId != null) filters.put(LedgerField.CLIENT_ID, clientId);
        if (userId != null) filters.put(LedgerField.SUBJECT_ID, userId.toString());
        filters.put(LedgerField.STATUS, LedgerLifecycle.ACTIVE.getValue());
        return ledger.transaction(tx -> all(tx, LedgerTable.SESSION, filters).stream()
                .map(row -> active(tx, row)).flatMap(Optional::stream)
                .sorted(Comparator.comparing(OnlineToken::getIssuedAt).reversed()).toList());
    }

    /** 先推进范围撤销代次再枚举旧会话，不能漏掉与新建/刷新交错的旧身份。 */
    public List<OnlineToken> revokeUser(Long tenantId, String clientId, Long userId) {
        return revokeUser(tenantId, clientId, userId, com.ingot.framework.commons.model.security.SessionRevokeReason.ADMIN_REVOKE, null);
    }
    /** 账号范围撤销与每个已在线会话的审计事实同事务。 */
    public List<OnlineToken> revokeUser(Long tenantId, String clientId, Long userId,
            com.ingot.framework.commons.model.security.SessionRevokeReason reason, Long actorId) {
        if (userId == null) throw new IllegalArgumentException("A user scope is required");
        return ledger.transaction(tx -> {
            LedgerCredentialAdmission.invalidateCredentials(tx, userId);
            String tenant = RedisKeyConstants.OnlineToken.indexTenantId(tenantId).toString();
            String scopeId = tx.digest(clientId == null || clientId.isBlank() ? SCOPE_TENANT : SCOPE_CLIENT,
                    userId + ":" + tenant + (clientId == null || clientId.isBlank() ? "" : ":" + clientId));
            ensureScope(tx, scopeId, userId.toString());
            var scope = tx.read(LedgerTable.SCOPE, scopeId, true).orElseThrow(this::invalid);
            var changed = fields(scope);
            changed.put(LedgerField.SCOPE_EPOCH, Long.toString(Math.addExact(Long.parseLong(changed.get(LedgerField.SCOPE_EPOCH)), 1)));
            replace(tx, LedgerTable.SCOPE, scope, null, scope.payload(), changed);
            var filter = new EnumMap<LedgerField, String>(LedgerField.class);
            filter.put(LedgerField.SUBJECT_ID, userId.toString()); filter.put(LedgerField.TENANT_ID, tenant);
            filter.put(LedgerField.STATUS, LedgerLifecycle.ACTIVE.getValue());
            if (clientId != null && !clientId.isBlank()) filter.put(LedgerField.CLIENT_ID, clientId);
            var revoked = new ArrayList<OnlineToken>();
            for (LedgerEntry row : all(tx, LedgerTable.SESSION, filter)) {
                var value = codec.decode(row.payload()).online();
                if (value != null && alive(row.expiresAt(), tx.now())) revoked.add(value);
                retire(tx, row, LedgerLifecycle.REVOKED, reason, actorId);
            }
            return List.copyOf(revoked);
        });
    }

    /** BFF 激活前在事务外解析并发策略，不在持有会话行锁时进行远端调用。 */
    public SessionConcurrencyRule activationRule(String sid) {
        OnlineToken online = ledger.transaction(tx -> tx.read(LedgerTable.SESSION, sid, false)
                .map(row -> codec.decode(row.payload()).online()).orElseThrow(this::invalid));
        InUser user = user(online);
        return user == null ? SessionConcurrencyRule.unlimited() : policies.resolve(user);
    }

    /** 在调用方的账本事务内激活唯一候选；BFF 必须先完成来源/绑定/root 的 CAS 校验。 */
    public void activate(JdbcSecurityLedger tx, String sid, String rootId, long generation,
            Instant deadline, SessionConcurrencyRule rule) {
        activate(tx, sid, rootId, generation, deadline, rule, null);
    }

    /** 使用提交前重新解析的成员/部门生效；签名内的账号和租户不得改变。 */
    public void activate(JdbcSecurityLedger tx, String sid, String rootId, long generation,
            Instant deadline, SessionConcurrencyRule rule, OrganizationIdentity freshIdentity) {
        LedgerEntry row = tx.read(LedgerTable.SESSION, sid, true).orElseThrow(this::invalid);
        if (!LedgerLifecycle.PENDING.getValue().equals(row.fields().get(LedgerField.STATUS))
                || !rootId.equals(row.fields().get(LedgerField.ROOT_ID)) || !alive(deadline, tx.now())) throw invalid();
        var state = codec.decode(row.payload());
        InUser user = user(state.online());
        if (user == null) throw invalid();
        if (state.authorization().getAccessToken() == null
                || state.authorization().getAccessToken().getToken().getExpiresAt().isAfter(deadline)
                || (state.authorization().getRefreshToken() != null
                    && state.authorization().getRefreshToken().getToken().getExpiresAt().isAfter(deadline))) throw invalid();
        lockScopes(tx, scopes(state.authorization()));
        enforce(tx, user, sid, rule);
        var fields = fields(row);
        fields.put(LedgerField.STATUS, LedgerLifecycle.ACTIVE.getValue());
        fields.put(LedgerField.GENERATION, Long.toString(generation));
        fields.put(LedgerField.ABSOLUTE_EXPIRES_AT, deadline.toString());
        OnlineToken online = state.online();
        if (freshIdentity != null) {
            if (!online.getUserId().toString().equals(freshIdentity.context().accountId())
                    || !Objects.equals(online.getTenantId() == null ? null : online.getTenantId().toString(), freshIdentity.context().tenantId())) throw invalid();
            online.setAuthorizationContext(freshIdentity.context()); online.setPrincipalName(freshIdentity.username());
            online.setDeptIds(List.copyOf(freshIdentity.deptIds()));
        }
        online.setExpiresAt(earlier(online.getExpiresAt(), deadline));
        InUser actual = user(online);
        var authorization = OAuth2Authorization.from(state.authorization()).attribute(GENERATION, generation)
                .attribute(Principal.class.getName(), UsernamePasswordAuthenticationToken.authenticated(actual, null, actual.getAuthorities()))
                .attribute(AbsoluteTokenExpiry.ATTRIBUTE, deadline.getEpochSecond()).build();
        replace(tx, LedgerTable.SESSION, row, earlier(row.expiresAt(), deadline), codec.encode(authorization, online), fields);
        for (LedgerEntry credential : tx.find(LedgerTable.TOKEN, Map.of(LedgerField.SID, sid), QUERY_BATCH, true)) {
            if (LedgerCredentialStatus.PENDING.getValue().equals(credential.fields().get(LedgerField.STATUS))) {
                var changed = fields(credential); changed.put(LedgerField.STATUS, LedgerCredentialStatus.ACTIVE.getValue());
                changed.put(LedgerField.GENERATION, Long.toString(generation));
                replace(tx, LedgerTable.TOKEN, credential, earlier(credential.expiresAt(), deadline), credential.payload(), changed);
            }
        }
        outbox(tx, rootId, sid);
    }

    /** 调用方已锁定来源 root；退休来源立即阻断资源与 refresh，缓存清理可稍后补偿。 */
    public void retire(JdbcSecurityLedger tx, LedgerEntry row, LedgerLifecycle state) {
        retire(tx, row, state, com.ingot.framework.commons.model.security.SessionRevokeReason.ADMIN_REVOKE, null);
    }
    /** 仅活跃到撤销的首次转换登记一次审计，重复清理不重复产生事件。 */
    public void retire(JdbcSecurityLedger tx, LedgerEntry row, LedgerLifecycle state,
            com.ingot.framework.commons.model.security.SessionRevokeReason reason, Long actorId) {
        if (state != LedgerLifecycle.RETIRED && state != LedgerLifecycle.REVOKED) throw new IllegalArgumentException("Invalid terminal state");
        if (LedgerLifecycle.REVOKED.getValue().equals(row.fields().get(LedgerField.STATUS))
                || LedgerLifecycle.RETIRED.getValue().equals(row.fields().get(LedgerField.STATUS))) return;
        if (state == LedgerLifecycle.REVOKED && LedgerLifecycle.ACTIVE.getValue().equals(row.fields().get(LedgerField.STATUS)) && alive(row.expiresAt(), tx.now()))
            LedgerAuditOutbox.revoked(tx, codec.decode(row.payload()).online(), reason, actorId);
        updateStatus(tx, LedgerTable.SESSION, row, state.getValue());
        for (LedgerEntry credential : all(tx, LedgerTable.TOKEN, Map.of(LedgerField.SID, row.id()))) {
            if (!LedgerCredentialStatus.CONSUMED.getValue().equals(credential.fields().get(LedgerField.STATUS)))
                updateStatus(tx, LedgerTable.TOKEN, credential, LedgerCredentialStatus.REVOKED.getValue());
        }
        outbox(tx, row.fields().get(LedgerField.ROOT_ID), row.id());
    }

    /** BFF先按稳定顺序锁定来源和目标的全部撤销范围，再锁绑定/root/session。 */
    public void lockSessionScopes(JdbcSecurityLedger tx, List<String> sids) {
        var expected = new HashMap<String, Long>();
        // 所有派生操作统一先锁凭据代次，再锁正式范围、binding/root/session。
        for (String sid : sids.stream().filter(java.util.Objects::nonNull).sorted().toList()) {
            var row = tx.read(LedgerTable.SESSION, sid, false).orElseThrow(this::invalid);
            validateDerivation(tx, row);
        }
        for (String sid : sids) if (sid != null) {
            var row = tx.read(LedgerTable.SESSION, sid, false).orElseThrow(this::invalid);
            expected.putAll(scopes(codec.decode(row.payload()).authorization()));
        }
        lockScopes(tx, expected);
    }

    /** 资源读取仍保留既有租户撤销范围；签发、RT和切换必须再核对账号凭据代次。 */
    public void validateDerivation(String sid) {
        ledger.transaction(tx -> { validateDerivation(tx, tx.read(LedgerTable.SESSION, sid, false).orElseThrow(this::invalid)); return null; });
    }
    private void validateDerivation(JdbcSecurityLedger tx, LedgerEntry row) {
        validateDerivation(tx, codec.decode(row.payload()));
    }

    private void validateDerivation(JdbcSecurityLedger tx, LedgerAuthorizationCodec.State state) {
        Map<String, Long> proof = state.authorization().getAttribute(LedgerCredentialAdmission.PROOF_ATTRIBUTE);
        if (proof != null) {
            InUser account = user(state.online());
            // 授权码尚无OnlineToken，从已登记授权的可信principal核对账号证明；不在行锁内重新解析成员。
            if (account == null) {
                Authentication principal = state.authorization().getAttribute(Principal.class.getName());
                if (principal != null && principal.getPrincipal() instanceof InUser value) account = value;
            }
            LedgerCredentialAdmission.validate(tx, account, proof);
        }
    }

    private void save(JdbcSecurityLedger tx, OAuth2Authorization input, InUser user, SessionConcurrencyRule rule, LoginInfoExtractor.LoginInfo loginInfo,
                      LedgerPasswordGrace.Ticket ticket) {
        String sid = input.getId();
        LedgerEntry observed = tx.read(LedgerTable.SESSION, sid, false).orElse(null);
        var snapshot = observed == null ? null : codec.decode(observed.payload());
        if (user != null) {
            Map<String, Long> credentialProof = input.getAttribute(LedgerCredentialAdmission.PROOF_ATTRIBUTE);
            if (credentialProof == null && snapshot != null)
                credentialProof = snapshot.authorization().getAttribute(LedgerCredentialAdmission.PROOF_ATTRIBUTE);
            if (credentialProof == null) credentialProof = LedgerCredentialAdmission.currentProof();
            // RT、组织候选和首次签发都继承同一凭据证明；账号变更不能被迟到worker越过。
            if (org.springframework.web.context.request.RequestContextHolder.getRequestAttributes() != null || credentialProof != null) {
                LedgerCredentialAdmission.validate(tx, user, credentialProof);
                input = OAuth2Authorization.from(input).attribute(LedgerCredentialAdmission.PROOF_ATTRIBUTE, credentialProof).build();
            }
            Object grant = LedgerCredentialAdmission.requestAttribute(LedgerCredentialAdmission.GRANT_ATTRIBUTE);
            if (observed == null && input.getToken(OAuth2AuthorizationCode.class) != null && grant instanceof String id)
                LedgerPreAuthorizationSessions.consume(tx, id, sid);
        }
        Map<String, Long> expectedScopes = snapshot == null ? captureScopes(tx, user) : scopes(snapshot.authorization());
        lockScopes(tx, expectedScopes);
        String rootId = observed == null ? input.getAttribute(ROOT) : observed.fields().get(LedgerField.ROOT_ID);
        boolean existingRoot = rootId != null;
        if (rootId == null) rootId = UUID.randomUUID().toString();
        LedgerEntry root = tx.read(LedgerTable.CONTEXT, rootId, true).orElse(null);
        LedgerEntry previous = tx.read(LedgerTable.SESSION, sid, true).orElse(null);
        Long expectedVersion = input.getAttribute(VERSION);
        if (previous != null && (expectedVersion == null || expectedVersion != previous.version() || !readable(previous, tx.now()))) throw invalid();
        if (previous == null && expectedVersion != null) throw invalid();
        if (existingRoot && root == null) throw invalid();
        if (root != null && !readable(root, tx.now())) throw invalid();
        boolean hasAccess = input.getAccessToken() != null;
        var client = clients.findById(input.getRegisteredClientId());
        if (client == null) throw invalid();
        if (bffClients.contains(client.getClientId()) && (previous == null || LedgerLifecycle.PENDING.getValue().equals(previous.fields().get(LedgerField.STATUS)))
                && input.getAttribute(ISSUANCE_FENCE) == null) input = bindInitialBffOperation(tx, input, client.getClientId());
        if (root != null && (!client.getClientId().equals(root.fields().get(LedgerField.CLIENT_ID))
                || (user != null && !user.getId().toString().equals(root.fields().get(LedgerField.SUBJECT_ID))))) throw invalid();
        boolean pending = bffClients.contains(client.getClientId()) || input.getAttribute(OPERATION) != null || !hasAccess;
        long generation = previous == null ? number(input.getAttribute(GENERATION), INITIAL_GENERATION)
                : Long.parseLong(previous.fields().get(LedgerField.GENERATION));
        if (previous == null && root != null && input.getAttribute(OPERATION) != null
                && generation != Math.addExact(Long.parseLong(root.fields().get(LedgerField.GENERATION)), 1)) throw invalid();
        if (root != null && LedgerLifecycle.ACTIVE.getValue().equals(root.fields().get(LedgerField.STATUS))
                && previous != null && !sid.equals(root.fields().get(LedgerField.CURRENT_SID))) throw invalid();
        // 已激活 BFF 的 refresh 仍属于同一有效会话，不退回候选状态。
        if (previous != null && LedgerLifecycle.ACTIVE.getValue().equals(previous.fields().get(LedgerField.STATUS))) pending = false;
        Instant deadline = absolute(input);
        if (root != null && root.fields().containsKey(LedgerField.ABSOLUTE_EXPIRES_AT)) deadline = earlier(deadline, Instant.parse(root.fields().get(LedgerField.ABSOLUTE_EXPIRES_AT)));
        Instant expires = expiry(input);
        if (!alive(expires, tx.now()) || (deadline != null && !alive(deadline, tx.now()))) throw invalid();
        if (input.getAccessToken() != null && deadline != null && input.getAccessToken().getToken().getExpiresAt().isAfter(deadline)) throw invalid();
        if (input.getRefreshToken() != null && deadline != null && input.getRefreshToken().getToken().getExpiresAt().isAfter(deadline)) throw invalid();
        expires = earlier(expires, deadline);
        var builder = OAuth2Authorization.from(input).attribute(ROOT, rootId).attribute(GENERATION, generation)
                .attribute(SCOPES, new HashMap<>(expectedScopes));
        if (deadline != null) builder.attribute(AbsoluteTokenExpiry.ATTRIBUTE, deadline.getEpochSecond());
        OAuth2Authorization authorization = builder.build();
        // 锁定重读后只有完整行一致才复用，同一 sid 的不同版本必须重新解码。
        var locked = previous == null ? null : previous.equals(observed) ? snapshot : codec.decode(previous.payload());
        OnlineToken oldOnline = locked == null ? null : locked.online();
        OnlineToken online = user == null || !hasAccess ? null : online(user, authorization, oldOnline, expires, loginInfo);
        if (!pending && (previous == null || !LedgerLifecycle.ACTIVE.getValue().equals(previous.fields().get(LedgerField.STATUS)))) {
            enforce(tx, user, sid, rule);
            LedgerPasswordGrace.activate(tx, input.getAttribute(LedgerCredentialAdmission.WINDOW), ticket,
                    rootId, previous == null ? -1 : previous.version());
        }
        var fields = new EnumMap<LedgerField, String>(LedgerField.class);
        fields.put(LedgerField.ROOT_ID, rootId); fields.put(LedgerField.CLIENT_ID, client.getClientId());
        fields.put(LedgerField.GENERATION, Long.toString(generation));
        fields.put(LedgerField.CREDENTIAL_VERSION, Long.toString(previous == null ? 0 : previous.version() + 1));
        fields.put(LedgerField.STATUS, pending ? LedgerLifecycle.PENDING.getValue() : LedgerLifecycle.ACTIVE.getValue());
        if (user != null) { fields.put(LedgerField.SUBJECT_ID, user.getId().toString()); fields.put(LedgerField.TENANT_ID, RedisKeyConstants.OnlineToken.indexTenantId(user.getTenantId()).toString()); }
        if (deadline != null) fields.put(LedgerField.ABSOLUTE_EXPIRES_AT, deadline.toString());
        String payload = codec.encode(authorization, online);
        if (previous == null) {
            if (!tx.insert(LedgerTable.SESSION, new LedgerEntry(sid, 0, expires, payload, fields))) throw invalid();
        } else replace(tx, LedgerTable.SESSION, previous, expires, payload, fields);
        if (root == null || !LedgerLifecycle.ACTIVE.getValue().equals(root.fields().get(LedgerField.STATUS)) || !pending) {
            var rootFields = root == null ? new EnumMap<LedgerField, String>(LedgerField.class) : fields(root);
            rootFields.put(LedgerField.CLIENT_ID, client.getClientId());
            rootFields.put(LedgerField.CURRENT_SID, sid); rootFields.put(LedgerField.GENERATION, Long.toString(generation));
            rootFields.put(LedgerField.STATUS, pending ? LedgerLifecycle.PENDING.getValue() : LedgerLifecycle.ACTIVE.getValue());
            if (user != null) rootFields.put(LedgerField.SUBJECT_ID, user.getId().toString());
            if (deadline != null) rootFields.put(LedgerField.ABSOLUTE_EXPIRES_AT, deadline.toString());
            if (root == null) {
                if (!tx.insert(LedgerTable.CONTEXT, new LedgerEntry(rootId, 0, expires, EMPTY, rootFields))) throw invalid();
            } else replace(tx, LedgerTable.CONTEXT, root, expires, root.payload(), rootFields);
        }
        if (locked != null) consumeReplacedCredentials(tx, locked.authorization(), authorization);
        registerCredentials(tx, authorization, rootId, generation, pending);
        if (hasAccess && authorization.getAttribute(ISSUANCE_FENCE) != null) registerCandidate(tx, authorization, deadline);
        else if (bffClients.contains(client.getClientId()) && pending) registerInitialBffCandidate(tx, authorization, deadline);
        outbox(tx, rootId, sid);
    }

    private void registerCandidate(JdbcSecurityLedger tx, OAuth2Authorization authorization, Instant deadline) {
        String id = authorization.getAttribute(OPERATION);
        Number fence = authorization.getAttribute(ISSUANCE_FENCE);
        LedgerEntry operation = tx.read(LedgerTable.OPERATION, id, true).orElseThrow(this::invalid);
        if (!Long.toString(fence.longValue()).equals(operation.fields().get(LedgerField.LEASE_FENCE))
                || !BffLoginStage.AUTHENTICATING.getValue().equals(operation.fields().get(LedgerField.STATUS))
                || !authorization.getId().equals(operation.fields().get(LedgerField.RESULT_SID))
                || !alive(operation.expiresAt(), tx.now())
                || !alive(Instant.parse(operation.fields().get(LedgerField.LEASE_UNTIL)), tx.now())) throw invalid();
        var data = operationCodec.decode(operation.payload());
        Number generation = authorization.getAttribute(GENERATION);
        if (data.getIssued() != null || deadline == null || !data.getSourceRootId().equals(authorization.getAttribute(ROOT))
                || generation == null || generation.longValue() != Math.addExact(data.getSourceGeneration(), 1)) throw invalid();
        data.setIssued(new IssuedOrganizationSession(authorization.getId(), authorization.getAccessToken().getToken().getTokenValue(),
                authorization.getRefreshToken() == null ? null : authorization.getRefreshToken().getToken().getTokenValue(), deadline));
        var fields = fields(operation); fields.put(LedgerField.STATUS, BffLoginStage.COMMITTING.getValue());
        replace(tx, LedgerTable.OPERATION, operation, operation.expiresAt(), operationCodec.encode(data), fields);
    }

    private Optional<OnlineToken> active(JdbcSecurityLedger tx, LedgerEntry row) {
        return activeSession(tx, row, null, null);
    }

    private Optional<OnlineToken> activeSession(JdbcSecurityLedger tx, LedgerEntry row,
                                                LedgerAuthorizationCodec.State decoded, Instant refreshDeadline) {
        if (!LedgerLifecycle.ACTIVE.getValue().equals(row.fields().get(LedgerField.STATUS))) return Optional.empty();
        LedgerEntry root = tx.read(LedgerTable.CONTEXT, row.fields().get(LedgerField.ROOT_ID), false).orElse(null);
        return active(tx, row, root, null, decoded, refreshDeadline, null, null);
    }

    private Optional<OnlineToken> active(JdbcSecurityLedger tx, LedgerEntry row, LedgerEntry root, LedgerEntry credential) {
        return active(tx, row, root, credential, null, null, null, null);
    }

    private Optional<OnlineToken> active(JdbcSecurityLedger tx, LedgerEntry row, LedgerEntry root,
                                         LedgerEntry credential, LedgerAuthorizationCodec.State decoded,
                                         Instant additionalDeadline, BffSession cookie, String bindingDigest) {
        if (!LedgerLifecycle.ACTIVE.getValue().equals(row.fields().get(LedgerField.STATUS))) return Optional.empty();
        String generation = row.fields().get(LedgerField.GENERATION);
        if (root == null || !LedgerLifecycle.ACTIVE.getValue().equals(root.fields().get(LedgerField.STATUS))
                || !root.id().equals(row.fields().get(LedgerField.ROOT_ID))
                || !row.id().equals(root.fields().get(LedgerField.CURRENT_SID))
                || generation == null || !generation.equals(root.fields().get(LedgerField.GENERATION))) return Optional.empty();
        if (credential != null && (!LedgerCredentialStatus.ACTIVE.getValue().equals(credential.fields().get(LedgerField.STATUS))
                || !LedgerTokenKind.matchesAccess(credential, row.id(), root.id(), generation))) return Optional.empty();
        var state = decoded == null ? codec.decode(row.payload()) : decoded;
        var expected = scopes(state.authorization());
        var actual = tx.readMany(LedgerTable.SCOPE, expected.keySet());
        for (var scope : expected.entrySet()) {
            LedgerEntry current = actual.get(scope.getKey());
            if (current == null || !Long.toString(scope.getValue()).equals(current.fields().get(LedgerField.SCOPE_EPOCH))
                    || !LedgerScopeStatus.ACTIVE.getValue().equals(current.fields().get(LedgerField.STATUS))) return Optional.empty();
        }
        Instant now = tx.now();
        if (!alive(row.expiresAt(), now) || !alive(root.expiresAt(), now)
                || (additionalDeadline != null && !alive(additionalDeadline, now))
                || (credential != null && !alive(credential.expiresAt(), now))) return Optional.empty();
        if (root.fields().containsKey(LedgerField.APP_ID)) {
            var delivery = contextCodec.decode(root.payload());
            if (cookie != null && (!cookie.getTransactionId().equals(delivery.getOperationId())
                    || !cookie.getAppId().equals(delivery.getAppId())
                    || !bindingDigest.equals(delivery.getBindingDigest())
                    || cookie.getBindingEpoch() != delivery.getBindingEpoch())) return Optional.empty();
            if (delivery.getDeliveredAt() == null && !alive(delivery.getRecoveryExpiresAt(), now)) return Optional.empty();
            if (state.online() != null && delivery.getDeliveredAt() != null
                    && delivery.getAppId().equals(root.fields().get(LedgerField.APP_ID))) {
                state.online().setSessionBinding(new com.ingot.framework.commons.model.bff.FileSession.Binding(
                        delivery.getAppId(), root.fields().get(LedgerField.GENERATION),
                        com.ingot.framework.commons.constants.BffConstants.APP_TENANT.equals(delivery.getAppId())
                                ? delivery.getOperationId() : null));
            }
        }
        return Optional.ofNullable(state.online());
    }

    private OAuth2Authorization view(JdbcSecurityLedger tx, LedgerEntry row, LedgerAuthorizationCodec.State decoded) {
        var authorization = decoded.authorization();
        var builder = OAuth2Authorization.from(authorization).attribute(VERSION, row.version())
                .attributes(attributes -> attributes.remove(ISSUANCE_FENCE));
        var client = clients.findById(authorization.getRegisteredClientId());
        if (client != null && bffClients.contains(client.getClientId()) && authorization.getAccessToken() == null
                && LedgerLifecycle.PENDING.getValue().equals(row.fields().get(LedgerField.STATUS))) {
            String id = authorization.getAttribute(OPERATION);
            var operation = tx.read(LedgerTable.OPERATION, id, false).orElseThrow(this::invalid);
            var data = operationCodec.decode(operation.payload());
            validateInitialBffOperation(tx, operation, data, client.getClientId());
            if (data.getSessionTtlSeconds() < 1) throw invalid();
            Instant deadline = tx.now().plusSeconds(data.getSessionTtlSeconds());
            // BFF先登记会话意图再换码；网络/排队时间不能使新token晚于已固定的Cookie截止。
            if (data.getSessionJson() != null) {
                BffSession registered = bffCodec.decode(data.getSessionJson(), BffSession.class);
                deadline = earlier(deadline, Instant.ofEpochSecond(registered.getExpiresAt()));
            }
            Instant old = absolute(authorization);
            if (old != null) deadline = earlier(deadline, old);
            builder.attribute(AbsoluteTokenExpiry.ATTRIBUTE, deadline.getEpochSecond());
        }
        return builder.build();
    }

    private OAuth2Authorization bindInitialBffOperation(JdbcSecurityLedger tx, OAuth2Authorization input, String clientId) {
        String operationId = input.getAttribute(OPERATION);
        if (operationId == null) {
            OAuth2AuthorizationRequest request = input.getAttribute(OAuth2AuthorizationRequest.class.getName());
            String state = request == null ? input.getAttribute(OAuth2ParameterNames.STATE) : request.getState();
            if (state == null) throw invalid();
            var index = tx.read(LedgerTable.TOKEN, tx.digest(LedgerTokenKind.BFF_STATE.getValue(), state), false).orElseThrow(this::invalid);
            if (!index.expiresAt().isAfter(tx.now())) throw invalid();
            operationId = index.payload();
        }
        var operation = tx.read(LedgerTable.OPERATION, operationId, false).orElseThrow(this::invalid);
        var data = operationCodec.decode(operation.payload());
        validateInitialBffOperation(tx, operation, data, clientId);
        return OAuth2Authorization.from(input).attribute(OPERATION, operationId).build();
    }
    private void validateInitialBffOperation(JdbcSecurityLedger tx, LedgerEntry operation, LedgerOperationData data, String clientId) {
        if (!clientId.equals(operation.fields().get(LedgerField.CLIENT_ID)) || !operation.expiresAt().isAfter(tx.now())
                || BffLoginStage.FAILED.getValue().equals(operation.fields().get(LedgerField.STATUS))
                || BffLoginStage.EXPIRED.getValue().equals(operation.fields().get(LedgerField.STATUS))
                || BffLoginStage.COMPLETED.getValue().equals(operation.fields().get(LedgerField.STATUS))
                || data.getTransactionJson() == null) throw invalid();
        var value = bffCodec.decode(data.getTransactionJson(), LoginTransaction.class);
        if (value.getKind() != BffTransactionKind.LOGIN) throw invalid();
        var binding = tx.read(LedgerTable.BINDING, operation.fields().get(LedgerField.BINDING_DIGEST), false).orElseThrow(this::invalid);
        if (!binding.expiresAt().isAfter(tx.now()) || !Long.toString(data.getSourceBindingEpoch()).equals(binding.fields().get(LedgerField.SLOT_EPOCH))
                || !Objects.equals(binding.fields().get(LedgerField.CURRENT_CONTEXT), data.getSourceRootId())) throw invalid();
        if (data.getSourceRootId() != null) {
            var root = tx.read(LedgerTable.CONTEXT, data.getSourceRootId(), false).orElseThrow(this::invalid);
            if (!Long.toString(data.getSourceGeneration()).equals(root.fields().get(LedgerField.GENERATION))) throw invalid();
        }
    }
    private void registerInitialBffCandidate(JdbcSecurityLedger tx, OAuth2Authorization authorization, Instant deadline) {
        String id = authorization.getAttribute(OPERATION);
        var operation = tx.read(LedgerTable.OPERATION, id, true).orElseThrow(this::invalid);
        var data = operationCodec.decode(operation.payload());
        var client = clients.findById(authorization.getRegisteredClientId());
        validateInitialBffOperation(tx, operation, data, client.getClientId());
        String prior = operation.fields().get(LedgerField.RESULT_SID);
        if (prior != null && !prior.equals(authorization.getId())) throw invalid();
        var fields = fields(operation); fields.put(LedgerField.RESULT_SID, authorization.getId());
        if (authorization.getAccessToken() != null) {
            String access = authorization.getAccessToken().getToken().getTokenValue();
            if (deadline == null || (data.getIssued() != null && !data.getIssued().accessToken().equals(access))) throw invalid();
            data.setIssued(new IssuedOrganizationSession(authorization.getId(), access,
                    authorization.getRefreshToken() == null ? null : authorization.getRefreshToken().getToken().getTokenValue(), deadline));
            fields.put(LedgerField.STATUS, BffLoginStage.COMMITTING.getValue());
        }
        replace(tx, LedgerTable.OPERATION, operation, operation.expiresAt(), operationCodec.encode(data), fields);
    }
    private InUser resolveUser(OAuth2Authorization authorization) {
        Authentication principal = authorization.getAttribute(Principal.class.getName());
        if (principal == null || !(principal.getPrincipal() instanceof InUser user)) return null;
        if (principal instanceof OAuth2PreAuthorizationCodeRequestAuthenticationToken pre) {
            Object tenant = pre.getAdditionalParameters().get(InOAuth2ParameterNames.TENANT);
            return binder.resolveForIssuance(user, tenant == null ? null : Long.valueOf(tenant.toString()));
        }
        return user;
    }
    private OnlineToken online(InUser user, OAuth2Authorization authorization, OnlineToken old, Instant expires, LoginInfoExtractor.LoginInfo info) {
        var claims = authorization.getAccessToken().getClaims();
        Object jti = claims == null ? null : claims.get(JwtClaimNames.JTI);
        return OnlineToken.builder().sid(authorization.getId()).jti(jti == null ? null : jti.toString())
                .userId(user.getId()).tenantId(user.getTenantId()).authorizationContext(user.getAuthorizationContext())
                .principalName(user.getUsername()).clientId(user.getClientId()).authType(user.getTokenAuthType()).userType(user.getUserType())
                .authorities(new HashSet<>(InAuthorityUtils.authorityListToSet(user.getAuthorities(), RedisKeyConstants.OnlineToken.indexTenantId(user.getTenantId()))))
                .deptIds(user.getDeptIds() == null ? List.of() : List.copyOf(user.getDeptIds())).expiresAt(expires)
                .issuedAt(old == null ? authorization.getAccessToken().getToken().getIssuedAt() : old.getIssuedAt()).lastAccessAt(Instant.now())
                .ipAddress(old == null ? info.getIpAddress() : old.getIpAddress()).userAgent(old == null ? info.getUserAgent() : old.getUserAgent())
                .deviceType(old == null ? info.getDeviceType() : old.getDeviceType()).os(old == null ? info.getOs() : old.getOs())
                .browser(old == null ? info.getBrowser() : old.getBrowser()).location(old == null ? info.getLocation() : old.getLocation()).build();
    }
    private Map<String, Long> captureScopes(JdbcSecurityLedger tx, InUser user) {
        if (user == null) return Map.of();
        String subject = user.getUserType() + ":" + user.getId();
        String tenant = RedisKeyConstants.OnlineToken.indexTenantId(user.getTenantId()).toString();
        var keys = new TreeSet<>(List.of(tx.digest(SCOPE_ACCOUNT, subject), tx.digest(SCOPE_TENANT, user.getId() + ":" + tenant),
                tx.digest(SCOPE_CLIENT, user.getId() + ":" + tenant + ":" + user.getClientId())));
        var result = new HashMap<String, Long>();
        for (String key : keys) {
            ensureScope(tx, key, user.getId().toString());
            var row = tx.read(LedgerTable.SCOPE, key, true).orElseThrow(this::invalid);
            if (!LedgerScopeStatus.ACTIVE.getValue().equals(row.fields().get(LedgerField.STATUS))) throw invalid();
            result.put(key, Long.valueOf(row.fields().get(LedgerField.SCOPE_EPOCH)));
        }
        return result;
    }
    private InUser user(OnlineToken online) {
        if (online == null) return null;
        return InUser.stateless(online.getUserId(), online.getTenantId(), online.getClientId(), online.getAuthType(),
                online.getUserType(), online.getPrincipalName(), List.of(), online.getDeptIds(), Map.of())
                .toBuilder().authorizationContext(online.getAuthorizationContext()).build();
    }
    private void lockScopes(JdbcSecurityLedger tx, Map<String, Long> expected) {
        for (String key : new TreeSet<>(expected.keySet())) {
            LedgerEntry row = tx.read(LedgerTable.SCOPE, key, true).orElseThrow(this::invalid);
            if (!LedgerScopeStatus.ACTIVE.getValue().equals(row.fields().get(LedgerField.STATUS))
                    || !Long.toString(expected.get(key)).equals(row.fields().get(LedgerField.SCOPE_EPOCH))) throw invalid();
        }
    }
    private void ensureScope(JdbcSecurityLedger tx, String key, String userId) {
        if (tx.read(LedgerTable.SCOPE, key, true).isEmpty())
            tx.insert(LedgerTable.SCOPE, new LedgerEntry(key, 0, null, EMPTY, Map.of(LedgerField.SCOPE_EPOCH, "0",
                    LedgerField.STATUS, LedgerScopeStatus.ACTIVE.getValue(), LedgerField.SUBJECT_ID, userId)));
    }
    private Map<String, Long> scopes(OAuth2Authorization authorization) {
        Map<String, Long> result = authorization.getAttribute(SCOPES);
        return result == null ? Map.of() : result;
    }
    private void enforce(JdbcSecurityLedger tx, InUser user, String sid, SessionConcurrencyRule rule) {
        if (user == null) return;
        int maximum = rule.adminForbidConcurrent() && UserTypeEnum.getEnum(user.getUserType()) == UserTypeEnum.ADMIN ? 1
                : rule.maxSessions() == 0 && TokenAuthTypeEnum.getEnum(user.getTokenAuthType()) == TokenAuthTypeEnum.UNIQUE ? 1 : rule.maxSessions();
        if (maximum <= 0) return;
        var others = tx.find(LedgerTable.SESSION, Map.of(LedgerField.SUBJECT_ID, user.getId().toString(),
                LedgerField.TENANT_ID, RedisKeyConstants.OnlineToken.indexTenantId(user.getTenantId()).toString(),
                LedgerField.CLIENT_ID, user.getClientId(), LedgerField.STATUS, LedgerLifecycle.ACTIVE.getValue()), QUERY_BATCH, false)
                .stream().filter(row -> !row.id().equals(sid) && active(tx, row).isPresent())
                .sorted(Comparator.comparing(row -> codec.decode(row.payload()).online().getIssuedAt())).toList();
        if (others.size() < maximum) return;
        switch (rule.overflow()) {
            case REJECT -> throw new OAuth2AuthenticationException(new OAuth2Error(OAuth2ErrorCodesExtension.CONCURRENT_SESSION_LIMIT.getCode()));
            case KICK_ALL -> others.forEach(row -> retire(tx, row, LedgerLifecycle.REVOKED, com.ingot.framework.commons.model.security.SessionRevokeReason.CONCURRENT_KICKOUT, null));
            case KICK_OLDEST -> others.subList(0, others.size() - maximum + 1).forEach(row -> retire(tx, row, LedgerLifecycle.REVOKED, com.ingot.framework.commons.model.security.SessionRevokeReason.CONCURRENT_KICKOUT, null));
        }
    }
    private void consumeReplacedCredentials(JdbcSecurityLedger tx, OAuth2Authorization previous, OAuth2Authorization next) {
        for (LedgerTokenKind kind : new LedgerTokenKind[]{LedgerTokenKind.REFRESH, LedgerTokenKind.CODE, LedgerTokenKind.DEVICE_CODE, LedgerTokenKind.USER_CODE}) {
            var before = token(previous, kind); var after = token(next, kind);
            if (before != null && (after == null || !after.isActive() || !before.getToken().getTokenValue().equals(after.getToken().getTokenValue()))) {
                LedgerEntry row = tx.read(LedgerTable.TOKEN, digest(kind, before.getToken().getTokenValue()), true).orElse(null);
                if (row != null) updateStatus(tx, LedgerTable.TOKEN, row, LedgerCredentialStatus.CONSUMED.getValue());
            }
        }
    }
    private void registerCredentials(JdbcSecurityLedger tx, OAuth2Authorization authorization, String root, long generation, boolean pending) {
        for (LedgerTokenKind kind : LedgerTokenKind.values()) {
            if (kind == LedgerTokenKind.BFF_STATE || kind == LedgerTokenKind.STATE) continue;
            var value = token(authorization, kind);
            if (value == null) continue;
            String id = digest(kind, value.getToken().getTokenValue());
            LedgerEntry existing = tx.read(LedgerTable.TOKEN, id, true).orElse(null);
            var status = !value.isActive() ? LedgerCredentialStatus.CONSUMED : pending ? LedgerCredentialStatus.PENDING : LedgerCredentialStatus.ACTIVE;
            if (existing != null) {
                if (LedgerCredentialStatus.CONSUMED.getValue().equals(existing.fields().get(LedgerField.STATUS)) && value.isActive()) throw invalid();
                if (!status.getValue().equals(existing.fields().get(LedgerField.STATUS))) updateStatus(tx, LedgerTable.TOKEN, existing, status.getValue());
                continue;
            }
            var fields = Map.of(LedgerField.ROOT_ID, root, LedgerField.SID, authorization.getId(), LedgerField.FAMILY_ID, authorization.getId(),
                    LedgerField.TOKEN_TYPE, kind.getValue(), LedgerField.GENERATION, Long.toString(generation), LedgerField.STATUS, status.getValue());
            if (!tx.insert(LedgerTable.TOKEN, new LedgerEntry(id, 0, value.getToken().getExpiresAt(), EMPTY, fields))) throw invalid();
        }
        String state = authorization.getAttribute(OAuth2ParameterNames.STATE);
        OAuth2AuthorizationRequest request = authorization.getAttribute(OAuth2AuthorizationRequest.class.getName());
        if (state == null && request != null) state = request.getState();
        if (state != null && !state.isBlank()) {
            String id = digest(LedgerTokenKind.STATE, state);
            if (tx.read(LedgerTable.TOKEN, id, false).isEmpty()) tx.insert(LedgerTable.TOKEN,
                    new LedgerEntry(id, 0, earlier(expiry(authorization), tx.now().plusSeconds(STATE_INDEX_SECONDS)), EMPTY,
                            Map.of(LedgerField.SID, authorization.getId(), LedgerField.ROOT_ID, root,
                                    LedgerField.TOKEN_TYPE, LedgerTokenKind.STATE.getValue(), LedgerField.STATUS, LedgerCredentialStatus.ACTIVE.getValue())));
        }
    }
    private OAuth2Authorization.Token<?> token(OAuth2Authorization authorization, LedgerTokenKind kind) {
        return switch (kind) {
            case ACCESS -> authorization.getAccessToken(); case REFRESH -> authorization.getRefreshToken();
            case CODE -> authorization.getToken(OAuth2AuthorizationCode.class); case ID_TOKEN -> authorization.getToken(OidcIdToken.class);
            case DEVICE_CODE -> authorization.getToken(OAuth2DeviceCode.class); case USER_CODE -> authorization.getToken(OAuth2UserCode.class);
            case STATE, BFF_STATE, BFF_COOKIE, PREAUTH_SESSION -> null;
        };
    }
    private List<LedgerTokenKind> tokenKinds(OAuth2TokenType type) {
        if (type == null) return Arrays.stream(LedgerTokenKind.values()).filter(kind -> kind != LedgerTokenKind.BFF_STATE && kind != LedgerTokenKind.BFF_COOKIE && kind != LedgerTokenKind.PREAUTH_SESSION).toList();
        return Arrays.stream(LedgerTokenKind.values()).filter(kind -> kind.getValue().equals(type.getValue()) && kind != LedgerTokenKind.BFF_STATE && kind != LedgerTokenKind.BFF_COOKIE && kind != LedgerTokenKind.PREAUTH_SESSION).toList();
    }
    private String digest(LedgerTokenKind kind, String value) { return ledger.digest(kind.getValue(), value); }
    private Instant expiry(OAuth2Authorization authorization) {
        return Arrays.stream(LedgerTokenKind.values()).map(kind -> token(authorization, kind)).filter(Objects::nonNull)
                .filter(OAuth2Authorization.Token::isActive).map(value -> value.getToken().getExpiresAt()).filter(Objects::nonNull).max(Comparator.naturalOrder()).orElseThrow(this::invalid);
    }
    private Instant absolute(OAuth2Authorization authorization) {
        Number value = authorization.getAttribute(AbsoluteTokenExpiry.ATTRIBUTE);
        return value == null ? null : Instant.ofEpochSecond(value.longValue());
    }
    private boolean readable(LedgerEntry row, Instant now) {
        String state = row.fields().get(LedgerField.STATUS);
        return (LedgerLifecycle.PENDING.getValue().equals(state) || LedgerLifecycle.ACTIVE.getValue().equals(state)) && alive(row.expiresAt(), now);
    }
    private boolean credentialReadable(LedgerEntry row, Instant now) {
        String state = row.fields().get(LedgerField.STATUS);
        return (LedgerCredentialStatus.PENDING.getValue().equals(state) || LedgerCredentialStatus.ACTIVE.getValue().equals(state)) && alive(row.expiresAt(), now);
    }
    private boolean alive(Instant value, Instant now) { return value != null && value.isAfter(now); }
    private Instant earlier(Instant first, Instant second) { return first == null ? second : second == null || first.isBefore(second) ? first : second; }
    private long number(Number value, long fallback) { return value == null ? fallback : value.longValue(); }
    private EnumMap<LedgerField, String> fields(LedgerEntry row) { var result = new EnumMap<LedgerField, String>(LedgerField.class); result.putAll(row.fields()); return result; }
    private void replace(JdbcSecurityLedger tx, LedgerTable table, LedgerEntry old, Instant expiry, String payload, Map<LedgerField, String> fields) {
        if (!tx.compareAndSet(table, old.version(), new LedgerEntry(old.id(), old.version() + 1, expiry, payload, fields))) throw invalid();
    }
    private void updateStatus(JdbcSecurityLedger tx, LedgerTable table, LedgerEntry old, String status) {
        var fields = fields(old); fields.put(LedgerField.STATUS, status); replace(tx, table, old, old.expiresAt(), old.payload(), fields);
    }
    private void outbox(JdbcSecurityLedger tx, String root, String sid) {
        tx.insert(LedgerTable.OUTBOX, new LedgerEntry(UUID.randomUUID().toString(), 0, null, sid,
                Map.of(LedgerField.ROOT_ID, root, LedgerField.STATUS, LedgerOutboxStatus.PENDING.getValue(), LedgerField.ATTEMPTS, "0", LedgerField.LEASE_FENCE, "0", LedgerField.AVAILABLE_AT, tx.now().toString())));
    }
    private List<LedgerEntry> all(JdbcSecurityLedger tx, LedgerTable table, Map<LedgerField, String> filter) {
        var result = new ArrayList<LedgerEntry>();
        String cursor = null;
        while (true) {
            var page = tx.findAfter(table, filter, cursor, QUERY_BATCH, false);
            result.addAll(page);
            if (page.size() < QUERY_BATCH) return result;
            cursor = page.getLast().id();
        }
    }
    private OAuth2AuthenticationException invalid() { return new OAuth2AuthenticationException(OAuth2ErrorCodes.INVALID_GRANT); }
}
