"""版本固定的旧迁移验证使用旧表标识；不改变线上SQL或历史工件。"""
import json
import re
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]


def historical_names(text):
    """将当前DDL中的新表标识还原为历史迁移发布时的名称。"""
    renames = json.loads((ROOT / 'databases/framework-tables.json').read_text())['tableRenames']
    reverse = {new: old for old, new in renames.items()}
    pattern = re.compile(r'(?<![A-Za-z0-9_])(' + '|'.join(map(re.escape, reverse)) + r')(?![A-Za-z0-9_])')
    return pattern.sub(lambda m: reverse[m.group()], text)


def historical_snapshot(snapshot):
    """027/028 只改主键和冗余索引，不能将后续 046 的哈希扩列视为其结果。"""
    tables = {historical_names(name): historical_names(ddl) for name, ddl in snapshot['tables'].items()}
    baseline = ROOT / 'databases/iam/migrations/026_schema_comments_baseline.json'
    history = json.loads(baseline.read_text())['tables']['password_history']
    index = ', KEY `idx_user_id` (`user_id`)'
    if history.count(index) != 1:
        raise ValueError('026 密码历史索引基线不符')
    tables['password_history'] = history.replace(index, '')
    return {**snapshot, 'tables': tables}


def restore_historical_tables(query):
    """在隔离历史测试库中改回旧表名，禁止用于当前业务初始化。"""
    catalog = json.loads((ROOT / 'databases/framework-tables.json').read_text())
    # 首装已不含过期表。历史迁移必须仍在完整的旧表集合上执行。
    legacy = next(entry for entry in catalog['modules']
                  if entry['module'] == 'ingot-security-credential-data-legacy')
    query((ROOT / legacy['schema']).read_text())
    renames = catalog['tableRenames']
    query('RENAME TABLE ' + ','.join(f'`{new}` TO `{old}`' for old, new in renames.items()))
