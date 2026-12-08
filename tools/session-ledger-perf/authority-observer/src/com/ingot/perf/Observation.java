package com.ingot.perf;

import java.lang.reflect.Method;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;
import jdk.jfr.EventType;

/** Records the caller boundary using JFR. Reactor remains in the application's class loader. */
public final class Observation {
    private static final EventType EVENT_TYPE = EventType.getEventType(AuthorityCall.class);
    private static final AtomicBoolean REACTIVE_SETUP_ERROR = new AtomicBoolean();
    private static volatile String caller;

    private static final ClassValue<ReactiveMethods> METHODS = new ClassValue<>() {
        @Override
        protected ReactiveMethods computeValue(Class<?> source) {
            try {
                var mono = Class.forName("reactor.core.publisher.Mono", false, source.getClassLoader());
                return new ReactiveMethods(mono.getMethod("defer", Supplier.class),
                        mono.getMethod("doOnSuccess", Consumer.class),
                        mono.getMethod("doOnError", Consumer.class),
                        mono.getMethod("doOnCancel", Runnable.class));
            } catch (ReflectiveOperationException error) {
                throw new IllegalStateException("Reactor observation methods are unavailable", error);
            }
        }
    };

    private Observation() {}

    static void configure(String service) {
        caller = service;
    }

    /** Starts one observation when the event is enabled. */
    public static AuthorityCall begin(String operation) {
        if (!EVENT_TYPE.isEnabled()) return null;
        var event = new AuthorityCall();
        event.caller = caller;
        event.operation = operation;
        event.begin();
        return event;
    }

    /** Records an outcome without inspecting the payload or exception message. */
    public static void complete(AuthorityCall event, String outcome) {
        if (event == null) return;
        event.end();
        event.outcome = outcome;
        event.commit();
    }

    /** Retains the original publisher and starts a fresh observation at each subscription. */
    public static Object reactive(Object source, String operation) {
        if (source == null) return null;
        try {
            var methods = METHODS.get(source.getClass());
            Supplier<Object> subscribe = () -> observeSubscription(source, operation, methods);
            return methods.defer().invoke(null, subscribe);
        } catch (ReflectiveOperationException | RuntimeException error) {
            reportReactiveSetupError(error);
            return source;
        }
    }

    private static Object observeSubscription(Object source, String operation, ReactiveMethods methods) {
        var event = begin(operation);
        if (event == null) return source;
        var completed = new AtomicBoolean();
        try {
            Consumer<Object> success = value -> finishOnce(completed, event, value == null ? "empty" : "returned");
            Consumer<Throwable> failure = error -> finishOnce(completed, event, "error");
            Runnable cancel = () -> finishOnce(completed, event, "cancelled");
            var onSuccess = methods.success().invoke(source, success);
            var onError = methods.failure().invoke(onSuccess, failure);
            return methods.cancel().invoke(onError, cancel);
        } catch (ReflectiveOperationException | RuntimeException error) {
            reportReactiveSetupError(error);
            return source;
        }
    }

    private static void finishOnce(AtomicBoolean completed, AuthorityCall event, String outcome) {
        if (completed.compareAndSet(false, true)) {
            complete(event, outcome);
        }
    }

    private static void reportReactiveSetupError(Exception error) {
        if (REACTIVE_SETUP_ERROR.compareAndSet(false, true)) {
            System.err.println("Session authority observer could not register Reactor timing: " + error.getClass().getSimpleName());
        }
    }

    private record ReactiveMethods(Method defer, Method success, Method failure, Method cancel) {}
}
