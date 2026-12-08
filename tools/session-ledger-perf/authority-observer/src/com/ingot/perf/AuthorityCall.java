package com.ingot.perf;

import jdk.jfr.Category;
import jdk.jfr.Event;
import jdk.jfr.Label;
import jdk.jfr.Name;
import jdk.jfr.StackTrace;

/** Caller-side session authority timing with fixed, non-sensitive labels. */
@Name(AuthorityCall.NAME)
@Label("Session authority caller round trip")
@Category({"Ingot", "Session Ledger"})
@StackTrace(false)
public final class AuthorityCall extends Event {
    public static final String NAME = "com.ingot.perf.AuthorityCall";

    @Label("Caller service") public String caller;
    @Label("Operation") public String operation;
    @Label("Completion") public String outcome;
}
