package com.ingot.cloud.auth.ledger;

import java.time.Instant;
import java.util.EnumMap;
import java.util.Map;
import com.ingot.framework.commons.constants.SessionAuthorityConstants;
import com.ingot.framework.commons.model.security.CredentialGrace.*;
import com.ingot.framework.security.core.userdetails.InUser;
import com.ingot.framework.security.oauth2.server.authorization.SecurityMutationTransport;
import lombok.RequiredArgsConstructor;
import org.springframework.security.authentication.BadCredentialsException;

/**
 * <p>SECURITY 任务同时记录固定操作与不可逆结果。远程调用必须在账本事务外。</p>
 * @author jy
 * @since 1.0.0
 */
@RequiredArgsConstructor
public final class LedgerPasswordGrace {
    static final String PREFIX = "grace:";
    private static final LedgerBffCodec JSON = new LedgerBffCodec();
    private final JdbcSecurityLedger ledger;
    private final SecurityMutationTransport peer;

    private record Task(int schemaVersion, Request request, String binding, String state) {
        private Task {
            if (schemaVersion != 1 || request == null || !request.matches() || binding == null
                    || !java.util.Set.of("WAITING", "ACTIVATED", "ABORTED").contains(state))
                throw new IllegalStateException("Unsupported grace task");
        }
    }
    record Ticket(String id, Request request, long fence) {}

    static Instant cutoff(String window) {
        var parts = window.split("[|]", -1);
        if (parts.length != 4 || !("reserve".equals(parts[0]) || "current".equals(parts[0]))
                || !parts[2].matches("[a-f0-9]{64}")) throw denied();
        return "-".equals(parts[3]) ? Instant.MAX : Instant.parse(parts[3]);
    }

    Ticket prepare(String window, InUser user, Map<String, Long> proof, String sid, String client,
                   LedgerEntry operation, long fence, String root, Instant expires) {
        if (window == null) return null;
        Instant cutoff = cutoff(window);
        if (!window.startsWith("reserve|")) return null;
        var parts = window.split("[|]");
        var ticket = ledger.transaction(tx -> {
            LedgerCredentialAdmission.validate(tx, user, proof);
            String original = operation == null ? tx.digest("grace-authorization", sid) : operation.id();
            String locator = tx.digest("grace-operation", original);
            String id = PREFIX + locator;
            // UNKNOWN 等编排流转会推进 operation.version，不能改变已签候选和原占用的归属。
            // 每次 Ticket 仍绑定本次预检的 CAS 版本，提交时再次核对，旧执行者不能越过新版本。
            String candidate = sid + "|" + client + "|" + user.getTenantId() + "|";
            String generation = operation == null ? Long.toString(fence)
                    : "bff:" + Long.parseLong(operation.fields().get(LedgerField.LEASE_FENCE));
            String binding = tx.digest("grace-candidate", candidate + generation);
            var before = tx.read(LedgerTable.OUTBOX, id, true).orElse(null);
            Instant now = tx.now();
            Instant deadline = now.plusSeconds(30);
            if (cutoff.isBefore(deadline)) deadline = cutoff;
            if (expires != null && expires.isBefore(deadline)) deadline = expires;
            Task previous = before == null ? null : JSON.decode(before.payload(), Task.class);
            if (previous != null) deadline = Instant.parse(previous.request.deadline());
            if (!deadline.isAfter(now)) throw denied();
            var request = Request.create(locator, user.getId(), parts[1], proof.values().iterator().next(), parts[2], deadline);
            var task = new Task(1, request, binding, "WAITING");
            if (previous != null) {
                // 双读升级前的在途任务仅在旧版本证明仍然一致时可继续。
                if (!task.equals(previous) && (operation == null || !previous.equals(new Task(1, request,
                        tx.digest("grace-candidate", candidate + fence), "WAITING")))) throw denied();
            } else {
                var fields = new EnumMap<LedgerField, String>(LedgerField.class);
                fields.put(LedgerField.OPERATION_ID, original);
                if (root != null) fields.put(LedgerField.ROOT_ID, root);
                fields.put(LedgerField.STATUS, LedgerOutboxStatus.PENDING.getValue());
                fields.put(LedgerField.ATTEMPTS, "0");
                fields.put(LedgerField.LEASE_FENCE, "0");
                fields.put(LedgerField.AVAILABLE_AT, deadline.toString());
                if (!tx.insert(LedgerTable.OUTBOX, new LedgerEntry(id, 0, null, JSON.encode(task), fields))) throw denied();
            }
            return new Ticket(id, request, fence);
        });
        var reply = peer.reserve(ticket.request);
        if (!ticket.request.digest().equals(reply.digest()) || !"RESERVED".equals(reply.status())) throw denied();
        return ticket;
    }

    /** 同一事务内确认，超时任务与迟到激活只能有一方提交。 */
    static void activate(JdbcSecurityLedger tx, String window, Ticket ticket, String root, long fence) {
        if (window == null) {
            if (ticket != null) throw denied();
            return;
        }
        if (!cutoff(window).isAfter(tx.now())) throw denied();
        if (window.startsWith("current|")) return;
        if (ticket == null || ticket.fence != fence) throw denied();
        var row = tx.read(LedgerTable.OUTBOX, ticket.id, true).orElseThrow(LedgerPasswordGrace::denied);
        Task task = JSON.decode(row.payload(), Task.class);
        Instant now = tx.now();
        var parts = window.split("[|]");
        if (!"WAITING".equals(task.state) || !task.request.equals(ticket.request)
                || !task.request.changedAt().equals(parts[1]) || !task.request.policy().equals(parts[2])
                || !Instant.parse(task.request.deadline()).isAfter(now)) throw denied();
        var fields = new EnumMap<>(row.fields());
        fields.put(LedgerField.ROOT_ID, root);
        fields.put(LedgerField.AVAILABLE_AT, now.toString());
        var activated = new Task(1, task.request, task.binding, "ACTIVATED");
        if (!tx.compareAndSet(LedgerTable.OUTBOX, row.version(), new LedgerEntry(row.id(), row.version()+1,
                null, JSON.encode(activated), fields))) throw denied();
    }

    /** 首次到期认领即持久放弃，先提交 fence 才允许锁外通知 IAM。 */
    static String claim(LedgerEntry row, Instant now) {
        if (!row.id().startsWith(PREFIX)) return row.payload();
        Task task = JSON.decode(row.payload(), Task.class);
        if (!"WAITING".equals(task.state)) return row.payload();
        if (now.isBefore(Instant.parse(task.request.deadline()))) throw denied();
        return JSON.encode(new Task(1, task.request, task.binding, "ABORTED"));
    }

    static boolean confirmed(String id, String payload) {
        var task = JSON.decode(payload, Task.class);
        return task.schemaVersion() == 1 && ("ACTIVATED".equals(task.state()) || "ABORTED".equals(task.state()))
                && id.equals(PREFIX + task.request().operation());
    }

    Instant deliver(String payload) {
        var task = JSON.decode(payload, Task.class);
        boolean aborted = "ABORTED".equals(task.state);
        if (!aborted && !"ACTIVATED".equals(task.state)) throw denied();
        Instant release = Instant.parse(task.request.deadline()).plusSeconds(SessionAuthorityConstants.SIGNATURE_WINDOW_SECONDS + 1);
        if (aborted && Instant.now().isBefore(release)) return release;
        var reply = peer.resolve(new Resolution(task.request, task.state));
        if (!task.request.digest().equals(reply.digest()) || !("SUPERSEDED".equals(reply.status())
                || (aborted ? "RELEASED" : "USED").equals(reply.status()))) throw denied();
        return null;
    }

    private static BadCredentialsException denied() { return new BadCredentialsException("Password admission unavailable"); }
}
