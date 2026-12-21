package com.ingot.framework.security.file;

import java.time.Duration;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import com.alibaba.druid.pool.DruidDataSource;
import com.zaxxer.hikari.HikariDataSource;
import com.ingot.framework.commons.model.bff.FileWork;
import org.aopalliance.intercept.MethodInterceptor;
import org.springframework.aop.framework.ProxyFactory;
import org.springframework.beans.factory.*;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.*;

/** 保持事务管理器、ORM、JdbcTemplate 共用同一个路由对象，仅在首次取连接时选择用途。 */
@Configuration(proxyBeanMethods=false)
@ConditionalOnProperty(name="ingot.file-isolation.enabled",havingValue="true")
public class FilePools {
    /** 可选主库 CPU 分区。只允许预置组名，不从请求或运行配置拼接 SQL。 */
    static final String FILE_GROUP_SQL = "SET RESOURCE GROUP FC3_F";
    private static final String GROUP_ENABLED = "ingot.file-isolation.mysql-resource-group-enabled";

    /** 每次创建物理连接均由驱动执行。分组失败时 Hikari 拒绝交付本次连接。 */
    static void configureGroup(HikariDataSource pool, boolean enabled) {
        if (enabled) {
            // Hikari 只支持一条 init SQL。先由 Connector/J 设置会话上限，不启用多语句。
            String url = pool.getJdbcUrl();
            if (url == null || url.toLowerCase(java.util.Locale.ROOT).contains("sessionvariables")) {
                throw new IllegalArgumentException("File group requires unambiguous session limits");
            }
            pool.addDataSourceProperty("sessionVariables","innodb_lock_wait_timeout=1,max_execution_time=1000");
            pool.setConnectionInitSql(FILE_GROUP_SQL);
        } else {
            pool.setConnectionInitSql("SET SESSION innodb_lock_wait_timeout=1, SESSION max_execution_time=1000");
        }
    }

    @Bean static Router filePoolRouter(Environment env) {
        return new Router(Binder.get(env).bind("ingot.file-isolation",FileIsolation.Limits.class).get(),
                env.getProperty(GROUP_ENABLED, Boolean.class, false));
    }

    static final class Router implements BeanPostProcessor, SmartInitializingSingleton, DisposableBean {
        private final FileIsolation.Limits limits;
        private final boolean resourceGroup;
        private HikariDataSource jdbc;
        private LettuceConnectionFactory redis;
        private final Semaphore redisPermits;

        Router(FileIsolation.Limits limits, boolean resourceGroup) {
            this.resourceGroup=resourceGroup;
            this.limits=limits;
            redisPermits=new Semaphore(limits.redis().file());
        }

        @Override public Object postProcessAfterInitialization(Object bean,String name) {
            if (bean instanceof DataSource source && "dataSource".equals(name)) {
                if (!(source instanceof DruidDataSource business)) throw new IllegalArgumentException("File pool requires Druid");
                var budget=limits.jdbc();
                long configured=(long)business.getMaxActive()*budget.replicas();
                if (configured<budget.reserved() || configured+(long)budget.file()*budget.replicas()+budget.overhead()>budget.total())
                    throw new IllegalArgumentException("JDBC capacity exceeds plan");
                if (!business.getUrl().startsWith("jdbc:mysql://")) throw new IllegalArgumentException("Expected authoritative MySQL");
                jdbc=new HikariDataSource();
                jdbc.setPoolName("file-receiver");
                // 驱动优先使用 URL 中的参数，不能继承业务池较长的网络等待上限。
                jdbc.setJdbcUrl(business.getUrl()
                        .replaceAll("(?i)([?&])socketTimeout=[^&]*", "$1socketTimeout=1500")
                        .replaceAll("(?i)([?&])connectTimeout=[^&]*", "$1connectTimeout=500"));
                jdbc.setUsername(business.getUsername());
                jdbc.setPassword(business.getPassword());
                jdbc.setMinimumIdle(0);
                jdbc.setMaximumPoolSize(budget.file());
                jdbc.setConnectionTimeout(250);
                jdbc.setValidationTimeout(250);
                jdbc.setInitializationFailTimeout(-1);
                jdbc.addDataSourceProperty("socketTimeout","1500");
                jdbc.addDataSourceProperty("connectTimeout","500");
                configureGroup(jdbc, resourceGroup);
                return route(bean, call -> {
                    if (!FileWork.active() || !"getConnection".equals(call.getMethod().getName())) return call.proceed();
                    if (call.getArguments().length!=0 || FileWork.remaining(250)<250) throw new java.sql.SQLTimeoutException();
                    return jdbc.getConnection();
                });
            }
            if (bean instanceof RedisConnectionFactory && "redisConnectionFactory".equals(name)) {
                if (!(bean instanceof LettuceConnectionFactory business) || business.isClusterAware()
                        || business.isRedisSentinelAware() || business.getSocketConfiguration()!=null)
                    throw new IllegalArgumentException("Dedicated file Redis requires a standalone Lettuce endpoint");
                var options=LettuceClientConfiguration.builder().commandTimeout(Duration.ofMillis(500));
                if (business.getClientConfiguration().isUseSsl()) options.useSsl();
                // 单独的共享原生连接。同步调用数在接收器处受限，不能借用业务客户端或连接池。
                redis=new LettuceConnectionFactory(business.getStandaloneConfiguration(),options.build());
                redis.afterPropertiesSet();
                return route(bean, call -> {
                    if (!FileWork.active() || !"getConnection".equals(call.getMethod().getName())) return call.proceed();
                    if (FileWork.remaining(500)==0 || !redisPermits.tryAcquire())
                        throw new org.springframework.dao.QueryTimeoutException("File Redis capacity");
                    try {
                        var lease = new AtomicBoolean();
                        return route(redis.getConnection(), method -> {
                            if (!"close".equals(method.getMethod().getName())) return method.proceed();
                            if (!lease.compareAndSet(false,true)) return null;
                            try { return method.proceed(); }
                            finally { redisPermits.release(); }
                        });
                    } catch (RuntimeException failure) {
                        redisPermits.release();
                        throw failure;
                    }
                });
            }
            return bean;
        }

        private static Object route(Object original,MethodInterceptor select) {
            var proxy=new ProxyFactory(original);
            proxy.addAdvice(select);
            return proxy.getProxy();
        }

        @Override public void afterSingletonsInstantiated() {
            if (jdbc==null || redis==null) throw new IllegalStateException("Missing isolated JDBC or Redis pool");
        }

        @Override public void destroy() {
            if (redis!=null) redis.destroy();
            if (jdbc!=null) jdbc.close();
        }
    }
}
