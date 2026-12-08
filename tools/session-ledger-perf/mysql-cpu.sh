#!/bin/sh
# Run in the MySQL container's cgroup v2 namespace. Stdout contains one sample.
set -eu
export LC_ALL=C

awk '
FILENAME ~ /cpu.stat$/ {
    if ($1 == "usage_usec") usage = $2
    if ($1 == "throttled_usec") throttled = $2
}
FILENAME ~ /cpu.max$/ {
    quota = $1
    period = $2
}
FILENAME ~ /cpuset.cpus.effective$/ {
    size = split($0, ranges, ",")
    for (i = 1; i <= size; i++) {
        if (ranges[i] !~ /^[0-9]+(-[0-9]+)?$/) { invalid = 1; exit 2 }
        entries = split(ranges[i], ends, "-")
        if (entries == 2 && ends[2] + 0 < ends[1] + 0) { invalid = 1; exit 2 }
        cpus += entries == 2 ? ends[2] - ends[1] + 1 : 1
    }
}
END {
    if (invalid || usage !~ /^[0-9]+$/ || period !~ /^[0-9]+$/ || period <= 0 || cpus <= 0) exit 2
    if (quota != "max" && (quota !~ /^[0-9]+$/ || quota <= 0)) exit 2
    limit = quota == "max" ? cpus : quota / period
    if (limit > cpus) limit = cpus
    printf "{\"cpuSeconds\":%.6f,\"vcpus\":%.6f,\"throttledSeconds\":%.6f}\n", usage / 1000000, limit, throttled / 1000000
}' /sys/fs/cgroup/cpu.stat /sys/fs/cgroup/cpu.max /sys/fs/cgroup/cpuset.cpus.effective
