"""Owner-only local state. A durable write-ahead journal resumes interrupted multi-file updates."""
from contextlib import contextmanager, ExitStack
import fcntl
import json
import os
from pathlib import Path
import stat
import subprocess
import tempfile
import uuid
import xml.etree.ElementTree as ET

from contract import GROUPS, ROOT, SERVICES, digest
from runtime_env import Problem, require


def dump(value):
    return json.dumps(value, sort_keys=True, indent=2, ensure_ascii=False) + "\n"


def unique(pairs):
    result = dict(pairs)
    require(len(result) == len(pairs), "JSON 字段重复，请合并")
    return result


def decode(text):
    return json.loads(text, object_pairs_hook=unique)


def private(path):
    require(not path.is_symlink() and path.stat().st_uid == os.getuid()
            and not stat.S_IMODE(path.stat().st_mode) & 0o077, f"请核对所有者和权限 {path}（目录 700，文件 600）")


def safe(path):
    require(not any(p.is_symlink() for p in (path, *path.parents)), f"拒绝符号链接 {path}")
    require(not path.exists() or path.is_file() and path.stat().st_nlink == 1, f"需要独立普通文件 {path}")


def read(path):
    safe(path)
    if not path.exists():
        return None
    private(path)
    return path.read_bytes().decode()


def atomic(path, text, exclusive=False, stage=None):
    safe(path)
    path.parent.mkdir(parents=True, exist_ok=True, mode=0o700)
    private(path.parent)
    stream = (stage.open("xb") if stage else
              tempfile.NamedTemporaryFile(dir=path.parent, prefix=".ingot-", delete=False))
    tmp = Path(stream.name)
    try:
        with stream:
            os.fchmod(stream.fileno(), 0o600)
            stream.write(text.encode())
            stream.flush()
            os.fsync(stream.fileno())
        if exclusive:
            require(not path.exists(), f"拒绝覆盖 {path}")
            os.link(tmp, path)
        else:
            os.replace(tmp, path)
    finally:
        tmp.unlink(missing_ok=True)
    sync_directory(path.parent)


def recover_stage(path, stage, expected):
    """Only discard the journal's own partial copy, including a link left after exclusive install."""
    require(not stage.is_symlink() and not any(p.is_symlink() for p in stage.parents),
            f"暂存路径含链接，请检查 {stage}")
    if not stage.exists():
        return
    private(stage)
    links = stage.stat().st_nlink
    linked = links == 2 and not path.is_symlink() and path.exists() and stage.samefile(path)
    require(stage.is_file() and (links == 1 or linked) and expected.encode().startswith(stage.read_bytes()),
            f"暂存内容与恢复记录不一致，请先核对 {stage}")
    stage.unlink()


def sync_directory(path):
    fd = os.open(path, os.O_RDONLY)
    try:
        os.fsync(fd)
    finally:
        os.close(fd)


@contextmanager
def locked(path, readonly):
    fd = os.open(path, os.O_RDONLY)
    try:
        try:
            fcntl.flock(fd, (fcntl.LOCK_SH if readonly else fcntl.LOCK_EX) | fcntl.LOCK_NB)
        except BlockingIOError as exc:
            raise Problem(f"另一次操作进行中，请稍后重试 {path}") from exc
        yield
    finally:
        os.close(fd)


def check_git(paths):
    local = [str(p.relative_to(ROOT)) for p in paths if p.is_relative_to(ROOT)]
    if not local or not (ROOT / ".git").exists():
        return
    result = subprocess.run(["git", "check-ignore", "-z", "--stdin"], cwd=ROOT,
                            input="\0".join(local).encode() + b"\0", capture_output=True)
    require(result.returncode == 0 and set(result.stdout.decode().split("\0")[:-1]) == set(local),
            "托管文件必须全部被 Git 忽略且未被跟踪，请检查 .gitignore 和索引")


class Store:
    def __init__(self, base, env):
        self.base = base
        self.idea = ROOT / ".idea/runConfigurations"
        self.pending = base / ".pending.json"
        self.allowed = {"inputs.env", "secrets.json", ".manifest.json"}
        self.generated = {f"runtime/{s}.env" for s in ("common", *SERVICES)}
        group = GROUPS[env]
        self.generated.update(f"nacos/{group}/{p.name}" for p in (ROOT / "nacos" / group).glob("*.yml"))
        if env == "dev":
            self.generated.update(f"idea/Ingot_DEV_{s}.xml" for s in SERVICES)
        self.allowed.update(self.generated)

    def path(self, key):
        require(key in self.allowed, "托管清单含未知路径，请核对备份")
        if key.startswith("idea/"):
            return self.idea / Path(key).name
        return self.base / key

    @contextmanager
    def session(self, readonly):
        if not readonly:
            self.base.mkdir(parents=True, mode=0o700, exist_ok=True)
        require(self.base.is_dir() and self.base.resolve() == self.base, f"请先 init 并检查目录 {self.base}")
        private(self.base)
        paths = [self.path(k) for k in self.allowed] + [self.pending, self.base / ".previous.json"]
        check_git(paths)
        with ExitStack() as locks:
            locks.enter_context(locked(self.base, readonly))
            if any(k.startswith("idea/") for k in self.generated):
                locks.enter_context(locked(ROOT, readonly))
            if self.pending.exists():
                require(not readonly, "上次写入中断，请重新运行 prepare 恢复")
                journal = decode(read(self.pending))
                require("format" not in journal, "新版写入未完成，请使用当前 Java 工具恢复")
                self.finish(journal)
                print("已完成上次中断的写入，复用保存的材料。")
            for path in paths:
                safe(path)
            yield

    def inspect(self):
        manifest = decode(read(self.path(".manifest.json")) or "{}")
        previous = manifest.get("files", {})
        require(not previous or set(previous) == self.generated, "托管清单不完整，请恢复备份")
        for folder in ("runtime", "nacos"):
            root = self.base / folder
            if root.exists():
                private(root)
                for p in root.rglob("*"):
                    require(not p.is_symlink(), f"拒绝链接 {p}")
                    if p.is_dir():
                        private(p)
                    else:
                        require(str(p.relative_to(self.base)) in self.generated, f"输出目录有未知文件 {p}")
        for key in self.generated:
            path = self.path(key)
            if path.exists():
                require(key in previous, f"拒绝覆盖非托管文件 {path}，请先另存")
                private(path.parent)
                require(digest(read(path)) == previous[key], f"发现手改 {path}，请另存或恢复上次输出")
        if any(k.startswith("idea/") for k in self.generated):
            if self.idea.exists():
                private(self.idea)
            names = {f"Ingot DEV {s}" for s in SERVICES}
            paths = [p for p in self.idea.glob("*.xml") if "idea/" + p.name not in self.generated]
            paths.extend((self.idea.parent.parent / ".run").glob("*.run.xml"))
            workspace = self.idea.parent / "workspace.xml"
            if workspace.is_file():
                paths.append(workspace)
            for path in paths:
                try:
                    with path.open("rb") as stream:
                        for _, node in ET.iterparse(stream):
                            require(node.tag != "configuration" or node.get("name") not in names,
                                    f"IDEA 同名配置冲突，请在 IDE 中保留并改名 {path}")
                            node.clear()
                except ET.ParseError as exc:
                    raise Problem(f"无法核对 IDEA 配置名称，请检查 {path}") from exc
        return manifest

    def save(self, files):
        changes = {}
        for key, value in files.items():
            old = read(self.path(key))
            if old != value:
                changes[key] = {"before": old, "after": value}
        if not changes:
            return
        journal = {"transaction": uuid.uuid4().hex, "changes": changes}
        require(not self.pending.exists(), "存在未完成写入，请先恢复")
        atomic(self.pending, dump(journal))
        self.finish(journal)

    def finish(self, journal):
        # The journal and previous contents remain private. Install stable material before any output.
        changes = journal.get("changes", journal)
        transaction = uuid.UUID(journal["transaction"]).hex if "transaction" in journal else None
        stages = {}
        for key, change in changes.items():
            path = self.path(key)
            stages[key] = path.with_name(f".ingot-{transaction}-{path.name}") if transaction else None
            if transaction:
                recover_stage(path, stages[key], change["after"])
            require(read(path) in (change["before"], change["after"]),
                    f"中断后文件被修改，请先核对 {path} 和 .pending.json")
        atomic(self.base / ".previous.json", dump({k: v["before"] for k, v in changes.items()}))
        priority = {"secrets.json": -2, "inputs.env": -1, ".manifest.json": 1}
        for key in sorted(changes, key=lambda k: priority.get(k, 0)):
            path, change = self.path(key), changes[key]
            if read(path) != change["after"]:
                atomic(path, change["after"], exclusive=change["before"] is None, stage=stages[key])
            require(read(path) == change["after"], f"写入未完成，请重新准备 {path}")
        self.pending.unlink()
        sync_directory(self.base)
