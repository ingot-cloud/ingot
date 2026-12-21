package com.ingot.framework.security.file;

import java.io.IOException;
import java.net.*;
import java.net.http.*;
import java.sql.*;
import java.util.Map;
import java.util.concurrent.*;
import javax.sql.DataSource;
import com.alibaba.druid.pool.DruidDataSource;
import com.ingot.framework.commons.model.bff.FileWork;
import com.ingot.framework.core.config.CoreProperties;
import com.ingot.framework.core.utils.RequestLogAop;
import com.ingot.framework.security.file.FileIsolation.*;
import com.ingot.framework.security.oauth2.server.authorization.SessionAuthorityUnavailableException;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.mock.web.*;
import static org.junit.jupiter.api.Assertions.*;

class FileIsolationTest {
    @Test void invalidPlanCannotStealBusinessReserve() {
        assertThrows(IllegalArgumentException.class,()->new Budget(6,2,1,2,2));
        assertThrows(IllegalArgumentException.class,()->new Budget(8,0,1,1,1));
        assertThrows(IllegalArgumentException.class,()->new Budget(8,1,0,0,1));
        var budget=new Budget(8,2,1,2,2);
        assertThrows(IllegalArgumentException.class,()->new Limits(budget,budget,budget,Map.of("iam","bad")));
    }

    @Test void rejectionAndCancellationDoNotEscapeToBusinessOrPoisonTheNextRequest() {
        var guard=new FileAdmission(1);
        var meters=new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        guard.register(meters);
        var req=new MockHttpServletRequest();
        assertThrows(IOException.class,()->guard.run(req,new MockHttpServletResponse(),(input,output)->{
            assertTrue(FileWork.active());
            var response=new MockHttpServletResponse();
            guard.run(req,response,(ignored,never)->fail());
            assertEquals(429,response.getStatus());
            assertEquals("2",response.getHeader("Retry-After"));
            assertEquals("FileThrottled",response.getHeader("X-FC-Error"));
            throw new IOException("client cancelled");
        }));
        assertFalse(FileWork.active());
        assertEquals(0,guard.usage().active());
        assertEquals(1,guard.usage().peak());
        assertEquals(1,guard.usage().rejected());
        assertEquals(1,guard.usage().aborted());
        assertEquals(1,meters.get("ingot.file.receiver.rejected").functionCounter().count());
        assertEquals(1,meters.get("ingot.file.receiver.execution").functionTimer().count());
        assertEquals(0,meters.get("ingot.file.receiver.active").gauge().value());
        meters.close();
    }

    @Test void expiredInputNeverInvokesAuthority() throws Exception {
        var guard=new FileAdmission(1);
        var req=new MockHttpServletRequest();
        req.addHeader(FileWork.DEADLINE,"1000000000000");
        var response=new MockHttpServletResponse();
        guard.run(req,response,(input,output)->fail());
        assertEquals(503,response.getStatus());
        assertEquals(0,guard.usage().accepted());
    }

    @Configuration(proxyBeanMethods = false)
    @EnableAspectJAutoProxy(proxyTargetClass = true)
    static class LogConfig {}

    @Test void dedicatedAuthorityIsOutsideCredentialLoggingPointcut() {
        new ApplicationContextRunner().withUserConfiguration(LogConfig.class)
                .withBean(RequestLogAop.class, () -> new RequestLogAop(new CoreProperties()))
                .withBean(Transport.class, () -> {
                    try {
                        return new Transport(URI.create("https://127.0.0.1:1"),
                                javax.net.ssl.SSLContext.getDefault(), new com.fasterxml.jackson.databind.ObjectMapper());
                    } catch (java.security.NoSuchAlgorithmException ex) {
                        throw new IllegalStateException(ex);
                    }
                }).run(ctx -> {
                    assertNull(ctx.getStartupFailure());
                    assertFalse(org.springframework.aop.support.AopUtils.isAopProxy(ctx.getBean(Transport.class)));
                });
    }

    @Test void nestedAuthorityHasNoBusinessFallback() throws Exception {
        var transport=org.mockito.Mockito.mock(FileIsolation.Transport.class);
        org.mockito.Mockito.when(transport.resolve(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq("iam"),org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyString()))
                .thenThrow(new SessionAuthorityUnavailableException())
                .thenReturn(null);
        var props=new com.ingot.framework.commons.model.bff.SessionAuthorityClientProperties();
        props.setBaseUrl(URI.create("http://127.0.0.1:1"));
        props.setClientId("iam");
        byte[] secret=new byte[32];
        new java.security.SecureRandom().nextBytes(secret);
        props.setClientSecret(java.util.Base64.getEncoder().encodeToString(secret));
        var authority=new com.ingot.framework.security.oauth2.server.authorization.RemoteSessionAuthority(props,transport);
        try (var work=new FileWork(System.currentTimeMillis()+1500)) {
            assertThrows(SessionAuthorityUnavailableException.class,
                    ()->authority.resolveAccessToken("test","sid"));
            org.mockito.Mockito.verify(transport).resolve(org.mockito.ArgumentMatchers.any(),
                    org.mockito.ArgumentMatchers.eq("iam"),org.mockito.ArgumentMatchers.anyString(),org.mockito.ArgumentMatchers.anyString());
            // 权威成功且身份为空才表示已失效，不能混同为超时或不可用。
            assertTrue(authority.resolveAccessToken("test","sid").isEmpty());
            FileWork.markThrottled();
            var response=new MockHttpServletResponse();
            new com.ingot.framework.security.oauth2.server.resource.web.InBearerTokenAuthenticationEntryPoint()
                    .commence(new MockHttpServletRequest(),response,
                            new SessionAuthorityUnavailableException());
            assertEquals(429,response.getStatus());
            assertEquals("FileThrottled",response.getHeader("X-FC-Error"));
        }
        assertFalse(FileWork.throttled());
    }

    @Test void responseHeadersDoNotRestartTheBudget() throws Exception {
        var sent=new CountDownLatch(1);
        var stop=new CountDownLatch(1);
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),1);
        server.createContext("/",exchange->{
            try (exchange) {
                exchange.sendResponseHeaders(200,32);
                exchange.getResponseBody().write(1);
                exchange.getResponseBody().flush();
                sent.countDown();
                try { stop.await(4,TimeUnit.SECONDS); } catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            }
        });
        server.start();
        try (var client=HttpClient.newHttpClient()) {
            var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+server.getAddress().getPort()+"/"));
            long start=System.currentTimeMillis();
            try (var work=new FileWork(start+600)) {
                assertThrows(HttpTimeoutException.class,()->FileWork.send(client,request,3500));
                assertEquals(0,sent.getCount());
                assertTrue(System.currentTimeMillis()-start<1800);
            } finally { stop.countDown(); }
        } finally { server.stop(0); }
    }

    @Test @EnabledIfEnvironmentVariable(named="FC1_TEST_MYSQL",matches="[0-9]+")
    void realPoolsRetainBusinessCapacityAndTransactions(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir)
            throws Exception {
        var props=new java.util.ArrayList<String>();
        var channels=FileReceiverTest.temporaryChannels(dir);
        props.addAll(java.util.List.of("ingot.file-isolation.enabled=true",
                "ingot.file-channel.control-port="+channels.controlPort(),
                "ingot.file-channel.key-store="+channels.keyStore(),
                "ingot.file-channel.trust-store="+channels.trustStore(),
                "ingot.file-channel.peer-sha256="+channels.peerSha256(),
                "ingot.file-channel.auth-origin="+channels.authOrigin(),
                "ingot.file-channel.password="+channels.password()));
        for (String resource:java.util.List.of("jdbc","requests","redis")) {
            String prefix="ingot.file-isolation."+resource+".";
            props.addAll(java.util.List.of(prefix+"total=4",prefix+"reserved=2",prefix+"overhead=1",
                    prefix+"file=1",prefix+"replicas=1"));
        }
        new ApplicationContextRunner().withUserConfiguration(FileReceiver.class)
                .withBean(com.fasterxml.jackson.databind.ObjectMapper.class,()->new com.fasterxml.jackson.databind.ObjectMapper())
                .withPropertyValues(props.toArray(String[]::new))
                .withBean("dataSource",DruidDataSource.class,()->{
                    var db=new DruidDataSource();
                    db.setUrl("jdbc:mysql://127.0.0.1:"+System.getenv("FC1_TEST_MYSQL")+"/fc1?allowPublicKeyRetrieval=true&useSSL=false");
                    db.setUsername("root");
                    db.setPassword(System.getenv("FC1_TEST_PASSWORD"));
                    db.setMaxActive(2);
                    return db;
                })
                .withBean("redisConnectionFactory",LettuceConnectionFactory.class,()->
                        new LettuceConnectionFactory("127.0.0.1",Integer.parseInt(System.getenv("FC1_TEST_REDIS"))))
                .run(ctx->{
                    assertNull(ctx.getStartupFailure());
                    assertNotNull(ctx.getBean(Transport.class));
                    assertNotNull(ctx.getBean(FileAdmission.class));
                    DataSource db=ctx.getBean(DataSource.class);
                    var factory=ctx.getBean(RedisConnectionFactory.class);
                    try (var normal=factory.getConnection(); var business=db.getConnection()) {
                        assertEquals("PONG",normal.ping());
                        try (var work=new FileWork(System.currentTimeMillis()+5000);
                             var only=db.getConnection(); var file=factory.getConnection()) {
                            assertEquals("PONG",file.ping());
                            assertNotSame(normal.getNativeConnection(),file.getNativeConnection());
                            assertThrows(org.springframework.dao.QueryTimeoutException.class,()->factory.getConnection().close());
                            assertEquals("PONG",normal.ping());
                            try (var query=only.createStatement(); var rows=query.executeQuery("SELECT @@innodb_lock_wait_timeout")) {
                                assertTrue(rows.next());
                                assertEquals(1,rows.getInt(1));
                            }
                            try (var query=only.createStatement(); var rows=query.executeQuery("SELECT @@max_execution_time")) {
                                assertTrue(rows.next());
                                assertEquals(1000,rows.getInt(1));
                            }
                            assertThrows(SQLException.class,()->db.getConnection().close());
                            CompletableFuture.runAsync(()->{
                                try (var free=db.getConnection()) {
                                    assertTrue(free.isValid(1));
                                } catch (SQLException e) { throw new AssertionError(e); }
                            }).get(2,TimeUnit.SECONDS);
                        }
                        assertTrue(business.isValid(1));
                        assertFalse(FileWork.active());
                        String table="fc1_probe_"+java.util.UUID.randomUUID().toString().replace("-","");
                        try (var sql=business.createStatement()) {
                            sql.execute("CREATE TABLE "+table+"(id INT PRIMARY KEY) ENGINE=InnoDB");
                            try {
                                sql.executeUpdate("INSERT INTO "+table+" VALUES(1)");
                                business.setAutoCommit(false);
                                sql.executeQuery("SELECT * FROM "+table+" WHERE id=1 FOR UPDATE").close();
                                long start=System.nanoTime();
                                try (var work=new FileWork(System.currentTimeMillis()+4000);
                                     var connection=db.getConnection(); var waiter=connection.createStatement()) {
                                    connection.setAutoCommit(false);
                                    // 单独核验服务端锁等待。InnoDB 的检查粒度可能让客户端 1500ms 读取时限先到。
                                    // 先核对实际配置，仅对本次测试借用延长等待，归还时由 Hikari 恢复。
                                    assertEquals(1500, connection.getNetworkTimeout());
                                    connection.setNetworkTimeout(Runnable::run, 4000);
                                    var blocked=assertThrows(SQLException.class,()->waiter.executeUpdate(
                                            "UPDATE "+table+" SET id=2 WHERE id=1"));
                                    assertEquals(1205,blocked.getErrorCode());
                                    connection.rollback();
                                }
                                long waited=TimeUnit.NANOSECONDS.toMillis(System.nanoTime()-start);
                                assertTrue(waited<2500,"lock timeout exceeded");
                                try (var work = new FileWork(System.currentTimeMillis()+4000);
                                     var next = db.getConnection()) {
                                    assertEquals(1500, next.getNetworkTimeout());
                                }
                                System.out.println("Dedicated file JDBC lock wait ms="+waited);
                            } finally {
                                business.rollback();
                                business.setAutoCommit(true);
                                sql.execute("DROP TABLE "+table);
                            }
                        }
                        try (var work=new FileWork(System.currentTimeMillis()+3000); var next=factory.getConnection()) {
                            assertEquals("PONG",next.ping());
                            var template=new org.springframework.jdbc.core.JdbcTemplate(db);
                            var tx=new org.springframework.transaction.support.TransactionTemplate(
                                    new org.springframework.jdbc.datasource.DataSourceTransactionManager(db));
                            tx.executeWithoutResult(status->{
                                assertEquals(1,template.queryForObject("SELECT @@innodb_lock_wait_timeout",Integer.class));
                                status.setRollbackOnly();
                            });
                        }
                    }
                });
    }
}
