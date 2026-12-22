# 验收范围

保留 P2 现场资源验证、P3-04、P3-05 的 V1–V5 与 P4 部署条件。以[功能复核](../../archive/2026/20261216-framework-file-center/phases/phase-03-management/FUNCTIONAL-REVIEW.md)、[单机判据](../../archive/2026/20261216-framework-file-center/phases/phase-03-management/SINGLE-HOST-SLO.md)及[最终复审](../../archive/2026/20261216-framework-file-center/FINAL-REVIEW.md)确定复验边界。原有失败、未测和环境条件跳过不得按通过统计。

核对授权和内容隔离、事务与作业恢复、限流、带宽及真实对象存储。以相同制品分别验证标准版和增强版的主业务响应、文件可用性、启动峰值和故障恢复。

目标站点验收关联[双入口发布专项](../20261031-security-same-origin-release-acceptance/TASKS.md#file-center)。按适用场景核对真实 DNS、ACL、证书、实例和配额，分别给出测试结果与回退结论。当前未放行发布。
