package com.ingot.perf;

import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.Period;
import jdk.jfr.StackTrace;

/** A classified ingress arrival or a clock sample used to verify recording coverage. */
@Name(ArrivalEvent.NAME)
@Label("Session ledger ingress")
@StackTrace(false)
@Period("1 s")
final class ArrivalEvent extends Event {
    static final String NAME = "com.ingot.perf.ArrivalEvent";
    static final String GATEWAY = "gateway";
    static final String REFRESH = "refresh";

    String stream;
    boolean heartbeat;
}
