"""Legacy Unix recovery and compatibility fixtures. Use setup.sh, setup.bat or Gradle for normal preparation."""
import argparse
import os
from pathlib import Path
import re
import subprocess
import sys

from contract import (Contract, DEPLOY, GROUPS, ROOT, SERVICES, digest, module, outputs, pf, yaml)
from runtime_env import (Problem, encode_env, interpolation, parse_env, read_env, require, runtime_dir, verify_iam)
from storage import Store, atomic, decode, dump, read

HERE = Path(__file__).resolve().parent
TEMPLATE = HERE / "inputs.env.example"
STATUS = "远端 Nacos 发布、账本就绪、真实服务启动均未验证。"


def parser():
    cli = argparse.ArgumentParser(prog="setup.sh", description=__doc__, allow_abbrev=False)
    subs = cli.add_subparsers(dest="action", required=True)
    for name in ("init", "import", "prepare", "check"):
        cmd = subs.add_parser(name, allow_abbrev=False)
        cmd.add_argument("--env", required=True, choices=GROUPS)
        cmd.add_argument("--root", type=Path)
        if name != "init":
            cmd.add_argument("--config-dir", type=Path, required=name == "import")
        if name == "import":
            cmd.add_argument("--from-dir", type=Path, required=True)
            cmd.add_argument("--dry-run", action="store_true")
        if name == "prepare":
            cmd.add_argument("--new-dev", action="store_true")
            cmd.add_argument("--separate-from-legacy", action="store_true")
        if name == "check":
            cmd.add_argument("--compose-env", type=Path)
            cmd.add_argument("--process-env", action="store_true")
            cmd.add_argument("--service", choices=SERVICES)
    return cli


def identity(material):
    return digest(dump({k: material[k] for k in ("env", "incarnation", "keys", "ledger_versions", "hybrid_versions")}))


def initialize(store):
    path = store.path("inputs.env")
    template = TEMPLATE.read_text()
    if store.base.name != "dev":
        template = template.replace("# NACOS_SERVER_ADDR=localhost:8848", "NACOS_SERVER_ADDR=")
    if read(path) is None:
        atomic(path, template, exclusive=True)
    print(f"请在 {path} 填写接入值，核实 IAM_DATABASE。已有内容保留，接入团队时可留空由导入补齐。")
    print("常用必填项", "、".join(parse_env(template, TEMPLATE)))


def import_values(c, folder, inputs):
    """Merge by effective consumer. Never infer a winning value when two sources disagree."""
    files = {}
    require(folder.is_dir(), "请指定已有运行文件目录 --from-dir")
    for s in ("common", *SERVICES):
        path = folder / f"{s}.env"
        require(not path.is_symlink(), f"请提供普通文件 {path}")
        if path.exists():
            files[s] = read_env(path)
            print(path.name, " ".join(sorted(files[s])))
        else:
            print(f"{path.name} 缺失，仅可由其余已核对输入补齐")
    require(files, "--from-dir 中未找到可导入文件")
    filled = {k: v for k, v in inputs.items() if v and not pf.PLACEHOLDER.search(v)}
    keys, rows = {}, c.assignments(filled)
    for origin, data in files.items():
        for name, value in data.items():
            targets = [s for s in SERVICES if name in c.allowed[s] and origin in ("common", s)]
            require(targets, f"{origin}.env {name} 未登记或超出服务范围，请在副本中核对")
            if not value or pf.PLACEHOLDER.search(value):
                continue
            if name in c.keys:
                require(origin != "common", f"{origin}.env {name} 请按服务提供")
                require(keys.setdefault(name, value) == value, f"{origin}.env {name} 配对冲突")
            else:
                for s in targets:
                    require(rows[s].setdefault(name, value) == value, f"{origin}.env {s} {name} 来源冲突")
    merged = {}
    for name in sorted(set().union(*rows.values())):
        owners = [s for s in SERVICES if name in c.allowed[s]]
        values = {s: rows[s][name] for s in owners if name in rows[s]}
        if len(values) == len(owners) and len(set(values.values())) == 1:
            merged[name] = next(iter(values.values()))
        else:
            merged.update({s.upper() + "__" + name: value for s, value in values.items()})
    return merged, c.material(c.ledger["incarnation"], keys)


def deploy_check(c, store, rows, compose):
    require(compose.is_file(), "请指定可读的 --compose-env")
    values = interpolation(compose)
    require(runtime_dir(values) == (store.base / "runtime").resolve(), "编排目录与本次 runtime 不一致")
    verify_iam(values, rows["iam"])
    templates = {}
    for name in ("docker-compose.yml", "docker-compose.standalone.yml"):
        text = (DEPLOY / name).read_text()
        for key in set(re.findall(r"\$\{([A-Z][A-Z0-9_]*)\}", text)):
            require(os.environ.get(key, values.get(key, "")).strip(), f"{name} 缺少编排插值 {key}")
        templates[name] = yaml.safe_load(text)["services"]
    for s, row in rows.items():
        dockerfile = ROOT / module(s) / "src/main/docker" / c.env / "Dockerfile"
        require(dockerfile.is_file() and re.findall(r"-Dspring.profiles.active=([\w-]+)", dockerfile.read_text()) == [c.env],
                f"{s} 请核对镜像构建 profile")
        for template, services in templates.items():
            service = services["ingot-" + s]
            for entry in service["environment"]:
                name, value = entry.split("=", 1)
                if name != "IAM_DATABASE" and name in row:
                    require(row[name] == value, f"{template} {s} {name} 被编排覆盖，请核对")
    print("已核对运行目录、IAM 插值、仓库镜像 profile 和编排覆盖。实际镜像与网络待部署方核对。")


def process_check(args):
    require(args.service and args.config_dir and not args.compose_env and not args.root,
            "直注只使用 --env、--service、--config-dir")
    c = Contract(args.env, args.config_dir.resolve())
    s = args.service
    require(not (c.keys - c.allowed[s]) & os.environ.keys(), f"{s} 进程含无关应用材料，请按服务隔离")
    row = dict(os.environ)
    sensitive = {name for name in c.names if re.search("PASSWORD|SECRET|ACCESS_KEY", name)}
    require(not (sensitive - c.allowed[s]) & row.keys(), f"{s} 进程含无关接入凭据，请核对分发")
    for name in row:
        if name.startswith(("SPRING_CLOUD_NACOS_", "SPRING_DATASOURCE_", "SPRING_CONFIG_", "INGOT_SECURITY_")):
            require(name in c.allowed[s], f"{s} {name} 存在未核对的直接覆盖")
    keys = c.keys & c.allowed[s]
    require(len({row.get(k) for k in keys}) == len(keys), "进程材料重复或缺失，请核对各用途")
    c.validate(c.text, {s: row})
    print("单进程检查通过。跨服务配对仍需核对。", STATUS)


def prepare(args, store):
    manifest = store.inspect()
    original = read(store.path("inputs.env"))
    require(original is not None, "请先 init 并填写 inputs.env")
    inputs = parse_env(original, "inputs.env")
    saved = decode(read(store.path("secrets.json")) or "{}")
    importing = args.action == "import"
    checking = args.action == "check"
    fresh = getattr(args, "new_dev", False)
    source = args.config_dir or (Path(saved["config_dir"]) if saved.get("config_dir") else None)
    if fresh:
        require(args.env == "dev" and not source and not saved and not manifest and
                not any((store.base / n).exists() for n in ("runtime", "nacos", ".previous.json", "secrets.json")),
                "新建仅适用于独立空白 DEV。已有环境请导入或恢复原材料")
        require(args.separate_from_legacy or not any((DEPLOY / "services-env").glob("*.env")),
                "检测到旧运行文件。接入请 import，确认目标完全独立才可追加 --separate-from-legacy")
        source = ROOT / "nacos/DEV_GROUP"
    require(source, "请导入原材料或指定已核对的 --config-dir。仅全新独立 DEV 可用 --new-dev")
    source = source.resolve()
    for folder in (store.base / "runtime", store.base / "nacos"):
        require(not source.is_relative_to(folder), "请使用独立基础快照，不能从输出目录读取")
    c = Contract(args.env, source)
    if saved and not args.config_dir:
        require(c.fingerprint == saved.get("digest"), "基础快照变化，请核对后显式指定 --config-dir")
    if importing:
        folder = args.from_dir.resolve()
        require(not folder.is_relative_to(store.base) and not store.base.is_relative_to(folder),
                "--from-dir 必须与托管目录隔离")
        inputs, material = import_values(c, folder, inputs)
        if saved:
            require(identity(saved) == identity(material), "导入与已保存实例、版本或材料冲突，请核对来源")
    elif fresh:
        # Validate ordinary inputs before doing any key generation.
        missing = []
        for s, row in c.expand(inputs).items():
            imports, app = c.profiles[s]
            documents = [c.docs[n] for n in imports]
            names = pf.required_names(app + dump(documents), row, s, documents) - c.keys
            missing.extend(f"{s} {n}" for n in sorted(names) if not row.get(n))
        require(not missing, "请在 inputs.env 补齐 " + ", ".join(missing))
        material = c.generate()
    else:
        require(saved, "缺 secrets.json，请从本环境备份恢复或重新导入，禁止临时补发")
        material = saved
    require(not manifest or manifest["identity"] == identity(material), "与已准备实例或材料冲突，请恢复匹配备份")
    material.update(config_dir=str(source), digest=c.fingerprint)
    text = c.render(material)
    rows = c.expand(inputs)
    for s, row in rows.items():
        row.update({k: v for k, v in material["keys"].items() if k in c.allowed[s]})
    c.validate(text, rows)
    files = outputs(c, text, rows)
    if importing:
        print("已核对运行来源", folder, "基础快照", source, "目标", store.base, c.group)
        preview = digest(dump([inputs, material]))
        if args.dry_run:
            print("只读预览，未写入。", STATUS)
            return preview
        require(getattr(args, "preview", preview) == preview, "预览后来源或输入已变化，请重新核对")
        # Keep an identical input file byte-for-byte on repeated imports.
        updated = original if parse_env(original, "inputs.env") == inputs else encode_env(inputs)
        store.save({"inputs.env": updated, "secrets.json": dump(material)})
        print("已保存接入和稳定材料，请继续 prepare。", STATUS)
        return
    if checking:
        if args.config_dir and saved.get("digest"):
            require(saved["digest"] == c.fingerprint and saved["config_dir"] == str(source),
                    "基础快照已变化，请先 prepare --config-dir 核对并保存")
        if manifest or args.compose_env:
            require(manifest, "部署前请先 prepare")
            for key, value in files.items():
                require(read(store.path(key)) == value, f"{store.path(key)} 缺失或已过期，请重新 prepare")
            if args.compose_env:
                deploy_check(c, store, rows, args.compose_env)
            print("输入与实际文件一致。", STATUS)
        else:
            print("生成前输入通过，尚未分发。", STATUS)
        return
    manifest = {"identity": identity(material), "files": {k: digest(v) for k, v in files.items()}}
    store.save({"secrets.json": dump(material), **files, ".manifest.json": dump(manifest)})
    print("本地文件、变量和配对检查通过。运行文件", store.base / "runtime")
    print("请核对并按需发布 13 个 Data ID", store.base / "nacos" / c.group)
    if c.env == "dev":
        print("IDEA Run/Debug", store.idea, "（Ingot DEV 六项）")
    print("按手册独立完成数据库准备及账本就绪检查，再启动服务。", STATUS)


def run(args):
    if getattr(args, "process_env", False):
        return process_check(args)
    require(not getattr(args, "service", None), "--service 仅用于 --process-env")
    require(not getattr(args, "separate_from_legacy", False) or args.new_dev, "请核对 --new-dev 参数")
    root = (args.root or HERE).resolve()
    if args.env != "dev":
        require(args.root and not root.is_relative_to(ROOT), "TEST/PROD 必须使用仓库外 --root")
    store = Store(root / args.env, args.env)
    with store.session(args.action == "check" or getattr(args, "dry_run", False)):
        if args.action == "init":
            initialize(store)
        else:
            return prepare(args, store)


def guide(cli):
    require(sys.stdin.isatty(), "无交互终端，请显式使用子命令和 --env。运行 ./services-env/setup.sh --help")
    base = HERE / "dev"
    print("Ingot 开发环境配置 DEV_GROUP", base)
    print("已有托管材料" if (base / "secrets.json").exists() else "等待接入或新建")
    run(cli.parse_args(["init", "--env", "dev"]))
    input("保存后按回车继续，Ctrl+C 可退出并稍后重跑。")
    options = ["--env", "dev"]
    if not (base / "secrets.json").exists():
        choice = input("1 接入已有或团队环境   2 全新独立 DEV   3 退出\n请选择 [3] ").strip()
        if choice == "1":
            folder = input("配套运行文件目录 ").strip()
            config = input("Nacos DEV_GROUP 导出目录 ").strip()
            require(folder and config, "必须明确指定两个源目录")
            args = ["import", *options, "--from-dir", folder, "--config-dir", config]
            preview = run(cli.parse_args([*args, "--dry-run"]))
            require(input("确认以上来源并导入？输入 YES 继续 ").strip() == "YES", "已取消")
            confirmed = cli.parse_args(args)
            confirmed.preview = preview
            run(confirmed)
        elif choice == "2":
            require(input("数据库状态未经验证。确认目标全新、独立且与旧环境无关？输入 NEW DEV 继续 ").strip()
                    == "NEW DEV", "已取消")
            options.extend(["--new-dev", "--separate-from-legacy"])
        else:
            raise Problem("已退出，输入保留")
    run(cli.parse_args(["prepare", *options]))


if __name__ == "__main__":
    os.umask(0o077)
    cli = parser()
    try:
        run(cli.parse_args()) if len(sys.argv) > 1 else guide(cli)
    except Problem as exc:
        sys.exit(str(exc))
    except (KeyboardInterrupt, EOFError):
        sys.exit("已取消，重新运行同一入口继续")
    except OSError as exc:
        sys.exit(f"请检查文件路径、权限和依赖 {exc.filename or ''} ({type(exc).__name__})")
    except (ValueError, KeyError, TypeError, AttributeError, StopIteration, yaml.YAMLError,
            subprocess.SubprocessError, SyntaxError, IndexError) as exc:
        sys.exit(f"请核对输入、版本映射、XML 和配套 YAML 格式 ({type(exc).__name__})")
