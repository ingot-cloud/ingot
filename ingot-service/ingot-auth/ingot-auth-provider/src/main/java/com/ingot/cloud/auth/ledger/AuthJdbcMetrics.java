package com.ingot.cloud.auth.ledger;

import java.sql.SQLException;
import java.util.concurrent.TimeUnit;
import com.alibaba.druid.filter.FilterChain;
import com.alibaba.druid.filter.FilterEventAdapter;
import com.alibaba.druid.pool.DruidDataSource;
import com.alibaba.druid.pool.DruidPooledConnection;
import com.alibaba.druid.pool.GetConnectionTimeoutException;
import com.alibaba.druid.proxy.jdbc.ConnectionProxy;
import com.alibaba.druid.proxy.jdbc.ResultSetProxy;
import com.alibaba.druid.proxy.jdbc.StatementProxy;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

/**
 * <p>Auth 数据源耗时。仅记录阶段和结果，原连接及 Spring 事务绑定保持不变。</p>
 * @author jy
 * @since 1.0.0
 */
public final class AuthJdbcMetrics extends FilterEventAdapter {
    private static final String START = AuthJdbcMetrics.class.getName() + ".start";
    private static final String NAME = "ingot.auth.jdbc.duration";
    private final Stage acquire;
    private final Stage hold;
    private final Stage execute;
    private final Stage commit;
    private final Timer timeout;

    /** 在连接池初始化前注册固定维度，避免按语句或连接创建指标。 */
    public AuthJdbcMetrics(MeterRegistry registry) {
        acquire = new Stage(registry, "acquire");
        hold = new Stage(registry, "hold");
        execute = new Stage(registry, "execute");
        commit = new Stage(registry, "commit");
        timeout = registry.timer(NAME, "stage", "acquire", "outcome", "timeout");
    }

    private record Stage(Timer success, Timer failure) {
        Stage(MeterRegistry registry, String stage) {
            this(registry.timer(NAME, "stage", stage, "outcome", "success"),
                    registry.timer(NAME, "stage", stage, "outcome", "failure"));
        }
    }

    private static void record(Timer timer, long start) {
        try {
            timer.record(System.nanoTime() - start, TimeUnit.NANOSECONDS);
        } catch (RuntimeException ignored) {
            // 观测故障不能改变借还连接、SQL 异常或提交结果。
        }
    }

    @Override
    public DruidPooledConnection dataSource_getConnection(FilterChain chain, DruidDataSource pool, long maxWait)
            throws SQLException {
        long start = System.nanoTime();
        try {
            var connection = chain.dataSource_connect(pool, maxWait);
            connection.setConnectedTimeNano();
            record(acquire.success(), start);
            return connection;
        } catch (SQLException | RuntimeException failure) {
            record(failure instanceof GetConnectionTimeoutException ? timeout : acquire.failure(), start);
            throw failure;
        }
    }

    @Override
    public void dataSource_releaseConnection(FilterChain chain, DruidPooledConnection connection) throws SQLException {
        long start = connection.getConnectedTimeNano();
        boolean released = false;
        try {
            chain.dataSource_recycle(connection);
            released = true;
        } finally {
            if (start != 0) record(released ? hold.success() : hold.failure(), start);
        }
    }

    @Override
    public void connection_commit(FilterChain chain, ConnectionProxy connection) throws SQLException {
        long start = System.nanoTime();
        boolean committed = false;
        try {
            chain.connection_commit(connection);
            committed = true;
        } finally {
            record(committed ? commit.success() : commit.failure(), start);
        }
    }

    // 与 Druid 自带的 StatFilter 共存，不覆盖其 LastExecuteStartNano。
    private void begin(StatementProxy statement) {
        statement.putAttribute(START, System.nanoTime());
    }

    private void finish(StatementProxy statement, Timer timer) {
        if (statement.getAttributes().remove(START) instanceof Long start) record(timer, start);
    }

    @Override protected void statementExecuteBefore(StatementProxy statement, String sql) { begin(statement); }
    @Override protected void statementExecuteAfter(StatementProxy statement, String sql, boolean result) {
        finish(statement, execute.success());
    }
    @Override protected void statementExecuteQueryBefore(StatementProxy statement, String sql) { begin(statement); }
    @Override protected void statementExecuteQueryAfter(StatementProxy statement, String sql, ResultSetProxy result) {
        finish(statement, execute.success());
    }
    @Override protected void statementExecuteUpdateBefore(StatementProxy statement, String sql) { begin(statement); }
    @Override protected void statementExecuteUpdateAfter(StatementProxy statement, String sql, int count) {
        finish(statement, execute.success());
    }
    @Override protected void statementExecuteBatchBefore(StatementProxy statement) { begin(statement); }
    @Override protected void statementExecuteBatchAfter(StatementProxy statement, int[] result) {
        finish(statement, execute.success());
    }
    @Override protected void statement_executeErrorAfter(StatementProxy statement, String sql, Throwable error) {
        finish(statement, execute.failure());
    }
}
