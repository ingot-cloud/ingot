package com.ingot.perf;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Set;
import jdk.jfr.consumer.RecordingFile;

/** Exports one time window as the assessor's authority observation array. */
public final class ExportAuthority {
    private static final Set<String> OPERATIONS = Set.of("access", "bff");
    private static final Set<String> OUTCOMES = Set.of("returned", "empty", "error", "cancelled");

    private ExportAuthority() {}

    /** Arguments are operation, inclusive epoch-ms start, exclusive epoch-ms end, and JFR files. */
    public static void main(String[] args) throws IOException {
        if (args.length < 4 || !OPERATIONS.contains(args[0])) {
            throw new IllegalArgumentException("Usage: ExportAuthority access|bff FROM_MS UNTIL_MS RECORDING [RECORDING...]");
        }
        var from = Instant.ofEpochMilli(Long.parseLong(args[1]));
        var until = Instant.ofEpochMilli(Long.parseLong(args[2]));
        if (!until.isAfter(from)) throw new IllegalArgumentException("Empty export window");
        var operation = args[0];
        var endpoint = operation.equals("access") ? "/inner/session-authority/access" : "/inner/session-authority/bff-command";
        var files = new LinkedHashSet<Path>();
        for (int index = 3; index < args.length; index++) {
            if (!files.add(Path.of(args[index]).toRealPath())) {
                throw new IllegalArgumentException("A recording was supplied more than once");
            }
        }
        PrintStream output = System.out;
        output.print("[");
        boolean written = false;
        for (var file : files) {
            try (var recording = new RecordingFile(file)) {
                while (recording.hasMoreEvents()) {
                    var event = recording.readEvent();
                    if (!event.getEventType().getName().equals(AuthorityCall.NAME)) continue;
                    var started = event.getStartTime();
                    if (started.isBefore(from) || !started.isBefore(until)
                            || !operation.equals(event.getString("operation"))) continue;
                    var caller = event.getString("caller");
                    var outcome = event.getString("outcome");
                    if (caller == null || !caller.matches("[a-z][a-z0-9-]{0,31}") || outcome == null || !OUTCOMES.contains(outcome)) {
                        throw new IllegalArgumentException("Invalid authority observation labels");
                    }
                    if (written) output.print(",");
                    output.println();
                    output.printf(java.util.Locale.ROOT,
                            "  {\"caller\":\"%s\",\"endpoint\":\"%s\",\"startedAtMs\":%d,\"elapsedMs\":%.6f,\"outcome\":\"%s\"}",
                            caller, endpoint, started.toEpochMilli(), event.getDuration().toNanos() / 1_000_000.0, outcome);
                    written = true;
                }
            }
        }
        if (written) output.println();
        output.println("]");
    }
}
