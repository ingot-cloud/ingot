#!/usr/bin/env python3
"""Package the frozen A server images from the P03 Boot JAR manifest."""

import argparse
import gzip
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory


REPO = Path(__file__).resolve().parents[2]
BACKEND_COMMIT = "28beaeb119cc6310b7c7506765f00da492feef51"
BASE_IMAGE = "docker-registry.ingotcloud.top/amazoncorretto:21"
MODULES = {
    "auth": "ingot-auth/ingot-auth-provider",
    "bff": "ingot-bff",
    "gateway": "ingot-gateway",
    "iam": "ingot-iam/ingot-iam-provider",
    "member": "ingot-member/ingot-member-provider",
    "security": "ingot-security/ingot-security-provider",
}


def capture(*args):
    return subprocess.check_output(args, cwd=REPO)


def docker(*args):
    subprocess.run(("docker", *args), check=True)


def inspect(image):
    return json.loads(capture("docker", "image", "inspect", image))[0]


def sha256(file):
    digest = hashlib.sha256()
    with file.open("rb") as stream:
        for chunk in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("artifact_manifest", type=Path)
    parser.add_argument("destination", type=Path)
    parser.add_argument("--architecture", choices=("arm64", "amd64"), required=True)
    args = parser.parse_args()

    manifest = args.artifact_manifest.resolve()
    destination = args.destination.resolve()
    if destination.exists():
        parser.error("destination already exists")
    artifacts = json.loads(manifest.read_text())["A"]
    if artifacts["backendCommit"] != BACKEND_COMMIT:
        parser.error("manifest does not describe the approved A baseline")
    jars_by_name = {Path(jar["path"]).name: jar for jar in artifacts["bootJars"]}
    inputs = {}
    for service, module in MODULES.items():
        jar = jars_by_name[f"{Path(module).name}-0.1.0.jar"]
        source = manifest.parent / jar["path"]
        if sha256(source) != jar["sha256"]:
            parser.error(f"JAR hash mismatch for {service}")
        dockerfile = f"ingot-service/{module}/src/main/docker/prod/Dockerfile"
        inputs[service] = (source, jar["sha256"], dockerfile)

    base = inspect(BASE_IMAGE)
    platform = f"linux/{args.architecture}"
    if (base["Os"], base["Architecture"]) != ("linux", args.architecture):
        parser.error(f"load a {platform} copy of {BASE_IMAGE} first")
    base_layers = base["RootFS"]["Layers"]
    tag = f"0.1.0-prod-{args.architecture}-session-ledger-perf-a-{args.architecture}"
    images = {}
    with TemporaryDirectory(prefix="package-a-", dir=destination.parent) as temporary:
        staging = Path(temporary)
        for service, (source, jar_sha256, dockerfile) in inputs.items():
            image = f"localhost:5994/ingot/{service}:{tag}"
            recipe = capture("git", "show", f"{BACKEND_COMMIT}:{dockerfile}")
            with TemporaryDirectory(dir=staging) as context_dir:
                context = Path(context_dir)
                (context / "Dockerfile").write_bytes(recipe)
                shutil.copyfile(source, context / "app.jar")
                docker("build", "--pull=false", "--network", "none", "--platform", platform,
                       "--tag", image, str(context))

            metadata = inspect(image)
            if (metadata["Os"], metadata["Architecture"]) != ("linux", args.architecture):
                raise RuntimeError(f"wrong image architecture for {service}")
            if metadata["RootFS"]["Layers"][:len(base_layers)] != base_layers:
                raise RuntimeError(f"unexpected base layers for {service}")
            container = capture("docker", "create", "--pull=never", "--network", "none", image).decode().strip()
            try:
                with TemporaryDirectory(dir=staging) as extraction:
                    packaged_jar = Path(extraction) / "app.jar"
                    docker("cp", f"{container}:/app/app.jar", str(packaged_jar))
                    if sha256(packaged_jar) != jar_sha256:
                        raise RuntimeError(f"packaged JAR hash mismatch for {service}")
            finally:
                docker("rm", "-v", container)

            options = next(env.removeprefix("JAVA_OPTS=") for env in metadata["Config"]["Env"]
                           if env.startswith("JAVA_OPTS="))
            images[service] = {
                "reference": image,
                "imageId": metadata["Id"],
                "jarSha256": jar_sha256,
                "dockerfile": dockerfile,
                "dockerfileSha256": hashlib.sha256(recipe).hexdigest(),
                "javaOptions": options.split(),
                "healthcheck": metadata["Config"]["Healthcheck"]["Test"],
            }

        package = staging / "package"
        package.mkdir()
        archive = package / "images.tar.gz"
        references = [image["reference"] for image in images.values()]
        with subprocess.Popen(("docker", "image", "save", *references), stdout=subprocess.PIPE) as save:
            with gzip.open(archive, "wb", compresslevel=1) as compressed:
                shutil.copyfileobj(save.stdout, compressed)
            if save.wait() != 0:
                raise RuntimeError("docker image save failed")

        evidence = {
            "backendCommit": BACKEND_COMMIT,
            "frontendCommit": artifacts["frontendCommit"],
            "sourceArtifactManifestSha256": sha256(manifest),
            "platform": platform,
            "baseImage": {"reference": BASE_IMAGE, "imageId": base["Id"], "repoDigests": base["RepoDigests"]},
            "images": images,
            "archive": {"path": archive.name, "sha256": sha256(archive), "bytes": archive.stat().st_size},
        }
        (package / "manifest.json").write_text(json.dumps(evidence, indent=2) + "\n")
        package.rename(destination)


if __name__ == "__main__":
    main()
