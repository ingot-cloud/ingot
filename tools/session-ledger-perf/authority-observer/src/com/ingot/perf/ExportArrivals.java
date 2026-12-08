package com.ingot.perf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import jdk.jfr.consumer.RecordingFile;

/** Exports ingress arrival counts in the UTC window used by the load runner. */
public final class ExportArrivals {
    private static final int SECOND_MS = 1_000;
    private static final long MAX_HEARTBEAT_GAP_MS = 3_000;
    private static final String NO_REFRESH = "--no-refresh";

    private ExportArrivals() {}

    /** Produces one row per second after checking that each recording covers the entire interval. */
    public static void main(String[] args) throws IOException {
        if (args.length != 4) {
            throw new IllegalArgumentException("Usage: ExportArrivals START_MS SECONDS GATEWAY_JFR AUTH_JFR_OR_--no-refresh");
        }
        long start = Long.parseLong(args[0]);
        int seconds = Integer.parseInt(args[1]);
        if (start <= MAX_HEARTBEAT_GAP_MS || seconds < 1 || seconds > 7_200) {
            throw new IllegalArgumentException("Invalid measurement window");
        }
        long end = Math.addExact(start, (long) seconds * SECOND_MS);
        var gatewayFile = Path.of(args[2]);
        int[] gateway = read(gatewayFile, ArrivalEvent.GATEWAY, start, end, seconds);
        int[] refresh = new int[seconds];
        if (!args[3].equals(NO_REFRESH)) {
            var authFile = Path.of(args[3]);
            if (Files.isSameFile(gatewayFile, authFile)) throw new IllegalArgumentException("Duplicate arrival recording");
            refresh = read(authFile, ArrivalEvent.REFRESH, start, end, seconds);
        }
        System.out.println("[");
        for (int i = 0; i < seconds; i++) {
            System.out.printf("  {\"offsetSeconds\":%d,\"gateway\":%d,\"refresh\":%d}%s%n",
                    i, gateway[i], refresh[i], i + 1 < seconds ? "," : "");
        }
        System.out.println("]");
    }

    private static int[] read(Path path, String stream, long start, long end, int seconds) throws IOException {
        var buckets = new int[seconds];
        var heartbeats = new ArrayList<Long>();
        try (var recording = new RecordingFile(path)) {
            while (recording.hasMoreEvents()) {
                var event = recording.readEvent();
                String name = event.getEventType().getName();
                if (name.equals("jdk.DataLoss")) throw new IOException("Lost JFR data in " + stream + " recording");
                if (!name.equals(ArrivalEvent.NAME)) continue;
                if (!event.getString("stream").equals(stream)) throw new IOException("Unexpected arrival stream");
                long time = event.getStartTime().toEpochMilli();
                if (event.getBoolean("heartbeat")) {
                    if (time >= start - MAX_HEARTBEAT_GAP_MS && time - MAX_HEARTBEAT_GAP_MS <= end) {
                        heartbeats.add(time);
                    }
                } else if (time >= start && time < end) {
                    buckets[(int) ((time - start) / SECOND_MS)]++;
                }
            }
        }
        Collections.sort(heartbeats);
        long before = 0;
        for (long beat : heartbeats) {
            if (before == 0 && beat > start || before != 0 && beat - before > MAX_HEARTBEAT_GAP_MS) break;
            if (beat >= end) return buckets;
            before = beat;
        }
        throw new IOException("Incomplete arrival recording for " + stream);
    }
}
