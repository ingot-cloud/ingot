"""核对 各服务的空库初装清单。共享表由框架生成器同步。"""

import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
INIT = ROOT / 'databases/init'
TABLE = re.compile(
    r'(?ims)^CREATE TABLE (?:IF NOT EXISTS )?(?:`[a-z0-9_]+`|[a-z0-9_]+)\s*\([^;]*?^\) ENGINE=[^;]+;'
)
CREATE_COUNT = re.compile(r'(?im)^CREATE TABLE ')
SECURITY_SEEDS = [
    'credential_policy_config', 'gateway_endpoint_group', 'gateway_rate_limit_rule',
    'gateway_violation_escalation', 'login_failure_protection_policy', 'security_challenge_policy',
    'session_concurrency_policy', 'account_lockout_policy_config',
]
SEQUENCE = """{
  "databases": {
    "iam": ["databases/init/iam.sql"],
    "auth": ["databases/init/auth.sql"],
    "member": ["databases/init/member.sql"],
    "security": ["databases/init/security.sql"],
    "file": ["databases/init/file.sql"],
    "audit": ["databases/init/audit.sql"]
  },
  "initialAccount": "per-instance-private-input",
  "sources": ["databases/iam/manifest.json", "databases/framework-tables.json"],
  "deploymentReady": true
}
"""


def extract_tables(sql, label):
    """提取全部建表语句；数量对不上时拒绝截断。"""
    found = TABLE.findall(sql)
    if len(CREATE_COUNT.findall(sql)) == 0 or len(found) != len(CREATE_COUNT.findall(sql)):
        raise ValueError('无法完整提取 ' + label + ' 结构')
    return found


def seed_lines(sql, allowed, label):
    """只保留指定表的单行正式种子。"""
    lines = [line for line in sql.splitlines() if any(line.startswith('INSERT INTO `' + table + '` (') for table in allowed)]
    missing = any(not any(line.startswith('INSERT INTO `' + table + '` (') for line in lines) for table in allowed)
    if len(lines) < len(allowed) or any(not line.endswith(';') for line in lines) or missing:
        raise ValueError('正式种子缺失 ' + label)
    return lines


def schema_block(sql, label):
    return "SET time_zone = '+00:00';\n" + '\n\n'.join(extract_tables(sql, label)) + '\n'


def render_auth(schema_sql, client_sql):
    """结构取自导出中的建表语句，客户端值改成会话变量。"""
    clients = re.sub(r'(?m)^USE ingot_auth;$', '', client_sql)
    for side in ('platform', 'tenant'):
        clients = clients.replace("'in-bff-" + side + "'", '@ingot_' + side + '_client')
        redirect = "'http://localhost:5400/bff/auth/" + side + "/callback,https://bff.ingotcloud.top/bff/auth/" + side + "/callback'"
        if redirect not in clients:
            raise ValueError('OAuth 回调权威来源已变化')
        clients = clients.replace(redirect, '@ingot_' + side + '_redirect')
        clients = clients.replace("'system'", '@ingot_' + side + '_scope', 1)
    return (
        '-- Auth 空库初装。在已经选定的目标库中执行，不删除、不创建、不切换数据库。\n'
        '-- 客户端 ID、回调和 scope 由执行器写入 @ingot_platform_* 与 @ingot_tenant_*。\n'
        '-- 账本表在初装后执行 databases/auth/migrations，不包含在本文件。\n'
        '-- 直接维护本文件。\n\n'
        + schema_block(schema_sql, 'auth') + '\n' + clients
    )


def render_member(sql):
    """只带内置角色，不带测试用户。"""
    seeds = '\n'.join(seed_lines(sql, ['member_role'], 'member')) + '\n'
    return (
        '-- Member 空库初装。在已经选定的目标库中执行，不删除、不创建、不切换数据库。\n'
        '-- 只写入内置角色 role_member_user。共享表定义由 generate_framework_databases.py 从框架 schema.sql 同步。\n'
        '-- 已有库的升级不重复执行本文件。\n\n'
        + schema_block(sql, 'member') + '\n' + seeds
    )


def render_security(sql):
    """只带八张正式策略，不带本机地址白名单。"""
    seeds = '\n'.join(seed_lines(sql, SECURITY_SEEDS, 'security')) + '\n'
    return (
        '-- Security 空库初装。在已经选定的目标库中执行，不删除、不创建、不切换数据库。\n'
        '-- 只写入八张正式策略表，不写入本机地址白名单。\n'
        '-- 共享表定义由 generate_framework_databases.py 从框架 schema.sql 同步。\n'
        '-- 已有库的升级不重复执行本文件。\n\n'
        + schema_block(sql, 'security') + '\n' + seeds
    )


def check():
    """确认三份已提交的初装文件没有测试数据和删库语句。"""
    auth = (INIT / 'auth.sql').read_text()
    member = (INIT / 'member.sql').read_text()
    security = (INIT / 'security.sql').read_text()
    for name, text in (('auth', auth), ('member', member), ('security', security)):
        if 'DROP DATABASE' in text or 'CREATE DATABASE' in text or re.search(r'(?m)^USE\s', text):
            raise SystemExit(name + ' 初装脚本不能删除、创建或切换数据库')
    if ('oauth2_registered_client' not in auth or 'in1088094' in auth or '@ingot_platform_client' not in auth
            or '@ingot_tenant_redirect' not in auth or 'USE ingot_auth' in auth or 'auth_security_control' in auth):
        raise SystemExit('Auth 初装客户端与权威入口不符')
    if 'role_member_user' not in member or '18612341234' in member:
        raise SystemExit('Member 初装包含测试账号')
    if "INSERT INTO `credential_policy_config`" not in security or '127.0.0.1' in security:
        raise SystemExit('Security 初装种子与正式策略不符')
    files = (INIT / 'file.sql').read_text()
    for table in ('file_upload', 'file_reference', 'file_artifact', 'fw_audit_outbox'):
        if 'CREATE TABLE IF NOT EXISTS ' + table + ' (' not in files:
            raise SystemExit('File 初装缺少 ' + table)
    if 'CREATE TABLE IF NOT EXISTS audit_event (' not in (INIT / 'audit.sql').read_text():
        raise SystemExit('Audit 初装缺少 audit_event')
    if (INIT / 'sequence.json').read_text() != SEQUENCE:
        raise SystemExit('databases/init/sequence.json differs; run python3 tools/iam/generate_database.py')
