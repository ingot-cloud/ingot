package com.ingot.cloud.bff.service;

import java.time.Clock;
import java.util.regex.Pattern;
import com.ingot.cloud.auth.api.rpc.RemoteBffLedgerService;
import com.ingot.cloud.bff.config.BffProperties;
import com.ingot.cloud.bff.error.BffAuthException;
import com.ingot.framework.commons.constants.BffConstants;
import com.ingot.framework.commons.constants.HeaderConstants;
import com.ingot.framework.commons.model.bff.*;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.BeanUtils;
import org.springframework.http.HttpHeaders;
import org.springframework.stereotype.Service;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * <p>Auth持久账本的BFF适配器；本地和Redis都不保留身份权威副本。</p>
 * @author jy
 * @since 1.0.0
 */
@Service
@RequiredArgsConstructor
public class LoginTransactionService {
    private static final Pattern OPAQUE_ID = Pattern.compile(BffConstants.OPAQUE_ID_REGEX);
    private final RemoteBffLedgerService remote;
    private final BffProperties properties;
    private final Clock clock;

    /** UTC秒时钟，仅用于组装请求；权威截止由Auth数据库确定。 */
    public long now() { return clock.instant().getEpochSecond(); }
    /** 拒绝外部非不透明ID。 */
    public static boolean validId(String id) { return id != null && OPAQUE_ID.matcher(id).matches(); }
    /** 只读当前应用的绑定。 */
    public AuthBinding findBinding(String appId, String id) {
        if (!validId(id)) return null;
        var command = command(BffLedgerAction.FIND_BINDING, appId, null); command.setBindingId(id);
        return execute(command).getBinding();
    }
    /** 唯一建立绑定，不能覆盖已有值。 */
    public boolean createBinding(AuthBinding binding) {
        var command = command(BffLedgerAction.CREATE_BINDING, binding.getAppId(), null); command.setBinding(binding);
        return execute(command).isAccepted();
    }
    /** 绑定剩余寿命，不延长正式登录截止。 */
    public long bindingTtl(String appId, String id) {
        var command = command(BffLedgerAction.BINDING_TTL, appId, null); command.setBindingId(id);
        return execute(command).getValue();
    }
    /** 仅移除没有正式上下文的匿名绑定；正式注销使用logout。 */
    public void deleteBinding(String appId, String id) {
        if (!validId(id)) return;
        var command = command(BffLedgerAction.DELETE_BINDING, appId, null); command.setBindingId(id); execute(command);
    }
    /** 固定来源、预留容量，并采用Auth预分配的结果Cookie。 */
    public void create(LoginTransaction transaction) { copy(execute(transactionCommand(BffLedgerAction.CREATE_TRANSACTION, transaction)), transaction, null); }
    /** 只读原绑定的事务；不会推进或重新签发。 */
    public LoginTransaction require(String appId, String id, String binding) {
        var command = command(BffLedgerAction.READ_TRANSACTION, appId, id); command.setBindingId(binding);
        return execute(command).getTransaction();
    }
    /** 原硬截止与认证窗口取较早值。 */
    public long deadline(LoginTransaction tx) { return tx.getAuthenticationExpiresAt() > 0 ? Math.min(tx.getExpiresAt(), tx.getAuthenticationExpiresAt()) : tx.getExpiresAt(); }
    /** 认领原认证意图，不能重做已在执行的密码认证。 */
    public void claim(LoginTransaction tx, BffLoginStage expected) {
        if (tx.getStage() != expected) throw new BffAuthException(BffErrorCode.TRANSACTION_CONFLICT);
        tx.setLeaseUntil(Math.min(deadline(tx), now() + properties.getExecutionLeaseSeconds()));
        transition(tx, BffLoginStage.AUTHENTICATING, null);
    }
    /** 只接管原结果查询，不重新验证密码或签发身份。 */
    public void claimResult(LoginTransaction tx) {
        if (tx.getStage() != BffLoginStage.UNKNOWN && ((tx.getStage() != BffLoginStage.AUTHENTICATING && tx.getStage() != BffLoginStage.COMMITTING) || tx.getLeaseUntil() > now()))
            throw new BffAuthException(BffErrorCode.TRANSACTION_BUSY);
        tx.setLeaseUntil(Math.min(deadline(tx), now() + properties.getExecutionLeaseSeconds()));
        transition(tx, BffLoginStage.AUTHENTICATING, null);
    }
    /** 在发起token请求前登记指纹、绑定和结果Cookie。 */
    public void registerIssuance(LoginTransaction tx, BffSession session) {
        var command = transactionCommand(BffLedgerAction.REGISTER_ISSUANCE, tx); command.setSession(session);
        copy(execute(command), tx, session);
    }
    /** 基于原业务版本推进，失败时还原本地载荷。 */
    public void transition(LoginTransaction tx, BffLoginStage stage, BffSession session) {
        long version = tx.getVersion(); var before = tx.getStage();
        var command = transactionCommand(BffLedgerAction.TRANSITION, tx); command.setExpectedVersion(version); command.setExpectedStage(before);
        tx.setVersion(version + 1); tx.setStage(stage); command.setSession(session);
        try { copy(execute(command), tx, session); }
        catch (RuntimeException exception) { tx.setVersion(version); tx.setStage(before); throw exception; }
    }
    /** Auth在同一事务完成代次替换、旧会话撤销及结果登记，成功后才能设置Cookie。 */
    public void commit(LoginTransaction tx, BffSession session, String oldCookie) {
        var command = transactionCommand(BffLedgerAction.COMMIT, tx); command.setSession(session); command.setOldSessionId(oldCookie);
        copy(execute(command), tx, session);
    }
    /** 从实际请求环境验证当前Cookie，不从旧Redis读取。 */
    public BffSession readSession(String appId, String cookie) {
        if (!validId(cookie)) return null;
        return execute(command(BffLedgerAction.READ_SESSION, appId, cookie)).getSession();
    }
    /** 仅恢复原已完成事务，Auth重新验证凭据代次、账号安全与当前结果，不能退回普通读取。 */
    public BffSession recoverSession(LoginTransaction transaction) {
        var command = command(BffLedgerAction.RECOVER_SESSION, transaction.getAppId(), transaction.getResultSessionId());
        command.setBindingId(transaction.getBindingId()); command.setContextVersion(transaction.getTransactionId());
        return execute(command).getSession();
    }
    /** 登记实际Cookie交付，不续期。 */
    public boolean confirm(BffSession session) {
        var command = command(BffLedgerAction.CONFIRM, session.getAppId(), session.getSessionId());
        return execute(command).isAccepted();
    }
    /** 新候选只能经服务签名通道确认身份，还不能访问业务资源。 */
    public BffSession inspectCandidate(BffSession session) {
        var command = command(BffLedgerAction.INSPECT_CANDIDATE, session.getAppId(), null); command.setSession(session);
        return execute(command).getSession();
    }
    /** 旧Cookie只能撤销自己仍占用的当前代次。 */
    public void invalidate(BffSession session) { sessionCommand(BffLedgerAction.INVALIDATE, session); }
    /** 条件回收本操作尚未采用的候选，不能撤销已提交结果。 */
    public void enqueueRevoke(BffSession session) { sessionCommand(BffLedgerAction.ENQUEUE_REVOKE, session); }
    /** 捕获的上下文退出与切换共用根，过时退出不会触及后续重新登录。 */
    public boolean logout(String appId, String bindingId, String contextVersion, String cookieId) {
        var command = command(BffLedgerAction.LOGOUT, appId, null); command.setBindingId(bindingId); command.setContextVersion(contextVersion);
        command.setOldSessionId(cookieId);
        return execute(command).isClearCookies();
    }
    private void sessionCommand(BffLedgerAction action, BffSession session) {
        var command = command(action, session.getAppId(), session.getSessionId()); command.setSession(session); execute(command);
    }
    private BffLedgerCommand transactionCommand(BffLedgerAction action, LoginTransaction tx) {
        var command = command(action, tx.getAppId(), tx.getTransactionId()); command.setBindingId(tx.getBindingId()); command.setTransaction(tx); return command;
    }
    private BffLedgerCommand command(BffLedgerAction action, String appId, String id) {
        var command = new BffLedgerCommand(); command.setAction(action); command.setAppId(appId); command.setId(id);
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes context) {
            var request = context.getRequest(); command.setClientIp(request.getHeader(HeaderConstants.INNER_CLIENT_REAL_IP));
            command.setUserAgent(request.getHeader(HttpHeaders.USER_AGENT)); command.setDeviceFingerprint(request.getHeader(HeaderConstants.BFF_DEVICE_FINGERPRINT_HEADER));
        }
        return command;
    }
    private BffLedgerResult execute(BffLedgerCommand command) {
        try {
            var response = remote.execute(command);
            if (response == null) throw new BffAuthException(BffErrorCode.AUTH_UNAVAILABLE);
            if (!response.isSuccess()) { var code = BffErrorCode.find(response.getCode()); throw new BffAuthException(code == null ? BffErrorCode.AUTH_UNAVAILABLE : code); }
            if (response.getData() == null) throw new BffAuthException(BffErrorCode.AUTH_UNAVAILABLE);
            return response.getData();
        } catch (BffAuthException exception) { throw exception; }
        catch (com.ingot.framework.feign.exception.InFeignException exception) {
            var code = BffErrorCode.find(exception.getCode()); throw new BffAuthException(code == null ? BffErrorCode.AUTH_UNAVAILABLE : code);
        } catch (RuntimeException exception) { throw new BffAuthException(BffErrorCode.AUTH_UNAVAILABLE); }
    }
    private void copy(BffLedgerResult result, LoginTransaction tx, BffSession session) {
        if (result.getTransaction() != null && tx != null) BeanUtils.copyProperties(result.getTransaction(), tx);
        if (result.getSession() != null && session != null) BeanUtils.copyProperties(result.getSession(), session);
    }
}
