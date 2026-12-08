package com.ingot.perf;

import java.lang.instrument.Instrumentation;
import java.util.Optional;
import java.util.Set;
import net.bytebuddy.agent.builder.AgentBuilder;
import net.bytebuddy.asm.Advice;
import net.bytebuddy.description.type.TypeDescription;
import net.bytebuddy.dynamic.DynamicType;
import net.bytebuddy.utility.JavaModule;
import net.bytebuddy.implementation.bytecode.assign.Assigner;

import static net.bytebuddy.matcher.ElementMatchers.named;
import static net.bytebuddy.matcher.ElementMatchers.takesArgument;
import static net.bytebuddy.matcher.ElementMatchers.takesArguments;

/** Startup-only probe for the versioned application caller methods used in P03. */
public final class AuthorityAgent {
    private static final String RESOURCE = "com.ingot.framework.security.oauth2.server.authorization.RemoteSessionAuthority";
    private static final String GATEWAY = "com.ingot.cloud.gateway.filter.auth.internal.ReactiveSessionAuthority";
    private static final String BFF = "com.ingot.cloud.bff.service.LoginTransactionService";
    private static final String COMMAND = "com.ingot.framework.commons.model.bff.BffLedgerCommand";
    private static final String WEB_ADAPTER = "org.springframework.web.server.adapter.HttpWebHandlerAdapter";
    private static final String SERVLET_VALVE = "org.apache.catalina.core.StandardEngineValve";
    private static final String ARRIVAL_OPTION = "+arrivals";
    private static final Set<String> CALLERS = Set.of("gateway", "bff", "auth", "iam", "member", "security");

    private AuthorityAgent() {}

    /** Installs read-only timing for the named authority caller. */
    public static void premain(String option, Instrumentation instrumentation) {
        boolean arrivals = option != null && option.endsWith(ARRIVAL_OPTION);
        String caller = arrivals ? option.substring(0, option.length() - ARRIVAL_OPTION.length()) : option;
        if (caller == null || !CALLERS.contains(caller)) {
            throw new IllegalArgumentException("Authority observer requires a registered service alias");
        }
        Observation.configure(caller);
        var agent = new AgentBuilder.Default().disableClassFormatChanges()
                .with(new TransformLog())
                .type(named(RESOURCE))
                .transform((builder, type, loader, module, domain) -> builder.visit(Advice.to(ResourceTiming.class)
                        .on(named("resolveAccessToken").and(takesArguments(String.class, String.class)))))
                .type(named(GATEWAY))
                .transform((builder, type, loader, module, domain) -> builder.visit(Advice.to(GatewayTiming.class)
                        .on(named("access").and(takesArguments(String.class, String.class))
                                .or(named("bff").and(takesArguments(1)).and(takesArgument(0, named(COMMAND)))))))
                .type(named(BFF))
                .transform((builder, type, loader, module, domain) -> builder.visit(Advice.to(BffTiming.class)
                        .on(named("execute").and(takesArguments(1)).and(takesArgument(0, named(COMMAND))))));
        if (arrivals) {
            if ("gateway".equals(caller)) {
                ArrivalObservation.start(ArrivalEvent.GATEWAY);
                agent = agent.type(named(WEB_ADAPTER))
                        .transform((typeBuilder, type, loader, module, domain) -> typeBuilder.visit(Advice.to(WebArrival.class)
                                .on(named("handle").and(takesArguments(2)).and(takesArgument(0,
                                        named("org.springframework.http.server.reactive.ServerHttpRequest"))))));
            } else if ("auth".equals(caller)) {
                ArrivalObservation.start(ArrivalEvent.REFRESH);
                agent = agent.type(named(SERVLET_VALVE))
                        .transform((typeBuilder, type, loader, module, domain) -> typeBuilder.visit(Advice.to(ServletArrival.class)
                                .on(named("invoke").and(takesArguments(2)).and(takesArgument(0,
                                        named("org.apache.catalina.connector.Request"))))));
            } else {
                throw new IllegalArgumentException("Arrival observation requires gateway or auth");
            }
        }
        agent.installOn(instrumentation);
    }

    /** Observes a tagged request before reactive Gateway filters run. */
    public static final class WebArrival {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void enter(@Advice.Argument(0) Object request) throws ReflectiveOperationException {
            ArrivalObservation.gateway(request);
        }
    }

    /** Observes a tagged token request before servlet application filters run. */
    public static final class ServletArrival {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static void enter(@Advice.Argument(0) Object request) throws ReflectiveOperationException {
            ArrivalObservation.auth(request);
        }
    }

    /** Records a synchronous access call that reached the transport path. */
    public static final class ResourceTiming {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static AuthorityCall enter(@Advice.Argument(0) String access, @Advice.Argument(1) String sid) {
            return access == null || sid == null ? null : Observation.begin("access");
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void exit(@Advice.Enter AuthorityCall event, @Advice.Thrown Throwable failure,
                                @Advice.Return Optional<?> result) {
            Observation.complete(event, failure != null ? "error" : result == null || result.isEmpty() ? "empty" : "returned");
        }
    }

    /** Adds subscriber-scoped timing to the reactive Gateway calls. */
    public static final class GatewayTiming {
        @Advice.OnMethodExit(suppress = Throwable.class)
        public static void exit(@Advice.Origin("#m") String method,
                                @Advice.Return(readOnly = false, typing = Assigner.Typing.DYNAMIC) Object source) {
            source = Observation.reactive(source, method.equals("access") ? "access" : "bff");
        }
    }

    /** Records the BFF Feign adapter independently of AT access calls. */
    public static final class BffTiming {
        @Advice.OnMethodEnter(suppress = Throwable.class)
        public static AuthorityCall enter() {
            return Observation.begin("bff");
        }

        @Advice.OnMethodExit(onThrowable = Throwable.class, suppress = Throwable.class)
        public static void exit(@Advice.Enter AuthorityCall event, @Advice.Thrown Throwable failure) {
            Observation.complete(event, failure == null ? "returned" : "error");
        }
    }

    private static final class TransformLog extends AgentBuilder.Listener.Adapter {
        @Override
        public void onTransformation(TypeDescription type, ClassLoader loader, JavaModule module,
                                     boolean loaded, DynamicType dynamicType) {
            System.err.println("Session authority observer instrumented " + type.getName());
        }

        @Override
        public void onError(String type, ClassLoader loader, JavaModule module, boolean loaded, Throwable error) {
            if (Set.of(RESOURCE, GATEWAY, BFF, WEB_ADAPTER, SERVLET_VALVE).contains(type)) {
                System.err.println("Session authority observer could not instrument " + type + ": " + error.getClass().getSimpleName());
            }
        }
    }
}
