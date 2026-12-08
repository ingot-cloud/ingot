package com.ingot.perf;

import java.lang.reflect.Method;
import jdk.jfr.EventType;
import jdk.jfr.FlightRecorder;

/** Reads only the measurement classification and fixed OAuth endpoint metadata. */
public final class ArrivalObservation {
    private static final String HEADER = "X-Ingot-Perf-Arrival";
    private static final String TOKEN_PATH = "/oauth2/token";
    private static final EventType EVENT = EventType.getEventType(ArrivalEvent.class);

    private static final ClassValue<GatewayRequest> GATEWAY_REQUEST = new ClassValue<>() {
        @Override
        protected GatewayRequest computeValue(Class<?> type) {
            try {
                // Reactor's concrete request can be package private, so use its public interface.
                var request = type.getClassLoader().loadClass("org.springframework.http.server.reactive.ServerHttpRequest");
                var getHeaders = request.getMethod("getHeaders");
                return new GatewayRequest(getHeaders, getHeaders.getReturnType().getMethod("getFirst", String.class));
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("Gateway arrival metadata unavailable", error);
            }
        }
    };
    private static final ClassValue<AuthRequest> AUTH_REQUEST = new ClassValue<>() {
        @Override
        protected AuthRequest computeValue(Class<?> type) {
            try {
                return new AuthRequest(type.getMethod("getHeader", String.class), type.getMethod("getMethod"),
                        type.getMethod("getRequestURI"));
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("Auth arrival metadata unavailable", error);
            }
        }
    };

    private ArrivalObservation() {}

    static void start(String stream) {
        FlightRecorder.addPeriodicEvent(ArrivalEvent.class, () -> record(stream, true));
    }

    /** Reads the ingress tag from a WebFlux request before filters can respond. */
    public static void gateway(Object request) throws ReflectiveOperationException {
        if (!EVENT.isEnabled()) return;
        var methods = GATEWAY_REQUEST.get(request.getClass());
        if (ArrivalEvent.GATEWAY.equals(methods.firstHeader.invoke(methods.headers.invoke(request), HEADER))) {
            record(ArrivalEvent.GATEWAY, false);
        }
    }

    /** Reads the ingress tag on a servlet token request without accessing its form or credentials. */
    public static void auth(Object request) throws ReflectiveOperationException {
        if (!EVENT.isEnabled()) return;
        var methods = AUTH_REQUEST.get(request.getClass());
        if (ArrivalEvent.REFRESH.equals(methods.header.invoke(request, HEADER))
                && "POST".equals(methods.method.invoke(request)) && TOKEN_PATH.equals(methods.uri.invoke(request))) {
            record(ArrivalEvent.REFRESH, false);
        }
    }

    private static void record(String stream, boolean heartbeat) {
        var event = new ArrivalEvent();
        event.stream = stream;
        event.heartbeat = heartbeat;
        event.commit();
    }

    private record GatewayRequest(Method headers, Method firstHeader) {}
    private record AuthRequest(Method header, Method method, Method uri) {}
}
