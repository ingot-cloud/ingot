package com.ingot.cloud.auth.ledger;

import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionProperties;
import com.ingot.framework.security.oauth2.server.authorization.SecurityRetentionBatch;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * <p>Auth 自有事务账本：唯一插入、带版本 CAS、行锁及加密存储，不从 Redis 补造记录。</p>
 * @author jy
 * @since 1.0.0
 */
public final class JdbcSecurityLedger {
    /** 本版本所需 DDL 结构版本。 */
    public static final long SCHEMA_VERSION = 1;
    /** 部署控制记录的固定主键。 */
    public static final String CONTROL_ID = "current";
    private static final String EMPTY_JSON = "{}";
    private static final String INDEX_KEY_PROOF = "indexKeyProof";
    private static final String INDEX_KEY_PURPOSE = "ledger-index-configuration";
    private static final String SWITCH_ALLOWED = "organizationSwitchAllowed";
    private static final com.fasterxml.jackson.databind.ObjectMapper CONTROL_MAPPER = new com.fasterxml.jackson.databind.ObjectMapper();
    private static final int MAX_QUERY_ROWS = 1000;
    private static final int TRANSACTION_TIMEOUT_SECONDS = 5;
    private static final Map<LedgerTable, Set<LedgerField>> COLUMNS = columns();
    // 只复用固定 SQL 形状，控制行、凭据、会话和上下文均按请求从主库读取。
    private static final String ACCESS_COLUMNS = projection(LedgerTable.TOKEN, "t") + ","
            + projection(LedgerTable.SESSION, "s") + "," + projection(LedgerTable.CONTEXT, "c");
    private static final String ACCESS_JOINS = " LEFT JOIN " + LedgerTable.SESSION.getValue()
            + " s ON s.id=t.sid AND s.authority_incarnation=t.authority_incarnation LEFT JOIN "
            + LedgerTable.CONTEXT.getValue() + " c ON c.id=s.root_id AND c.authority_incarnation=t.authority_incarnation";
    private static final String ACCESS_ONLY = "SELECT " + ACCESS_COLUMNS + " FROM " + LedgerTable.TOKEN.getValue()
            + " t" + ACCESS_JOINS + " WHERE t.id=? AND t.authority_incarnation=?";
    private final JdbcTemplate jdbc;
    private final TransactionTemplate transactions;
    private final LedgerStorageGuard guard;
    private final LedgerCryptography crypto;
    private final String incarnation;
    static final String DUE_INDEX = "ix_outbox_channel_due";
    static final String LEASE_INDEX = "ix_outbox_channel_lease";
    final boolean clusterOutbox;
    final LedgerOutboxSignals outboxSignals = new LedgerOutboxSignals();
    private final ThreadLocal<Object> verifiedConnection = new ThreadLocal<>();

    /** 所有依赖必须使用同一 Auth DataSource；实例标识由持久部署配置提供。 */
    public JdbcSecurityLedger(JdbcTemplate jdbc, PlatformTransactionManager manager, LedgerStorageGuard guard,
            LedgerCryptography crypto, String incarnation) {
        this(jdbc, manager, guard, crypto, incarnation, false);
    }

    /** 集群领取仅在通道列及两个索引可读后启用。 */
    public JdbcSecurityLedger(JdbcTemplate jdbc, PlatformTransactionManager manager, LedgerStorageGuard guard,
            LedgerCryptography crypto, String incarnation, boolean clusterOutbox) {
        this.clusterOutbox = clusterOutbox;
        if (incarnation == null || !incarnation.matches("[A-Za-z0-9_-]{16,64}"))
            throw new IllegalArgumentException("A durable ledger incarnation is required");
        this.jdbc = jdbc;
        this.guard = guard;
        this.crypto = crypto;
        this.incarnation = incarnation;
        this.transactions = new TransactionTemplate(manager);
        transactions.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        transactions.setTimeout(TRANSACTION_TIMEOUT_SECONDS);
        if (clusterOutbox) jdbc.queryForList("SELECT outbox_channel FROM auth_security_outbox USE INDEX (PRIMARY, "
                + DUE_INDEX + ", " + LEASE_INDEX + ") WHERE id = ? AND authority_incarnation = ?", String.class, "", incarnation);
    }

    /** 执行本地原子单元；控制记录和一致性校验失败会回滚，不执行缓存回退。 */
    public <T> T transaction(Function<JdbcSecurityLedger, T> action) {
        return guarded(() -> action.apply(this), () -> {
            guard.verify();
            requireControl(LedgerMode.REQUIRED);
        });
    }

    /** 在线读取在同一事务验证存储和本代控制记录，只有验证通过才可进入解码、核验。 */
    public <T> T onlineTransaction(java.util.function.Supplier<T> action) {
        return guarded(action, () -> guard.verifyOnline(CONTROL_ID, incarnation,
                rs -> verifyControl(decode(LedgerTable.CONTROL, rs), LedgerMode.REQUIRED)));
    }

    private <T> T guarded(java.util.function.Supplier<T> work, Runnable verify) {
        try {
            return transactions.execute(status -> {
                Object connection = TransactionSynchronizationManager.getResource(jdbc.getDataSource());
                Object previous = verifiedConnection.get();
                boolean verified = connection != null && connection == previous;
                if (!verified) {
                    verify.run();
                    if (connection != null) verifiedConnection.set(connection);
                }
                try { return work.get(); }
                finally {
                    if (!verified) {
                        if (previous == null) verifiedConnection.remove(); else verifiedConnection.set(previous);
                    }
                }
            });
        } catch (IllegalStateException | org.springframework.transaction.TransactionException invalidState) {
            throw new DataAccessResourceFailureException("Security ledger state is unavailable", invalidState);
        }
    }

    /** 同一语句读取 UTC、加密控制行和候选行。先验证控制行，再允许调用方使用快照。 */
    <T> T signingTransaction(String hint, Function<SigningRead, T> action) {
        return guarded(() -> {
            String query = "SELECT " + projection(LedgerTable.CONTROL, "c") + ","
                    + projection(LedgerTable.SIGNING_KEY, "k") + ", UTC_TIMESTAMP(6) AS db_now"
                    + " FROM auth_security_control c LEFT JOIN auth_security_signing_key k"
                    + " ON k.authority_incarnation=c.authority_incarnation AND k.id=?"
                    + " WHERE c.id=? AND c.authority_incarnation=?";
            SigningRead read = jdbc.queryForObject(query, (rs, row) -> new SigningRead(
                    verifyControl(decode(LedgerTable.CONTROL, rs, "c_"), LedgerMode.REQUIRED),
                    rs.getString("k_id") == null ? null : decode(LedgerTable.SIGNING_KEY, rs, "k_"),
                    rs.getObject("db_now", LocalDateTime.class).toInstant(ZoneOffset.UTC)), hint, CONTROL_ID, incarnation);
            return action.apply(read);
        }, guard::verify);
    }

    record SigningRead(LedgerEntry control, LedgerEntry candidate, Instant now) {}

    /** 仅为全空、已迁移的库建立 PREPARE 门禁；已有数据不得自动收编或覆盖。 */
    public void initializeEmpty() {
        transactions.executeWithoutResult(status -> {
            guard.verify();
            for (LedgerTable table : LedgerTable.values()) {
                Long count = jdbc.queryForObject("SELECT COUNT(*) FROM " + table.getValue(), Long.class);
                if (count == null || count != 0) throw unavailable();
            }
            if (!insert(LedgerTable.CONTROL, new LedgerEntry(CONTROL_ID, 0, null, controlPayload(),
                    Map.of(LedgerField.SCHEMA_VERSION, Long.toString(SCHEMA_VERSION), LedgerField.MODE, LedgerMode.PREPARE.getValue())))) throw unavailable();
        });
    }

    /** 协调切换时单向启用强制模式；不提供降级回 Redis 的操作。 */
    public void promotePrepared() {
        transactions.executeWithoutResult(status -> {
            guard.verify();
            LedgerEntry control = requireControl(LedgerMode.PREPARE);
            var fields = new EnumMap<LedgerField, String>(LedgerField.class);
            fields.putAll(control.fields());
            fields.put(LedgerField.MODE, LedgerMode.REQUIRED.getValue());
            if (!compareAndSet(LedgerTable.CONTROL, control.version(),
                    new LedgerEntry(control.id(), control.version() + 1, null, control.payload(), fields))) throw unavailable();
        });
    }

    /** 只读持久发布门禁；关闭新切换不影响既有会话验证、注销及原结果恢复。 */
    public boolean organizationSwitchAllowed() {
        try { return CONTROL_MAPPER.readTree(requireControl(LedgerMode.REQUIRED).payload()).path(SWITCH_ALLOWED).asBoolean(false); }
        catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { throw unavailable(); }
    }

    /** 离线维护控制新切换放量，不提供关闭账本权威或恢复已撤销身份的开关。 */
    public void allowOrganizationSwitch(boolean allowed) {
        transaction(tx -> {
            var current = tx.read(LedgerTable.CONTROL, CONTROL_ID, true).orElseThrow(this::unavailable);
            try {
                var payload = (com.fasterxml.jackson.databind.node.ObjectNode) CONTROL_MAPPER.readTree(current.payload()); payload.put(SWITCH_ALLOWED, allowed);
                if (!tx.compareAndSet(LedgerTable.CONTROL, current.version(), new LedgerEntry(CONTROL_ID, current.version() + 1,
                        current.expiresAt(), CONTROL_MAPPER.writeValueAsString(payload), current.fields()))) throw unavailable();
            } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { throw unavailable(); }
            return null;
        });
    }

    /**
     * 灾备维护时准备全新实例；必须先隔离旧节点，绝不导入恢复副本中的活跃身份。
     * @param expectedRestoredIncarnation 操作者核对的备份原实例代号
     */
    public void prepareRestoredIncarnation(String expectedRestoredIncarnation) {
        if (expectedRestoredIncarnation == null || expectedRestoredIncarnation.equals(incarnation))
            throw new IllegalArgumentException("A different restored authority incarnation is required");
        transactions.executeWithoutResult(status -> {
            guard.verify();
            var current = jdbc.queryForList("SELECT authority_incarnation, version, schema_version FROM " + LedgerTable.CONTROL.getValue() + " WHERE id = ? FOR UPDATE", CONTROL_ID);
            if (current.size() != 1 || !expectedRestoredIncarnation.equals(current.getFirst().get("authority_incarnation"))
                    || ((Number) current.getFirst().get("schema_version")).longValue() != SCHEMA_VERSION) throw unavailable();
            long version = ((Number) current.getFirst().get("version")).longValue();
            var replacement = new LedgerEntry(CONTROL_ID, 0, null, controlPayload(),
                    Map.of(LedgerField.SCHEMA_VERSION, Long.toString(SCHEMA_VERSION), LedgerField.MODE, LedgerMode.PREPARE.getValue()));
            int changed = jdbc.update("UPDATE " + LedgerTable.CONTROL.getValue() + " SET authority_incarnation = ?, version = 0, mode = ?, payload = ?, updated_at = UTC_TIMESTAMP(6) "
                            + "WHERE id = ? AND authority_incarnation = ? AND version = ?",
                    incarnation, LedgerMode.PREPARE.getValue(), crypto.encrypt(replacement.payload(), aad(LedgerTable.CONTROL, replacement)), CONTROL_ID, expectedRestoredIncarnation, version);
            if (changed != 1) throw unavailable();
        });
    }

    /** 在当前事务中读取记录；forUpdate 仅用于短事务内的固定锁顺序。 */
    public Optional<LedgerEntry> read(LedgerTable table, String id, boolean forUpdate) {
        requireTransaction();
        var rows = jdbc.query("SELECT * FROM " + table.getValue() + " WHERE id = ? AND authority_incarnation = ?"
                + (forUpdate ? " FOR UPDATE" : ""), (rs, row) -> decode(table, rs), id, incarnation);
        return rows.stream().findFirst();
    }

    /** 刷新预检随行取得数据库时钟。先完整解码，即使已经过期也不跳过完整性检查。 */
    Optional<TimedEntry> readAt(LedgerTable table, String id) {
        requireTransaction();
        return jdbc.query("SELECT t.*, UTC_TIMESTAMP(6) AS db_now FROM " + table.getValue()
                        + " t WHERE t.id = ? AND t.authority_incarnation = ?",
                (rs, n) -> new TimedEntry(decode(table, rs),
                        rs.getObject("db_now", LocalDateTime.class).toInstant(ZoneOffset.UTC)), id, incarnation)
                .stream().findFirst();
    }

    record TimedEntry(LedgerEntry entry, Instant now) {}

    /** 按有界主键集合批读当前实例，逐行验证完整AAD，不缓存不存在的记录。 */
    public Map<String, LedgerEntry> readMany(LedgerTable table, Collection<String> ids) {
        requireTransaction();
        if (ids == null || ids.size() > MAX_QUERY_ROWS || ids.stream().anyMatch(java.util.Objects::isNull))
            throw new IllegalArgumentException("A bounded ledger key set is required");
        if (ids.isEmpty()) return Map.of();
        var keys = ids.stream().distinct().sorted().toList();
        var values = new ArrayList<Object>(); values.add(incarnation); values.addAll(keys);
        var rows = jdbc.query("SELECT * FROM " + table.getValue() + " WHERE authority_incarnation = ? AND id IN ("
                + String.join(",", java.util.Collections.nCopies(keys.size(), "?")) + ")",
                (rs, row) -> decode(table, rs), values.toArray());
        return rows.stream().collect(Collectors.toUnmodifiableMap(LedgerEntry::id, Function.identity()));
    }

    Optional<LedgerAccessFacts> readAccessFacts(String credentialId) {
        requireTransaction();
        return jdbc.query(ACCESS_ONLY, (rs, row) -> decodeAccessFacts(rs), credentialId, incarnation)
                .stream().findFirst();
    }

    private LedgerAccessFacts decodeAccessFacts(ResultSet rs) throws SQLException {
        return new LedgerAccessFacts(decode(LedgerTable.TOKEN, rs, "t_"),
                rs.getString("s_id") == null ? null : decode(LedgerTable.SESSION, rs, "s_"),
                rs.getString("c_id") == null ? null : decode(LedgerTable.CONTEXT, rs, "c_"));
    }

    /** 按白名单索引条件读取有界记录；全量撤销应优先推进作用域代次。 */
    public List<LedgerEntry> find(LedgerTable table, Map<LedgerField, String> filters, int limit, boolean forUpdate) {
        return findAfter(table, filters, null, limit, forUpdate);
    }

    /** 按到期索引筛选任务，未来任务不能遮挡后续到期任务。 */
    public List<LedgerEntry> dueOutbox(LedgerOutboxStatus status, int limit) { return dueOutbox(status, limit, LedgerOutboxQueue.ALL); }

    /** 安全任务与审计按既有非敏感索引分离，有界查询不能被另一通道积压遮挡。 */
    public List<LedgerEntry> dueOutbox(LedgerOutboxStatus status, int limit, LedgerOutboxQueue queue) {
        return jdbc.query("SELECT *" + dueOutboxClause(status, queue, limit),
                (rs, row) -> decode(LedgerTable.OUTBOX, rs), incarnation, status.getValue(), limit);
    }

    List<String> dueOutboxIds(LedgerOutboxStatus status, int limit, LedgerOutboxQueue queue) {
        return jdbc.queryForList("SELECT id" + dueOutboxClause(status, queue, limit), String.class, incarnation, status.getValue(), limit);
    }

    private String dueOutboxClause(LedgerOutboxStatus status, LedgerOutboxQueue queue, int limit) {
        requireTransaction();
        if (limit < 1 || limit > MAX_QUERY_ROWS || status == LedgerOutboxStatus.DONE) throw new IllegalArgumentException("A bounded due task query is required");
        String clockColumn = status == LedgerOutboxStatus.RUNNING ? LedgerField.LEASE_UNTIL.getValue() : LedgerField.AVAILABLE_AT.getValue();
        return " FROM " + LedgerTable.OUTBOX.getValue() + " WHERE authority_incarnation = ? AND status = ?" + channelFilter(queue)
                + " AND " + clockColumn + " <= UTC_TIMESTAMP(6) ORDER BY " + clockColumn + ", id LIMIT ?";
    }

    record OutboxPosition(Instant dueAt, String id) {}
    record LockedOutbox(OutboxPosition position, LedgerEntry entry) {}

    List<LockedOutbox> lockOutbox(LedgerOutboxQueue queue, LedgerOutboxStatus state, Instant now,
            OutboxPosition after, int limit) {
        requireTransaction();
        boolean pending = state == LedgerOutboxStatus.PENDING;
        String clock = pending ? LedgerField.AVAILABLE_AT.getValue() : LedgerField.LEASE_UNTIL.getValue();
        String index = pending ? DUE_INDEX : LEASE_INDEX;
        var args = new ArrayList<Object>(List.of(incarnation, queue.getValue(), state.getValue(), timestamp(now)));
        String resume = "";
        if (after != null) {
            resume = " AND (" + clock + " > ? OR (" + clock + " = ? AND id > ?))";
            args.add(timestamp(after.dueAt())); args.add(timestamp(after.dueAt())); args.add(after.id());
        }
        args.add(limit);
        return jdbc.query("SELECT * FROM auth_security_outbox FORCE INDEX (" + index + ")"
                        + " WHERE authority_incarnation = ? AND outbox_channel = ? AND status = ? AND " + clock + " <= ?" + resume
                        + " ORDER BY " + clock + ", id LIMIT ? FOR UPDATE SKIP LOCKED",
                (rs, n) -> {
                    var position = new OutboxPosition(rs.getObject(clock, LocalDateTime.class).toInstant(ZoneOffset.UTC), rs.getString("id"));
                    try { return new LockedOutbox(position, decode(LedgerTable.OUTBOX, rs)); }
                    catch (IllegalArgumentException | IllegalStateException invalid) { return new LockedOutbox(position, null); }
                }, args.toArray());
    }

    // 时间仅用于唤醒；行内容与领取资格仍在账本事务内验证。
    long nextOutboxDelayMillis(LedgerOutboxQueue queue, long horizonMillis) {
        requireTransaction();
        String filter = " WHERE authority_incarnation = ? AND status = ?" + channelFilter(queue);
        String table = " FROM " + LedgerTable.OUTBOX.getValue();
        String query = "SELECT TIMESTAMPDIFF(MICROSECOND, UTC_TIMESTAMP(6), MIN(due_at)) FROM ("
                + "(SELECT available_at AS due_at" + table + (clusterOutbox ? " FORCE INDEX (" + DUE_INDEX + ")" : "") + filter + " AND available_at <= TIMESTAMPADD(MICROSECOND, ?, UTC_TIMESTAMP(6)) ORDER BY available_at LIMIT 1)"
                + " UNION ALL (SELECT lease_until AS due_at" + table + (clusterOutbox ? " FORCE INDEX (" + LEASE_INDEX + ")" : "") + filter + " AND lease_until <= TIMESTAMPADD(MICROSECOND, ?, UTC_TIMESTAMP(6)) ORDER BY lease_until LIMIT 1)) deadlines";
        long horizonMicros = java.util.concurrent.TimeUnit.MILLISECONDS.toMicros(horizonMillis);
        Long micros = jdbc.queryForObject(query, Long.class, incarnation, LedgerOutboxStatus.PENDING.getValue(), horizonMicros,
                incarnation, LedgerOutboxStatus.RUNNING.getValue(), horizonMicros);
        return micros == null ? horizonMillis : Math.clamp(Math.ceilDiv(micros, 1000L), 0L, horizonMillis);
    }

    private String channelFilter(LedgerOutboxQueue queue) {
        if (clusterOutbox && queue != LedgerOutboxQueue.ALL) return " AND outbox_channel = '" + queue.getValue() + "'";
        return switch (queue) {
            case ALL -> "";
            case SECURITY -> " AND (root_id IS NOT NULL OR operation_id IS NOT NULL) AND id NOT LIKE '" + LedgerProjections.OUTBOX_PREFIX + "%'";
            case PROJECTION -> " AND id LIKE '" + LedgerProjections.OUTBOX_PREFIX + "%'";
            case AUDIT -> " AND root_id IS NULL AND operation_id IS NULL";
        };
    }

    /** 服务端按主键游标读取下一批，避免集合接口静默截断为第一页。 */
    public List<LedgerEntry> findAfter(LedgerTable table, Map<LedgerField, String> filters, String afterId, int limit, boolean forUpdate) {
        requireTransaction();
        if (limit < 1 || limit > MAX_QUERY_ROWS || filters.isEmpty() || !COLUMNS.get(table).containsAll(filters.keySet()))
            throw new IllegalArgumentException("A bounded ledger index query is required");
        var predicates = new ArrayList<>(List.of("authority_incarnation = ?"));
        var values = new ArrayList<Object>(List.of(incarnation));
        new TreeMap<>(filters).forEach((field, value) -> { predicates.add(field.getValue() + " = ?"); values.add(bind(field, value)); });
        if (afterId != null) { predicates.add("id > ?"); values.add(afterId); }
        values.add(limit);
        return jdbc.query("SELECT * FROM " + table.getValue() + " WHERE " + String.join(" AND ", predicates)
                + " ORDER BY id LIMIT ?" + (forUpdate ? " FOR UPDATE" : ""), (rs, row) -> decode(table, rs), values.toArray());
    }

    /** 回收专用的锁读。主键或反向索引按页读取，锁竞争时拒绝残缺引用集。 */
    List<LedgerEntry> retentionLinks(LedgerTable table, LedgerField field, List<String> ids, String after, int size) {
        requireTransaction();
        if (size < 1 || size > MAX_QUERY_ROWS || ids.isEmpty() || ids.size() > MAX_QUERY_ROWS
                || field != null && !COLUMNS.get(table).contains(field)) throw new IllegalArgumentException("Invalid retention links");
        String column = field == null ? "id" : field.getValue();
        var args = new ArrayList<Object>();
        args.add(incarnation);
        args.addAll(ids);
        if (after != null) args.add(after);
        args.add(size);
        return jdbc.query("SELECT * FROM " + table.getValue() + " WHERE authority_incarnation = ? AND " + column
                + " IN (" + String.join(",", java.util.Collections.nCopies(ids.size(), "?")) + ")"
                + (after == null ? "" : " AND id > ?") + " ORDER BY id LIMIT ? FOR UPDATE NOWAIT",
                (rs, n) -> decode(table, rs), args.toArray());
    }

    record Position(Instant time, String id) {}
    record Candidate(LedgerEntry entry, Position position, Instant created, long bytes) {}

    /** 恢复窗口和物理回收截止分离，分页只定位原操作，写入前重新按版本锁行。 */
    List<LedgerEntry> recoveryPage(Position after, Instant through, int limit) {
        requireTransaction();
        if (limit < 1 || limit > 100) throw new IllegalArgumentException("Invalid recovery page");
        var args = new ArrayList<Object>(List.of(incarnation, timestamp(through)));
        String cursor = "";
        if (after != null) {
            cursor = " AND (recovery_expires_at > ? OR (recovery_expires_at = ? AND id > ?))";
            args.add(timestamp(after.time()));
            args.add(timestamp(after.time()));
            args.add(after.id());
        }
        args.add(limit);
        return jdbc.query("SELECT * FROM auth_security_operation FORCE INDEX (ix_operation_recovery) "
                + "WHERE authority_incarnation=? AND recovery_expires_at <= ? AND status='COMPLETED'" + cursor
                + " ORDER BY recovery_expires_at,id LIMIT ?", (rs, n) -> decode(LedgerTable.OPERATION, rs), args.toArray());
    }

    void checkRetention(SecurityRetentionBatch batch, SecurityRetentionProperties settings) {
        requireTransaction();
        batch.check(jdbc, settings);
    }

    /** 通道仅用于索引预筛。锁定的每行仍需解密并验证实际类型和关联。 */
    List<Candidate> retentionPage(LedgerTable table, String channel, Instant before, Position after, int limit) {
        requireTransaction();
        if (limit < 1 || limit > 100 || before == null) throw new IllegalArgumentException("Invalid retention page");
        String clock = switch (table) {
            case BINDING, CONTEXT, SESSION, TOKEN, OPERATION -> "expires_at";
            case OUTBOX -> "updated_at";
            case SIGNING_KEY -> "retire_after";
            default -> throw new IllegalArgumentException("Permanent security fences");
        };
        var values = new ArrayList<Object>();
        values.add(incarnation);
        values.add(timestamp(before));
        String filter = "";
        if (table == LedgerTable.OUTBOX) {
            filter = " AND outbox_channel = ? AND status = 'DONE'";
            values.add(channel);
        } else if (table == LedgerTable.SIGNING_KEY) {
            filter = " AND status = ?";
            values.add(LedgerKeyStatus.VERIFY.getValue());
        }
        if (after != null) {
            filter += " AND (" + clock + " > ? OR (" + clock + " = ? AND id > ?))";
            values.add(timestamp(after.time())); values.add(timestamp(after.time())); values.add(after.id());
        }
        values.add(limit);
        String index = table == LedgerTable.OUTBOX ? " FORCE INDEX (ix_outbox_done_channel)" : "";
        return jdbc.query("SELECT *, OCTET_LENGTH(payload) AS storage_bytes FROM " + table.getValue() + index
                        + " WHERE authority_incarnation = ? AND " + clock + " < ?" + filter
                        + " ORDER BY " + clock + ", id LIMIT ? FOR UPDATE SKIP LOCKED",
                (rs, row) -> new Candidate(decode(table, rs), new Position(instant(rs, rs.findColumn(clock)), rs.getString("id")),
                        instant(rs, rs.findColumn("created_at")), rs.getLong("storage_bytes")), values.toArray());
    }

    boolean currentSigningKey(String id) {
        try {
            String pointer = CONTROL_MAPPER.readTree(requireControl(LedgerMode.REQUIRED).payload())
                    .path(LedgerSigningKeys.POINTER).asText();
            return pointer.isBlank() || id.equals(pointer);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { throw unavailable(); }
    }

    void removeRetained(LedgerTable table, LedgerEntry row) {
        requireTransaction();
        if (table == LedgerTable.SCOPE || table == LedgerTable.CONTROL) throw new IllegalArgumentException("Permanent security fences");
        if (jdbc.update("DELETE FROM " + table.getValue() + " WHERE id = ? AND authority_incarnation = ? AND version = ?",
                row.id(), incarnation, row.version()) != 1) throw new org.springframework.dao.OptimisticLockingFailureException("Retention conflict");
    }

    /** 唯一登记初始版本；返回 false 表示主键已存在，绝不覆盖已有结果。 */
    public boolean insert(LedgerTable table, LedgerEntry entry) {
        requireTransaction();
        if (entry.version() != 0) throw new IllegalArgumentException("Initial ledger version must be zero");
        validate(table, entry);
        var fields = new TreeMap<>(entry.fields());
        var names = new ArrayList<>(List.of("id", "authority_incarnation", "version", "expires_at", "payload"));
        var values = new ArrayList<Object>(List.of(entry.id(), incarnation, entry.version()));
        values.add(timestamp(entry.expiresAt()));
        values.add(crypto.encrypt(entry.payload(), aad(table, entry)));
        fields.forEach((field, value) -> { names.add(field.getValue()); values.add(bind(field, value)); });
        String placeholders = names.stream().map(name -> "?").collect(Collectors.joining(","));
        try {
            jdbc.update("INSERT INTO " + table.getValue() + " (" + String.join(",", names) + ") VALUES (" + placeholders + ")", values.toArray());
            outboxSignals.afterWrite(table, entry);
            return true;
        } catch (DuplicateKeyException conflict) { return false; }
    }

    /** 只更新预期版本，禁止丢失撤销后通过 upsert 重新插入活跃身份。 */
    public boolean compareAndSet(LedgerTable table, long expectedVersion, LedgerEntry replacement) {
        requireTransaction();
        if (replacement.version() != expectedVersion + 1) throw new IllegalArgumentException("Ledger version must advance exactly once");
        validate(table, replacement);
        var assignments = new ArrayList<>(List.of("version = ?", "expires_at = ?", "payload = ?", "updated_at = UTC_TIMESTAMP(6)"));
        var values = new ArrayList<Object>();
        values.add(replacement.version());
        values.add(timestamp(replacement.expiresAt()));
        values.add(crypto.encrypt(replacement.payload(), aad(table, replacement)));
        for (LedgerField field : COLUMNS.get(table).stream().sorted().toList()) {
            assignments.add(field.getValue() + " = ?");
            String value = replacement.fields().get(field);
            values.add(value == null ? null : bind(field, value));
        }
        values.add(replacement.id()); values.add(incarnation); values.add(expectedVersion);
        boolean updated = jdbc.update("UPDATE " + table.getValue() + " SET " + String.join(",", assignments)
                + " WHERE id = ? AND authority_incarnation = ? AND version = ?", values.toArray()) == 1;
        if (updated) outboxSignals.afterWrite(table, replacement);
        return updated;
    }

    String incarnation() { return incarnation; }

    List<LedgerEntry> confirmationPage(String status, String after, boolean historical, int limit) {
        requireTransaction();
        String filter = historical ? "lease_until IS NULL AND id > ?" : "lease_until <= UTC_TIMESTAMP(6)";
        List<Object> args = new ArrayList<>(List.of(incarnation, status));
        if (historical) args.add(after);
        args.add(limit);
        return jdbc.query("SELECT * FROM auth_security_operation FORCE INDEX (ix_operation_confirmation) "
                + "WHERE authority_incarnation=? AND status=? AND expires_at IS NULL AND " + filter
                + " ORDER BY lease_until,id LIMIT ?" + (historical ? "" : " FOR UPDATE SKIP LOCKED"),
                (rs, i) -> decode(LedgerTable.OPERATION, rs), args.toArray());
    }

    /** 使用数据库 UTC 时钟，不从缓存或节点相对 TTL 推算权威截止。 */
    public Instant now() {
        requireTransaction();
        return jdbc.queryForObject("SELECT UTC_TIMESTAMP(6)", (rs, row) -> instant(rs, 1));
    }

    /** 按目的隔离摘要，可用于 Cookie/token/绑定索引，不能公开返回。 */
    public String digest(String purpose, String value) { return crypto.digest(incarnation + ":" + purpose, value); }

    private LedgerEntry requireControl(LedgerMode expectedMode) {
        LedgerEntry control = read(LedgerTable.CONTROL, CONTROL_ID, false).orElseThrow(this::unavailable);
        return verifyControl(control, expectedMode);
    }

    private LedgerEntry verifyControl(LedgerEntry control, LedgerMode expectedMode) {
        if (!Long.toString(SCHEMA_VERSION).equals(control.fields().get(LedgerField.SCHEMA_VERSION))
                || !expectedMode.getValue().equals(control.fields().get(LedgerField.MODE))) throw unavailable();
        try {
            String actual = CONTROL_MAPPER.readTree(control.payload()).path(INDEX_KEY_PROOF).asText();
            String expected = crypto.digest(INDEX_KEY_PURPOSE, incarnation);
            if (!java.security.MessageDigest.isEqual(expected.getBytes(java.nio.charset.StandardCharsets.US_ASCII), actual.getBytes(java.nio.charset.StandardCharsets.US_ASCII))) throw unavailable();
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { throw unavailable(); }
        return control;
    }

    private String controlPayload() {
        try { return CONTROL_MAPPER.writeValueAsString(Map.of(INDEX_KEY_PROOF, crypto.digest(INDEX_KEY_PURPOSE, incarnation), SWITCH_ALLOWED, false)); }
        catch (com.fasterxml.jackson.core.JsonProcessingException invalid) { throw unavailable(); }
    }

    private LedgerEntry decode(LedgerTable table, ResultSet rs) throws SQLException {
        return decode(table, rs, "");
    }
    private LedgerEntry decode(LedgerTable table, ResultSet rs, String prefix) throws SQLException {
        var fields = new EnumMap<LedgerField, String>(LedgerField.class);
        for (LedgerField field : COLUMNS.get(table)) {
            Object value = field.isInstant() ? rs.getObject(prefix + field.getValue(), LocalDateTime.class) : rs.getObject(prefix + field.getValue());
            if (value != null) fields.put(field, value instanceof LocalDateTime time ? time.toInstant(ZoneOffset.UTC).toString() : value.toString());
        }
        LocalDateTime expiry = rs.getObject(prefix + "expires_at", LocalDateTime.class);
        var encrypted = new LedgerEntry(rs.getString(prefix + "id"), rs.getLong(prefix + "version"),
                expiry == null ? null : expiry.toInstant(ZoneOffset.UTC), EMPTY_JSON, fields);
        return new LedgerEntry(encrypted.id(), encrypted.version(), encrypted.expiresAt(),
                crypto.decrypt(rs.getString(prefix + "payload"), aad(table, encrypted)), fields);
    }

    private static String projection(LedgerTable table, String alias) {
        var columns = new ArrayList<>(List.of("id", "version", "expires_at", "payload"));
        COLUMNS.get(table).stream().sorted().map(LedgerField::getValue).forEach(columns::add);
        return columns.stream().map(column -> alias + "." + column + " AS " + alias + "_" + column).collect(Collectors.joining(","));
    }

    /** 同一快照返回当前及备用版本，再按到期时间展示历史，避免切换中重复或漏列。 */
    List<LedgerEntry> signingInventory() {
        requireTransaction();
        return jdbc.query("SELECT * FROM auth_security_signing_key WHERE authority_incarnation=?"
                        + " ORDER BY CASE status WHEN 'SIGNING' THEN 0 WHEN 'PREPARED' THEN 1 ELSE 2 END,"
                        + " expires_at DESC, id LIMIT ?",
                (rs, n) -> decode(LedgerTable.SIGNING_KEY, rs), incarnation, MAX_QUERY_ROWS);
    }

    /** 通过独立绑定摘要筛选本站 JWT 工单，固定有效期使截止顺序与登记顺序一致。 */
    List<LedgerEntry> recentKeyOperations(String binding) {
        requireTransaction();
        return jdbc.query("SELECT * FROM auth_security_operation WHERE authority_incarnation=? AND binding_digest=?"
                        + " ORDER BY expires_at DESC,id DESC LIMIT 20",
                (rs, n) -> decode(LedgerTable.OPERATION, rs), incarnation, binding);
    }

    /** 统计各表所有实例的封装版本，不对外暴露业务行标识。 */
    public Map<String, Long> references(LedgerTable table) {
        guard.verify();
        var result = new java.util.TreeMap<String, Long>();
        jdbc.query("SELECT BINARY SUBSTRING_INDEX(payload, ':', 2) AS envelope, COUNT(*) AS total FROM "
                        + table.getValue() + " GROUP BY envelope", rs -> {
            String group = rs.getString("envelope");
            String label = group != null && group.matches("1:[A-Za-z0-9_-]{1,64}") ? group : "invalid";
            result.merge(label, rs.getLong("total"), Long::sum);
        });
        return result;
    }

    /**
     * <p>一次有界换写的计数。未换写的旧密文自身就是下一批的持久待办。</p>
     * @param changed 成功数
     * @param conflicts 并发更新数
     * @param invalid 无法认证的记录数
     * @author jy
     * @since 1.0.0
     */
    public record Migration(int changed, int conflicts, int invalid) { }

    /** 只修改仍匹配原密文与代次的行，不改变业务版本、时间、索引或 AAD。 */
    Migration rewrap(LedgerTable table, int batch, int approvedMax) {
        return rewrap(table, batch, approvedMax, 0);
    }

    /** 跳过已报告的损坏记录后继续，最终退役必须重新扫描全部引用。 */
    Migration rewrap(LedgerTable table, int batch, int approvedMax, int skipped) {
        if (skipped < 0) throw new IllegalArgumentException("Invalid offset");
        if (batch <= 0 || batch > approvedMax || batch > MAX_QUERY_ROWS) throw new IllegalArgumentException("Invalid batch");
        return transaction(tx -> {
            String target = crypto.writingKey();
            var rows = jdbc.query("SELECT * FROM " + table.getValue()
                            + " WHERE authority_incarnation = ? AND BINARY SUBSTRING_INDEX(payload, ':', 2) <> BINARY ? ORDER BY id LIMIT ? OFFSET ?",
                    (rs, number) -> {
                        LedgerEntry entry;
                        try { entry = decode(table, rs); }
                        catch (IllegalStateException | IllegalArgumentException corrupt) { return null; }
                        return Map.entry(entry, rs.getString("payload"));
                    }, incarnation, "1:" + target, batch, skipped);
            int changed = 0;
            int invalid = 0;
            for (var row : rows) {
                if (row == null) { invalid++; continue; }
                if (!target.equals(crypto.writingKey())) throw unavailable();
                var entry = row.getKey();
                String fresh = crypto.encrypt(entry.payload(), aad(table, entry));
                changed += jdbc.update("UPDATE " + table.getValue()
                                + " SET payload = ?, updated_at = updated_at WHERE authority_incarnation = ? AND id = ?"
                                + " AND version = ? AND BINARY payload = BINARY ?",
                        fresh, incarnation, entry.id(), entry.version(), row.getValue());
            }
            return new Migration(changed, rows.size() - changed - invalid, invalid);
        });
    }

    private String aad(LedgerTable table, LedgerEntry entry) {
        StringBuilder value = new StringBuilder();
        for (String part : List.of(table.getValue(), entry.id(), incarnation, Long.toString(entry.version()),
                entry.expiresAt() == null ? "" : entry.expiresAt().toString())) append(value, part);
        new TreeMap<>(entry.fields()).forEach((field, part) -> { append(value, field.getValue()); append(value, part); });
        return value.toString();
    }
    private void append(StringBuilder target, String value) { target.append(value.length()).append(':').append(value); }
    private Object bind(LedgerField field, String value) {
        return field.isInstant() ? timestamp(Instant.parse(value)) : field.isNumber() ? Long.valueOf(value) : value;
    }
    private LocalDateTime timestamp(Instant value) { return value == null ? null : LocalDateTime.ofInstant(value, ZoneOffset.UTC); }
    private Instant instant(ResultSet rs, int column) throws SQLException { return rs.getObject(column, LocalDateTime.class).toInstant(ZoneOffset.UTC); }
    private void validate(LedgerTable table, LedgerEntry entry) {
        if (!COLUMNS.get(table).containsAll(entry.fields().keySet())) throw new IllegalArgumentException("Field does not belong to ledger table");
    }
    private void requireTransaction() {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) throw new IllegalStateException("Ledger transaction required");
    }
    private DataAccessResourceFailureException unavailable() { return new DataAccessResourceFailureException("Security ledger deployment gate is unavailable"); }

    private static Map<LedgerTable, Set<LedgerField>> columns() {
        return Map.of(
                LedgerTable.CONTROL, Set.of(LedgerField.SCHEMA_VERSION, LedgerField.MODE),
                LedgerTable.BINDING, Set.of(LedgerField.APP_ID, LedgerField.CLIENT_ID, LedgerField.DOMAIN, LedgerField.SLOT_EPOCH, LedgerField.CURRENT_CONTEXT),
                LedgerTable.CONTEXT, Set.of(LedgerField.APP_ID, LedgerField.SUBJECT_ID, LedgerField.CLIENT_ID, LedgerField.DOMAIN, LedgerField.GENERATION, LedgerField.CURRENT_SID, LedgerField.STATUS, LedgerField.ABSOLUTE_EXPIRES_AT),
                LedgerTable.SESSION, Set.of(LedgerField.ROOT_ID, LedgerField.SUBJECT_ID, LedgerField.CLIENT_ID, LedgerField.TENANT_ID, LedgerField.GENERATION, LedgerField.CREDENTIAL_VERSION, LedgerField.STATUS, LedgerField.ABSOLUTE_EXPIRES_AT),
                LedgerTable.TOKEN, Set.of(LedgerField.ROOT_ID, LedgerField.SID, LedgerField.FAMILY_ID, LedgerField.TOKEN_TYPE, LedgerField.GENERATION, LedgerField.STATUS),
                LedgerTable.OPERATION, Set.of(LedgerField.ROOT_ID, LedgerField.BINDING_DIGEST, LedgerField.CLIENT_ID, LedgerField.REQUEST_DIGEST, LedgerField.RESULT_SID, LedgerField.GENERATION, LedgerField.LEASE_FENCE, LedgerField.STATUS, LedgerField.LEASE_UNTIL, LedgerField.RECOVERY_EXPIRES_AT, LedgerField.DELIVERED_AT),
                LedgerTable.SCOPE, Set.of(LedgerField.SUBJECT_ID, LedgerField.CLIENT_ID, LedgerField.TENANT_ID, LedgerField.SCOPE_EPOCH, LedgerField.STATUS),
                LedgerTable.OUTBOX, Set.of(LedgerField.OPERATION_ID, LedgerField.ROOT_ID, LedgerField.STATUS, LedgerField.ATTEMPTS, LedgerField.LEASE_FENCE, LedgerField.AVAILABLE_AT, LedgerField.LEASE_UNTIL),
                LedgerTable.SIGNING_KEY, Set.of(LedgerField.STATUS, LedgerField.RETIRE_AFTER));
    }
}
