# 十二场本机高压复验

原十二场各有一场在相同计划时长、输入速率、节点数、数据规模和验收阈值下跑满。选入的两场 Hikari 受限短测沿用原参数，其余十场使用调整后的配置或调度。相同条件下仍有重试失败，不能认定原参数全部修复或对共享宿主作持续吞吐承诺。

以下每个原场只选一次，偏流取第三次 90 秒默认限额验证。合计 13 小时 6 分 30 秒，4719000 次正确读取、236850 次写入和审计、0 次拒发、0 次响应错误、288 次撤权检查。P95 取各 30 秒窗中最大值，单位毫秒。

| 原场 | 本轮选取记录 | 分钟 | 读 / 写 | 最慢窗读 / 写 P95 |
|---|---|---:|---:|---:|
| restrictedHour | `restrictedHour_medium_four_large_ready_bounded_replay` | 60 | 360000 / 18000 | 1212.94 / 643.07 |
| w22coupled | `w22coupled_bounded` | 1 | 6000 / 300 | 1695.98 / 738.22 |
| w23mixed | `w23mixed_default_retry` | 1.5 | 9000 / 1350 | 99.72 / 107.93 |
| s23service2h | `s23service2h_medium_four_large_ready_bounded_replay` | 120 | 720000 / 36000 | 62.91 / 33.30 |
| s23vanilla2h | `s23vanilla2h_medium_four_large_ready_bounded_replay_limit` | 120 | 720000 / 36000 | 63.94 / 31.76 |
| s23druidBound | `s23druidBound_medium_four_large_ready_bounded_replay` | 60 | 360000 / 18000 | 134.19 / 92.03 |
| s23repeat2h | `s23repeat2h_medium_four_large_ready_bounded_replay` | 120 | 720000 / 36000 | 147.60 / 76.50 |
| s23druidStrict | `s23druidStrict_medium_four_large_ready_bounded_replay` | 60 | 360000 / 18000 | 711.63 / 258.40 |
| s23reference | `s23reference` | 2 | 12000 / 600 | 207.50 / 121.33 |
| s23refReady | `s23refReady` | 2 | 12000 / 600 | 117.93 / 87.39 |
| s23settled2h | `s23settled2h_medium_four_large_ready_bounded_replay_retry` | 120 | 720000 / 36000 | 72.08 / 34.42 |
| s23bounded2h | `s23bounded2h_medium_four_large_ready_bounded_replay` | 120 | 720000 / 36000 | 65.46 / 32.98 |

## 条件差异

- 两次 120 秒受限宽检索保留 Hikari 3 / 3、4 分区。首窗读 P95 从直接接流的 207.50 降至完成额外检查后的 110.29 ms。接流准备时间从 3.07 秒增至 21.49 秒左右。
- 纯宽偏流在新查询和部署默认 12 / 6 下连续三次通过，再通过一次 600 秒延长场。保留 3 / 3 以及 6 / 5 下出现的拒发。详见[查询对照](./query.md)。
- 同机前端构建仅限制构建并发。Auth 启动干扰则保持原第 32、55 窗，临时 Auth 调低进程优先级，IAM 侧与下列长测相同，但连接池仍为 Hikari。
- 七场 Druid 重跑保留各自时长，统一隔离配置为过滤 / 搜索 4 / 4、表缓存 4000 / 4、缓冲池 512 MiB、四个分配区、256 KiB 大块映射阈值及 816 次计时前读检查。原先不同的并发和内存分配器选项现为同一候选的多次独立运行。受限授权查询没有改走全范围检索。多项同时调整，不能单独归因于某一个参数。
- 静置重试的第一场在 83.5 分钟时两窗拒发 751 和 737 次。另一次 6.5 分钟时拒发 546 次。最终从新库重新计时，完整跑满 120 分钟。包含该次在内的所有窗口仍在[明细](./evidence/windows.jsonl)中。

## 八场长测的资源

| 原场 | MySQL 平均 / 峰值核数 | 70% 目标核数 | 匿名页首段 / 末段 / 停载 MiB | 表缓存溢出 | 宿主负载峰值 |
|---|---:|---:|---:|---:|---:|
| restrictedHour | 4.03 / 5.15 | 8 | 1036.15 / 1196.13 / 1197.89 | 0 | 13.73 |
| s23service2h | 3.49 / 3.67 | 6 | 985.83 / 1058.38 / 1058.97 | 0 | 10.48 |
| s23vanilla2h | 3.55 / 3.74 | 6 | 973.49 / 1037.89 / 1036.46 | 0 | 8.6 |
| s23druidBound | 3.65 / 5.04 | 8 | 1033.36 / 1113.63 / 1112.47 | 0 | 11.89 |
| s23repeat2h | 3.55 / 4.09 | 6 | 988.96 / 1149.11 / 1142.69 | 0 | 12.08 |
| s23druidStrict | 3.85 / 5.91 | 9 | 1048.78 / 1132.69 / 1131.64 | 0 | 17.44 |
| s23settled2h | 3.54 / 3.80 | 6 | 991.31 / 1067.41 / 1059.95 | 0 | 9.67 |
| s23bounded2h | 3.56 / 3.78 | 6 | 1001.76 / 1091.44 / 1090.45 | 0 | 10.77 |

最忙完整 60 秒的核数按[容量估算](./simulation.md#iam-本机预算换算)计算。八个长测容器的前后五分钟匿名页中位数增加约 64–160 MiB。停止业务节点后观察三分钟，内存没有普遍回到初始值。未区分分配器保留、数据库缓存和持续增长，不能推断为泄漏或据此设置生产上限。

## 所有尝试

共 51 次具备窗口和审计结果的尝试，19 次通过、32 次未通过。包括改前、短测、失败及延长场，共 2539 窗。全部尝试累计有 28192 次拒发、6 次响应失败，已核对 395550 次写入和审计、1224 次撤权。查询探测返回类型试验在计时前失败的情况另见[查询对照](./query.md)。

| 运行 | 完成分钟 / 计划 | 正确读 | 拒发 / 失败 | 写与审计 | 未调度读 / 写 | 结论 |
|---|---:|---:|---:|---:|---:|---|
| `restrictedHour` | 10.5 / 60 | 61627 | 1373 / 0 | 3150 | 297000 / 14850 | 未通过 |
| `restrictedHour_four_six` | 1.5 / 60 | 8657 | 343 / 0 | 450 | 351000 / 17550 | 未通过 |
| `restrictedHour_medium_four_large_ready_bounded` | 5 / 60 | 29866 | 134 / 0 | 1500 | 330000 / 16500 | 未通过 |
| `restrictedHour_medium_four_large_ready_bounded_replay` | 60 / 60 | 360000 | 0 / 0 | 18000 | 0 / 0 | 通过 |
| `restrictedHour_medium_four_large_ready_retry` | 3.5 / 60 | 18754 | 2246 / 0 | 1050 | 339000 / 16950 | 未通过 |
| `restrictedHour_medium_four_ready_large` | 16 / 60 | 94470 | 1530 / 0 | 4800 | 264000 / 13200 | 未通过 |
| `restrictedHour_medium_four_ready_large_short240` | 4 / 4 | 23991 | 9 / 0 | 1200 | 0 / 0 | 未通过 |
| `w22coupled` | 1 / 1 | 3263 | 2737 / 0 | 300 | 0 / 0 | 未通过 |
| `w22coupled_bounded` | 1 / 1 | 6000 | 0 / 0 | 300 | 0 / 0 | 通过 |
| `w22coupled_retry` | 1 / 1 | 5674 | 326 / 0 | 300 | 0 / 0 | 未通过 |
| `baseMixed` | 1 / 1.5 | 5098 | 902 / 0 | 900 | 3000 / 450 | 未通过 |
| `mixedPlan` | 1.5 / 1.5 | 9000 | 0 / 0 | 1350 | 0 / 0 | 通过 |
| `w23mixed_check` | 1.5 / 1.5 | 8987 | 13 / 0 | 1350 | 0 / 0 | 未通过 |
| `w23mixed_default` | 1.5 / 1.5 | 9000 | 0 / 0 | 1350 | 0 / 0 | 通过 |
| `w23mixed_default_repeat` | 1.5 / 1.5 | 9000 | 0 / 0 | 1350 | 0 / 0 | 通过 |
| `w23mixed_default_retry` | 1.5 / 1.5 | 9000 | 0 / 0 | 1350 | 0 / 0 | 通过 |
| `w23mixed_default_short600` | 10 / 10 | 60000 | 0 / 0 | 9000 | 0 / 0 | 通过 |
| `w23mixed_six` | 1.5 / 1.5 | 9000 | 0 / 0 | 1350 | 0 / 0 | 通过 |
| `w23mixed_six_four` | 1.5 / 1.5 | 8225 | 775 / 0 | 1350 | 0 / 0 | 未通过 |
| `w23mixed_six_repeat` | 1.5 / 1.5 | 9000 | 0 / 0 | 1350 | 0 / 0 | 通过 |
| `w23mixed_six_retry` | 1.5 / 1.5 | 8358 | 642 / 0 | 1350 | 0 / 0 | 未通过 |
| `s23service2h` | 2 / 120 | 11658 | 342 / 0 | 600 | 708000 / 35400 | 未通过 |
| `s23service2h_medium_four_large_ready_bounded_replay` | 120 / 120 | 720000 | 0 / 0 | 36000 | 0 / 0 | 通过 |
| `s23service2h_six_four` | 15 / 120 | 89440 | 560 / 0 | 4500 | 630000 / 31500 | 未通过 |
| `s23vanilla2h` | 17.5 / 120 | 104903 | 97 / 0 | 5250 | 615000 / 30750 | 未通过 |
| `s23vanilla2h_medium_four_large_ready_bounded_replay_limit` | 120 / 120 | 720000 | 0 / 0 | 36000 | 0 / 0 | 通过 |
| `s23vanilla2h_six_four_limit` | 7.5 / 120 | 44223 | 777 / 0 | 2250 | 675000 / 33750 | 未通过 |
| `s23druidBound` | 10 / 60 | 59969 | 31 / 0 | 3000 | 300000 / 15000 | 未通过 |
| `s23druidBound_medium_four_large_ready` | 13.5 / 60 | 79389 | 1611 / 0 | 4050 | 279000 / 13950 | 未通过 |
| `s23druidBound_medium_four_large_ready_bounded_replay` | 60 / 60 | 360000 | 0 / 0 | 18000 | 0 / 0 | 通过 |
| `s23druidBound_six_four` | 33 / 60 | 197083 | 917 / 0 | 9900 | 162000 / 8100 | 未通过 |
| `s23repeat2h` | 17.5 / 120 | 104100 | 900 / 0 | 5250 | 615000 / 30750 | 未通过 |
| `s23repeat2h_medium_four_large_ready_bounded_replay` | 120 / 120 | 720000 | 0 / 0 | 36000 | 0 / 0 | 通过 |
| `s23repeat2h_six_four` | 9.5 / 120 | 56366 | 634 / 0 | 2850 | 663000 / 33150 | 未通过 |
| `s23druidStrict` | 45 / 60 | 269601 | 399 / 0 | 13500 | 90000 / 4500 | 未通过 |
| `s23druidStrict_medium_four_large_ready` | 26 / 60 | 154632 | 1368 / 0 | 7800 | 204000 / 10200 | 未通过 |
| `s23druidStrict_medium_four_large_ready_bounded` | 9 / 60 | 51438 | 2556 / 6 | 2700 | 306000 / 15300 | 未通过 |
| `s23druidStrict_medium_four_large_ready_bounded_replay` | 60 / 60 | 360000 | 0 / 0 | 18000 | 0 / 0 | 通过 |
| `s23druidStrict_medium_four_large_ready_retry` | 46.5 / 60 | 277157 | 1843 / 0 | 13950 | 81000 / 4050 | 未通过 |
| `s23druidStrict_medium_four_large_ready_short900` | 15 / 15 | 90000 | 0 / 0 | 4500 | 0 / 0 | 通过 |
| `s23druidStrict_six_four` | 20 / 60 | 119104 | 896 / 0 | 6000 | 240000 / 12000 | 未通过 |
| `s23reference` | 2 / 2 | 12000 | 0 / 0 | 600 | 0 / 0 | 通过 |
| `s23refReady` | 2 / 2 | 12000 | 0 / 0 | 600 | 0 / 0 | 通过 |
| `s23settled2h` | 14.5 / 120 | 86603 | 397 / 0 | 4350 | 633000 / 31650 | 未通过 |
| `s23settled2h_medium_four_large_ready_bounded_replay` | 83.5 / 120 | 499512 | 1488 / 0 | 25050 | 219000 / 10950 | 未通过 |
| `s23settled2h_medium_four_large_ready_bounded_replay_repeat` | 6.5 / 120 | 38454 | 546 / 0 | 1950 | 681000 / 34050 | 未通过 |
| `s23settled2h_medium_four_large_ready_bounded_replay_retry` | 120 / 120 | 720000 | 0 / 0 | 36000 | 0 / 0 | 通过 |
| `s23settled2h_six_four` | 16 / 120 | 95287 | 713 / 0 | 4800 | 624000 / 31200 | 未通过 |
| `s23bounded2h` | 8.5 / 120 | 50697 | 303 / 0 | 2550 | 669000 / 33450 | 未通过 |
| `s23bounded2h_medium_four_large_ready_bounded_replay` | 120 / 120 | 720000 | 0 / 0 | 36000 | 0 / 0 | 通过 |
| `s23bounded2h_six_four` | 1.5 / 120 | 8216 | 784 / 0 | 450 | 711000 / 35550 | 未通过 |

[运行与判定](./method.md) · [场次](./evidence/runs.json) · [资源样本](./evidence/samples.json) · [复核脚本](./evidence/verify.py)
