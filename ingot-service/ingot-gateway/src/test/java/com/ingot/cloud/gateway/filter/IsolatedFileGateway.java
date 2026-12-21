package com.ingot.cloud.gateway.filter;

import java.util.List;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.ingot.cloud.gateway.config.GatewayBffProperties;
import com.ingot.cloud.gateway.filter.auth.internal.ReactiveSessionAuthority;
import com.ingot.framework.commons.model.bff.*;
import com.ingot.framework.commons.model.iam.AuthorizationDomain;
import org.springframework.cloud.gateway.filter.*;
import org.springframework.cloud.gateway.filter.factory.StripPrefixGatewayFilterFactory;
import org.springframework.cloud.gateway.filter.headers.*;
import org.springframework.cloud.gateway.handler.FilteringWebHandler;
import org.springframework.cloud.gateway.route.Route;
import org.springframework.cloud.gateway.support.ServerWebExchangeUtils;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import reactor.core.publisher.Mono;

import static org.mockito.Mockito.*;

/**
 * <p>联调运行真实 Gateway 转发和 BFF 会话过滤器，Auth 账本使用隔离替身。</p>
 * @author jy
 * @since 1.0.0
 */
public final class IsolatedFileGateway {
    /** 启动本地联调网关，不使用 Nacos 或外部会话。 */
    public static void main(String[] args) {
        var authority=mock(ReactiveSessionAuthority.class);
        when(authority.bff(any())).thenAnswer(call->{
            BffLedgerCommand command=call.getArgument(0);
            if (!command.getId().equals(System.getenv("FC1_SESSION"))) return Mono.empty();
            var session=new BffSession();
            session.setSid("test-only");
            session.setDomain("TENANT");
            session.setClientId("tenant-admin-client");
            session.setTransactionId("fixture-context");
            session.setTenantId("43");
            session.setAccessToken(System.getenv("FC1_MOCK_TOKEN"));
            var ledger=new BffLedgerResult();
            ledger.setSession(session);
            return Mono.just(ledger);
        });
        var props=new GatewayBffProperties();
        props.setApps(List.of(
                BffAppContextFilterTest.app("tenant-admin",AuthorizationDomain.TENANT,"https://127.0.0.1:19413"),
                BffAppContextFilterTest.app("platform-admin",AuthorizationDomain.PLATFORM,"https://127.0.0.1:19416")));
        props.validateProductionRegistry();
        var lists=new org.springframework.beans.factory.ObjectProvider<List<HttpHeadersFilter>>() {
            @Override public List<HttpHeadersFilter> getObject() { return List.of(new RemoveHopByHopHeadersFilter()); }
        };
        class Evidence implements GlobalFilter, org.springframework.core.Ordered {
            @Override public int getOrder() { return 100; }
            @Override public Mono<Void> filter(org.springframework.web.server.ServerWebExchange exchange,GatewayFilterChain chain) {
            var request=exchange.getRequest();
            boolean check=request.getPath().value().equals("/inner/file/v1/transfer-checks");
            long length=request.getHeaders().getContentLength();
            System.out.println("FC1 "+(check?"preflight":"control")+" "+request.getMethod()+" "+length);
            if (request.getPath().value().endsWith("/thumbnails/batch")) {
                exchange.getResponse().beforeCommit(()->{
                    if (org.springframework.http.HttpStatus.OK.equals(exchange.getResponse().getStatusCode()))
                        System.out.println("FC1-BATCH "+length+" "+exchange.getResponse().getHeaders().getContentLength());
                    return Mono.empty();
                });
            }
            String failure=request.getHeaders().getFirst("X-Fixture-Failure");
            if (check && "password".equals(failure)) {
                exchange.getResponse().setStatusCode(org.springframework.http.HttpStatus.FORBIDDEN);
                exchange.getResponse().getHeaders().set("X-FC-Error","PasswordChangeRequired");
                return exchange.getResponse().setComplete();
            }
            if (check && failure!=null && List.of("403","413","429","503").contains(failure)) {
                exchange.getResponse().setStatusCode(org.springframework.http.HttpStatus.valueOf(Integer.parseInt(failure)));
                if ("429".equals(failure)) exchange.getResponse().getHeaders().set("Retry-After","2");
                return exchange.getResponse().setComplete();
            }
            return chain.filter(exchange);
            }
        }
        var evidence=new Evidence();
        var handler=new FilteringWebHandler(List.of(new RequestGlobalFilter(),new FileEdgeFilter(true,System.getenv("FC1_EDGE_SECRET")),
                new BffAppContextFilter(props),new SessionTokenRelayFilter(authority,new ObjectMapper(),props),
                new NettyWriteResponseFilter(List.of()),new RouteToRequestUrlFilter(),
                evidence,
                new NettyRoutingFilter(reactor.netty.http.client.HttpClient.create(),lists,
                        new org.springframework.cloud.gateway.config.HttpClientProperties())));
        var forward=WebHttpHandlerBuilder.webHandler(exchange->{
            String path=exchange.getRequest().getPath().value();
            String page=exchange.getRequest().getHeaders().getFirst("X-Fixture-Page");
            if (page!=null && List.of("401","403","404","410","429","503").contains(page)) {
                exchange.getResponse().setStatusCode(org.springframework.http.HttpStatus.valueOf(Integer.parseInt(page)));
                return exchange.getResponse().setComplete();
            }
            boolean check=path.equals("/inner/file/v1/transfer-checks");
            if (!check && !path.startsWith("/file/v1/")) {
                exchange.getResponse().setStatusCode(org.springframework.http.HttpStatus.NOT_FOUND);
                return exchange.getResponse().setComplete();
            }
            var route=Route.async().id(check?"fc1-preflight":"fc1-file").uri("http://127.0.0.1:19414").predicate(x->true);
            if (!check) route.filter(new OrderedGatewayFilter(new StripPrefixGatewayFilterFactory().apply(c->c.setParts(1)),1));
            exchange.getAttributes().put(ServerWebExchangeUtils.GATEWAY_ROUTE_ATTR,route.build());
            return handler.handle(exchange);
        }).build();
        reactor.netty.http.server.HttpServer.create().port(19415).handle(new ReactorHttpHandlerAdapter(forward))
                .bindNow().onDispose().block();
    }
}
