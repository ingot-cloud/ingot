"""受限部署工具容器的私有管道入口。宿主机仅接收选定服务需要的材料。"""
import json
import os
from pathlib import Path
import sys
import tempfile


def collect_release(package, baseline, template):
    from instance import compatible, preserve_keys, security_inputs
    from materials import (FIELD_SERVICES, collect, field_history, field_name, filehash,
                           need, read, validate_config)
    from runtime_env import read_env

    manifest = read(package / "manifest.json")
    need(manifest["kind"] == "delivery" and manifest["environmentMaterial"]["state"] == "included",
         "需要受保护的客户包")
    with tempfile.TemporaryDirectory() as tmp:
        folder = Path(tmp)
        collect(package, manifest, folder)
        compose, parts, identity, _ = validate_config(package, manifest, folder)
        peers, history = security_inputs(folder, parts)
        common = read_env(folder / "runtime/common.env")
        rows, values, fields = {}, {}, {}
        for service, inputs in parts.items():
            env = {**common, **read_env(folder / f"runtime/{service}.env")}
            row = dict(inputs=inputs, historical=history[service], peers=peers[service])
            old = baseline.get(service)
            if service in FIELD_SERVICES:
                name = field_name(service)
                history[service].update(field_history(folder, service, manifest["environment"], env))
                inputs[name] = filehash(folder / name)
                fields[service] = (folder / name).read_bytes().decode("utf-8")
                row["active"] = json.loads(fields[service])["active"]
                if old and old["active"] != row["active"]:
                    need("field/data/" + row["active"] in old["historical"]
                         and history[service] == old["historical"],
                         "请先仅预装新版本并确认所有副本收敛，再单独切换写版本")
            if old:
                preserve_keys(old, history[service])
            rows[service], values[service] = row, env
        compatible(rows if manifest["scope"] == "full" else {**baseline, **rows})
        return dict(identity=identity, compose=compose, rows=rows, values=values, fields=fields,
                    template=(package / "services" / template).read_text())


if __name__ == "__main__":
    os.umask(0o077)
    sys.path.insert(0, "/opt/ingot")
    from verify import verify
    from materials import Invalid, filehash, need
    try:
        pkg = Path("/release")
        request = json.load(sys.stdin)
        verify(pkg)
        need(filehash(pkg / "manifest.json") == request["manifest"], "交付清单已变化")
        sys.path.insert(0, "/release/services")
        result = collect_release(pkg, request["baseline"], request["template"])
    except Invalid as error:
        result = {"error": str(error)}
    except Exception:
        sys.exit(1)
    sys.stdout.write(json.dumps(result, separators=(",", ":")))
