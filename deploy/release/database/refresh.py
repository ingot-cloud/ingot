"""从权威 SQL 在临时无网络 MySQL 实例按初装清单生成各库结构指纹。"""
import argparse
import hashlib
import json
from pathlib import Path
import re
import sys

ROOT = Path(__file__).resolve().parents[3]
sys.path.insert(0, str(ROOT / "tools/iam"))
from isolated_mysql import IsolatedMysql
from service_init import SEQUENCE

DIGEST = lambda b: hashlib.sha256(b).hexdigest()
DATABASES = tuple(json.loads(SEQUENCE)["databases"])


def snapshot(mysql, db):
    names = mysql.sql("SHOW TABLES", db).splitlines()
    text = mysql.sql(";\n".join(f"SHOW CREATE TABLE `{t}`" for t in names) + ";", db)
    matches = list(re.finditer(r"(?m)^(\w+)\t(CREATE TABLE )", text))
    assert len(matches) == len(names)
    result = {}
    for index, match in enumerate(matches):
        end = matches[index + 1].start() if index + 1 < len(matches) else len(text)
        ddl = re.sub(r"\bAUTO_INCREMENT=\d+ ", "", text[match.start(2) : end].strip())
        result[match[1]] = DIGEST(ddl.encode())
    return result


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--image", default="mysql:8.4")
    parser.add_argument("--check", action="store_true")
    parser.add_argument("--database", choices=DATABASES, help="仅处理指定库，默认处理全部初装库")
    args = parser.parse_args()
    sequence = json.loads((ROOT / "databases/init/sequence.json").read_text())["databases"]
    if sequence != {name: [f"databases/init/{name}.sql"] for name in DATABASES}:
        raise SystemExit("初装序列与结构指纹生成范围不一致")
    selected = (args.database,) if args.database else DATABASES
    iam = json.loads((ROOT / "databases/iam/manifest.json").read_text())
    with IsolatedMysql(args.image) as mysql:
        for db in selected:
            sources = (
                iam["schemas"] + iam["frameworkSchemas"] + [iam["bootstrap"]]
                if db == "iam"
                else sequence[db]
            )
            hashes = {}
            mysql.sql("CREATE DATABASE p5_" + db + " CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci")
            for path in sources:
                raw = (ROOT / path).read_bytes()
                hashes[path] = DIGEST(raw)
                sql = raw.decode()
                # File 初装自带策略种子，建表使用实例默认引擎，不能用 ENGINE= 截断。
                if db not in ("iam", "file", "audit"):
                    sql = "\n".join(re.findall(r"(?ims)^CREATE TABLE .*?^\) ENGINE=[^;]+;", sql))
                mysql.sql(sql, "p5_" + db)
            seeds = {"iam": [iam["initialAccounts"]]}
            for source in seeds.get(db,[]):
                hashes[source]=DIGEST((ROOT/source).read_bytes())
            base = snapshot(mysql, "p5_" + db)
            previous = base
            changes = {}
            for path in sorted((ROOT / "databases" / db / "migrations").glob("*.sql")):
                if path.name not in (
                    "001_security_ledger.sql",
                    "002_security_ledger_retention_indexes.sql",
                    "003_security_outbox_channel.sql",
                    "004_security_outbox_channel_indexes.sql",
                    "005_security_retention.sql",
                    "006_security_recovery.sql",
                    "039_security_mutation_result.sql",
                ):
                    continue
                raw = path.read_bytes()
                mysql.sql(raw.decode(), "p5_" + db)
                after = snapshot(mysql, "p5_" + db)
                touched = set(
                    re.findall(
                        r"(?im)^(?:CREATE TABLE (?:IF NOT EXISTS )?|ALTER TABLE )`?(\w+)", raw.decode()
                    )
                )
                changes[path.name] = dict(
                    sha256=DIGEST(raw),
                    before={t: previous.get(t) for t in sorted(touched)},
                    after={t: after[t] for t in sorted(touched)},
                )
                previous = after
            mysql.sql(Path(__file__).with_name("history.sql").read_text(), "p5_" + db)
            history = snapshot(mysql, "p5_" + db)["ingot_schema_history"]
            doc = dict(sources=hashes, base=base, migrations=changes, history=history)
            target = Path(__file__).with_name(db + ".json")
            encoded = json.dumps(doc, indent=2, sort_keys=True) + "\n"
            if args.check:
                assert target.read_text() == encoded, "基线变化 " + db
            else:
                target.write_text(encoded)
            print(db, len(base), len(changes), flush=True)


if __name__ == "__main__":
    main()
