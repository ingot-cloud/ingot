// Linux arm64 本机诊断。sample 固定各访存组的访问次数。control 固定干扰时长并另记次数。
#define _GNU_SOURCE
#include <inttypes.h>
#include <errno.h>
#include <pthread.h>
#include <sched.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <unistd.h>

static uint64_t now(clockid_t clock) {
    struct timespec t;
    if (clock_gettime(clock, &t)) exit(2);
    return (uint64_t)t.tv_sec * 1000000000 + t.tv_nsec;
}

static uint32_t *chain(unsigned kib) {
    unsigned n = kib * 1024 / 64;
    uint32_t *links = aligned_alloc(4096, kib * 1024);
    if (!links) exit(3);
    uint32_t seed = 17683;
    links[0] = 0;
    for (unsigned i = 1; i < n; i++) {
        seed ^= seed << 13;
        seed ^= seed >> 17;
        seed ^= seed << 5;
        unsigned k = (seed % i) * 16;
        links[16 * i] = links[k];
        links[k] = 16 * i;
    }
    return links;
}

static void bind_cpu(int cpu) {
    cpu_set_t target;
    CPU_ZERO(&target);
    CPU_SET(cpu, &target);
    if (sched_setaffinity(0, sizeof(target), &target) || sched_getcpu() != cpu) exit(4);
}

// 每次迭代 4 条指令。空工作集使用整数加法，其他组为依赖前一步结果的 32 位读取。
static inline uint64_t step(uint32_t *buf, uint64_t n, uint64_t value) {
    if (buf) {
        __asm__ volatile(
            "1: ldr %w0, [%2, %0, lsl #2]\n"
            "eor %0, %0, xzr\n"
            "subs %1, %1, #1\n"
            "b.ne 1b" : "+&r"(value), "+&r"(n) : "r"(buf) : "memory", "cc");
    } else {
        __asm__ volatile(
            "1: add %0, %0, #17\n"
            "eor %0, %0, %0, lsr #11\n"
            "subs %1, %1, #1\n"
            "b.ne 1b" : "+&r"(value), "+&r"(n) : : "cc");
    }
    return value;
}

// 在同一组虚拟 CPU 上交替施加 16 KiB 和 32 MiB 的访存负载。主实验期间禁止同时运行。
enum { PHASES = 6, SLOTS = 3000 };
static const uint64_t period = 8000000;
static const unsigned pattern[PHASES] = {0, 16, 32768, 32768, 16, 0};

struct worker {
    int core;
    uint64_t start;
    uint64_t elapsed[PHASES];
    uint64_t steps[PHASES];
    unsigned skipped[PHASES];
};

static void sleep_to(uint64_t deadline) {
    struct timespec ts = {.tv_sec = deadline / 1000000000, .tv_nsec = deadline % 1000000000};
    int status;
    do {
        status = clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, NULL);
    } while (status == EINTR);
    if (status) exit(6);
}

static void *compete(void *arg) {
    struct worker *w = arg;
    bind_cpu(w->core);
    uint32_t *small = chain(16), *large = chain(32768);
    uint64_t a = 0, b = 0;
    if (now(CLOCK_MONOTONIC) >= w->start) exit(7);
    for (int i = 0; i < PHASES; i++) {
        uint64_t base = w->start + i * SLOTS * period;
        sleep_to(base);
        uint64_t start = now(CLOCK_THREAD_CPUTIME_ID);
        if (pattern[i]) {
            for (int slot = 0; slot < SLOTS; slot++) {
                uint64_t t = base + slot * period;
                sleep_to(t);
                // 从实际唤醒时刻计时，迟到过半则放弃本槽，禁止跨槽追赶。
                uint64_t wake = now(CLOCK_MONOTONIC);
                if (wake >= t + period / 2) {
                    w->skipped[i]++;
                    continue;
                }
                while (now(CLOCK_MONOTONIC) < wake + period / 2) {
                    if (pattern[i] == 16) a = step(small, 1024, a);
                    else b = step(large, 1024, b);
                    w->steps[i] += 1024;
                }
            }
        }
        sleep_to(base + SLOTS * period);
        w->elapsed[i] = now(CLOCK_THREAD_CPUTIME_ID) - start;
    }
    free(small);
    free(large);
    return NULL;
}

static int control(void) {
    uint64_t start = now(CLOCK_MONOTONIC) + 3000000000ull;
    uint64_t wall = now(CLOCK_REALTIME) + start - now(CLOCK_MONOTONIC);
    struct worker workers[2] = {{.core=4, .start=start}, {.core=5, .start=start}};
    pthread_t threads[2];
    for (int k = 0; k < 2; k++) {
        if (pthread_create(&threads[k], NULL, compete, &workers[k])) return 8;
    }
    for (int k = 0; k < 2; k++) if (pthread_join(threads[k], NULL)) return 9;
    for (int i = 0; i < PHASES; i++) {
        printf("[%d,%u,%" PRIu64, i, pattern[i], wall + i * SLOTS * period);
        for (int k = 0; k < 2; k++) {
            printf(",%" PRIu64 ",%" PRIu64 ",%u",
                   workers[k].elapsed[i], workers[k].steps[i], workers[k].skipped[i]);
        }
        puts("]");
    }
    return 0;
}

int main(int argc, char **argv) {
    const unsigned sizes[] = {0, 16, 2048, 32768};
    const int cores[] = {0, 2, 3, 6};
    if (argc != 2) return 2;
    if (!strcmp(argv[1], "control")) return control();
    int calibration = !strcmp(argv[1], "calibrate");
    if (!calibration && strcmp(argv[1], "sample")) return 2;
    bind_cpu(cores[1]);
    uint32_t *chains[] = {NULL, chain(sizes[1]), chain(sizes[2]), chain(sizes[3])};
    uint64_t value[4] = {1, 0, 0, 0};
    const unsigned rounds = calibration ? 12 : 24000;
    for (unsigned i = 0; i < rounds; i++) {
        if (calibration) {
            usleep(1000000);
        } else {
            usleep(113000 + 1000 * (i * 7 % 19));
            bind_cpu(cores[i % 4]);
        }
        for (unsigned j = 0; j < (calibration ? 1 : 4); j++) {
            unsigned m = calibration ? 0 : (i / 4 + j) % 4;
            uint64_t count = calibration ? 500000000 : (m ? 4096 : 65536);
            uint64_t start = now(CLOCK_REALTIME);
            uint64_t begin = now(CLOCK_MONOTONIC);
            uint64_t cpu = now(CLOCK_THREAD_CPUTIME_ID);
            value[m] = step(chains[m], count, value[m]);
            uint64_t spent = now(CLOCK_THREAD_CPUTIME_ID) - cpu;
            uint64_t elapsed = now(CLOCK_MONOTONIC) - begin;
            printf("[%u,%d,%u,%" PRIu64 ",%" PRIu64 ",%" PRIu64 ",%" PRIu64 ",%" PRIu64 "]\n",
                   i, sched_getcpu(), sizes[m], count, start, spent, elapsed, value[m]);
        }
        if (fflush(stdout)) return 5;
    }
    return 0;
}
