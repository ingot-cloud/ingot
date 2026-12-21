// 仅用于 macOS 本机隔离测试。记录指定虚拟机进程的累计值，不输出 PID、命令行或线程名。
#include <errno.h>
#include <libproc.h>
#include <mach/mach_time.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

static uint64_t ns(clockid_t id) {
    struct timespec t;
    if (clock_gettime(id, &t)) exit(2);
    return t.tv_sec * 1000000000ull + t.tv_nsec;
}

int main(int argc, char **argv) {
    if (argc != 2) return 2;
    char *end;
    long pid = strtol(argv[1], &end, 10);
    if (*end || pid < 2 || pid > 2147483647) return 2;
    char name[PROC_PIDPATHINFO_MAXSIZE];
    if (proc_pidpath((int)pid, name, sizeof(name)) <= 0 || !strrchr(name, '/') ||
        strcmp(strrchr(name, '/') + 1, "com.apple.Virtualization.VirtualMachine")) return 3;
    mach_timebase_info_data_t scale;
    if (mach_timebase_info(&scale) != KERN_SUCCESS || !scale.denom) return 4;
    struct rusage_info_v6 r;
    uint64_t birth = 0;
    for (;;) {
        uint64_t start = ns(CLOCK_MONOTONIC);
        if (proc_pid_rusage((int)pid, RUSAGE_INFO_V6, (rusage_info_t *)&r)) return 5;
        if (!r.ri_proc_start_abstime || (birth && birth != r.ri_proc_start_abstime)) return 6;
        birth = r.ri_proc_start_abstime;
        uint64_t wall = ns(CLOCK_REALTIME);
        uint64_t finish = ns(CLOCK_MONOTONIC);
        printf("[%llu,%llu,%llu,%u,%u,%llu,%llu,%llu,%llu,%llu,%llu,%llu,%llu,%llu]\n",
               wall, finish, finish - start, scale.numer, scale.denom, r.ri_user_time, r.ri_system_time,
               r.ri_user_ptime, r.ri_system_ptime, r.ri_runnable_time, r.ri_instructions, r.ri_cycles,
               r.ri_pinstructions, r.ri_pcycles);
        if (fflush(stdout)) return 7;
        if (usleep(100000) && errno != EINTR) return 8;
    }
}
