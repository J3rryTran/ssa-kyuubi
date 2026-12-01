#!/usr/bin/env python3
# Licensed to the Apache Software Foundation (ASF) under one or more
# contributor license agreements. See the NOTICE file distributed with
# this work for additional information regarding copyright ownership.
# The ASF licenses this file to You under the Apache License, Version 2.0
# (the "License"); you may not use this file except in compliance with
# the License. You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

"""Pinned bundle packaging. Native loading is ONLY done by the explicit probe command."""

import argparse
import hashlib
import json
from pathlib import Path
import platform
import re
import shutil
import subprocess
import sys
import tempfile
from urllib.request import urlopen
import zipfile


PLUGIN = "org/apache/gluten/GlutenPlugin.class"
NATIVE = ("linux/amd64/libgluten.so", "linux/amd64/libvelox.so")


class PackageError(ValueError):
    pass


def require(condition, message):
    if not condition:
        raise PackageError(message)


def sha256(path):
    digest = hashlib.sha256()
    with Path(path).open("rb") as stream:
        for block in iter(lambda: stream.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def properties(text):
    return dict(line.strip().split("=", 1) for line in text.splitlines()
                if "=" in line and not line.lstrip().startswith(("#", "!")))


def verify_bundle(path, spec):
    path = Path(path)
    require(path.is_file(), "Gluten artifact is missing")
    require(path.stat().st_size == spec["size"], "Gluten size mismatch (or unresolved LFS pointer)")
    require(sha256(path) == spec["sha256"], "Gluten SHA-256 mismatch")
    with zipfile.ZipFile(path) as bundle:
        names = bundle.namelist()
        required = (PLUGIN, "org/apache/spark/shuffle/sort/ColumnarShuffleManager.class",
                    "gluten-build-info.properties", "META-INF/LICENSE", "META-INF/NOTICE", *NATIVE)
        require(all(names.count(name) == 1 for name in required),
                "Bundle has missing or duplicate required entries")
        build = properties(bundle.read("gluten-build-info.properties").decode("utf-8"))
        expected = {"gluten_version": spec["glutenVersion"], "spark_version": spec["sparkVersion"],
                    "hadoop_version": spec["hadoopVersion"],
                    "backend_type": "velox", "java_version": str(spec["javaMajor"]),
                    "revision": spec["glutenRevision"], "velox_revision": spec["veloxRevision"]}
        require(all(build.get(key) == value for key, value in expected.items()),
                "Bundle build metadata does not match the approved candidate")
        require(build.get("scala_version", "").startswith(spec["scalaBinaryVersion"] + "."),
                "Bundle Scala binary version mismatch")
        native = {}
        for name in NATIVE:
            with bundle.open(name) as stream:
                header = stream.read(20)
                require(header[:6] == b"\x7fELF\x02\x01" and header[18:20] == b"\x3e\x00",
                        "Native entry must be ELF64 little-endian x86-64")
                digest = hashlib.sha256(header)
                for block in iter(lambda: stream.read(1024 * 1024), b""):
                    digest.update(block)
            native[name] = {"sha256": digest.hexdigest(), "size": bundle.getinfo(name).file_size}
    return {"build": build, "nativeLibraries": native}


def verify_spark(spark_home, spec):
    jars = Path(spark_home) / "jars"
    require(jars.is_dir(), "A real local Spark distribution with jars/ is required")
    checks = {"spark-core_*.jar": f"spark-core_2.12-{spec['sparkVersion']}.jar",
              "spark-sql_*.jar": f"spark-sql_2.12-{spec['sparkVersion']}.jar",
              "spark-sql-api_*.jar": f"spark-sql-api_2.12-{spec['sparkVersion']}.jar",
              "spark-catalyst_*.jar": f"spark-catalyst_2.12-{spec['sparkVersion']}.jar",
              "spark-unsafe_*.jar": f"spark-unsafe_2.12-{spec['sparkVersion']}.jar",
              "scala-library-*.jar": None,
              "kyuubi-spark-sql-engine_*.jar": "kyuubi-spark-sql-engine_2.12-1.10.3.jar",
              "kyuubi-spark-authz-shaded_*.jar": "kyuubi-spark-authz-shaded_2.12-1.10.3.jar"}
    selected = {}
    for pattern, expected in checks.items():
        matches = sorted(jars.glob(pattern))
        require(len(matches) == 1, f"Expected exactly one {pattern} in Spark jars")
        path = matches[0]
        require(path.name == expected if expected else path.name.startswith("scala-library-2.12."),
                f"Incompatible Spark/Scala/Kyuubi JAR: {path.name}")
        selected[path.name] = sha256(path)
    scala_version = next(name for name in selected if name.startswith("scala-library-"))
    scala_version = scala_version.removeprefix("scala-library-").removesuffix(".jar")
    for artifact in ("scala-compiler", "scala-reflect"):
        matches = list(jars.glob(artifact + "-*.jar"))
        require(not matches or (len(matches) == 1 and
                                matches[0].name == f"{artifact}-{scala_version}.jar"),
                f"Duplicate or mismatched {artifact} version")
    for path in sorted(jars.glob("*.jar")):
        require("gluten" not in path.name.lower(),
                "Remove Gluten JARs from the input Spark jars; use the private bundle directory")
        require(zipfile.is_zipfile(path), f"Invalid JAR or unresolved LFS pointer: {path.name}")
        with zipfile.ZipFile(path) as jar:
            require(PLUGIN not in jar.namelist(), "Gluten plugin leaked into Spark default classpath")
    return selected


def stage(destination, local_artifact, spec):
    destination = Path(destination)
    destination.mkdir(parents=True, exist_ok=True)
    target = destination / spec["fileName"]
    require(not target.exists(), "Refusing to replace an existing staged artifact")
    if local_artifact:
        verify_bundle(local_artifact, spec)
        shutil.copyfile(local_artifact, target)
    else:
        require(spec["url"].startswith("https://"), "Artifact URL must use HTTPS")
        partial = destination / (spec["fileName"] + ".partial")
        require(not partial.exists(), "Refusing to replace an existing partial artifact")
        try:
            with urlopen(spec["url"], timeout=45) as response, partial.open("xb") as stream:
                require(response.geturl().startswith("https://"), "Insecure artifact redirect")
                count = 0
                while True:
                    block = response.read(1024 * 1024)
                    if not block:
                        break
                    count += len(block)
                    require(count <= spec["size"], "Artifact exceeds the pinned size")
                    stream.write(block)
            verify_bundle(partial, spec)
            partial.rename(target)
        finally:
            if partial.exists():
                partial.unlink()
    # Recheck the staged copy too. No user-provided checksum/version override is accepted.
    verify_bundle(target, spec)
    print("Pinned Gluten candidate staged; OFF remains the default")


def install(root, spark_home, enabled, spec):
    root = Path(root)
    jars = list((root / "jars").glob("*.jar"))
    descriptor = {"schemaVersion": 1, "runtimeId": spec["runtimeId"],
                  "presetVersion": spec["presetVersion"], "packaged": enabled,
                  "defaultAcceleration": "NONE", "nativeAcceptance": "UNTESTED",
                  "rangerAcceptance": "UNTESTED"}
    if enabled:
        require(platform.machine() == spec["architecture"], "Gluten candidate requires linux/amd64")
        require(platform.system() == "Linux", "Gluten candidate requires Linux")
        require(f"{sys.version_info.major}.{sys.version_info.minor}" == spec["pythonMinor"],
                "Python runtime mismatch")
        release = properties(Path("/etc/os-release").read_text())
        require(release.get("ID", "").strip('"') == spec["osId"] and
                release.get("VERSION_ID", "").strip('"') == spec["osVersion"], "OS mismatch")
        java = subprocess.run(["java", "-version"], check=True, capture_output=True, text=True)
        require(re.search(r'version "17[.\"]', java.stdout + java.stderr), "Java 17 is required")
        require(len(jars) == 1 and jars[0].name == spec["fileName"], "Unexpected private bundle layout")
        details = verify_bundle(jars[0], spec)
        descriptor.update(details)
        descriptor["artifact"] = {key: spec[key] for key in ("fileName", "sha256", "size",
                                                            "url", "repositoryCommit")}
        descriptor["sparkJars"] = verify_spark(spark_home, spec)
        descriptor["sparkJarInventory"] = sorted(path.name for path in
                                                  (Path(spark_home) / "jars").glob("*.jar"))
        descriptor["runtime"] = {"osId": release["ID"].strip('"'),
                                 "osVersion": release["VERSION_ID"].strip('"'),
                                 "pythonMinor": f"{sys.version_info.major}.{sys.version_info.minor}",
                                 "javaVersion": (java.stdout + java.stderr).strip(),
                                 "architecture": platform.machine()}
        # This is the declared build input, not an attestation of the resulting image digest.
        descriptor["expectedBaseImage"] = spec["baseImage"]
        descriptor["platform"] = "linux/amd64"
        with zipfile.ZipFile(jars[0]) as bundle:
            licenses = root / "licenses"
            licenses.mkdir(exist_ok=True)
            for name in ("LICENSE", "NOTICE"):
                (licenses / name).write_bytes(bundle.read("META-INF/" + name))
    else:
        require(not jars, "Gluten is disabled but a private bundle was staged")
    root.mkdir(parents=True, exist_ok=True)
    (root / "runtime.json").write_text(json.dumps(descriptor, indent=2, sort_keys=True) + "\n")
    print(json.dumps({"packaged": enabled, "defaultAcceleration": "NONE",
                      "nativeAcceptance": "UNTESTED"}))


def probe_native(root, spec):
    # Explicit opt-in: run inside a resource-limited container, never during packaging/import.
    import ctypes
    root = Path(root)
    require(json.loads((root / "runtime.json").read_text())["packaged"], "No Gluten bundle packaged")
    artifact = root / "jars" / spec["fileName"]
    verify_bundle(artifact, spec)
    with tempfile.TemporaryDirectory(prefix="gluten-native-probe-") as directory:
        with zipfile.ZipFile(artifact) as bundle:
            for name in NATIVE:
                path = Path(directory) / Path(name).name
                path.write_bytes(bundle.read(name))
                ctypes.CDLL(str(path), mode=ctypes.RTLD_GLOBAL)
    print("Native dlopen succeeded; this is NOT a Spark executor/Ranger acceptance test")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("command", choices=("stage", "verify-spark", "install", "probe-native"))
    parser.add_argument("--destination")
    parser.add_argument("--jar")
    parser.add_argument("--spark-home", default="/opt/spark")
    parser.add_argument("--root", default="/opt/gluten")
    parser.add_argument("--enabled", choices=("true", "false"), default="false")
    args = parser.parse_args(argv)
    spec = json.loads(Path(__file__).with_name("artifact.json").read_text())
    if args.command == "stage":
        require(args.destination, "--destination is required")
        stage(args.destination, args.jar, spec)
    elif args.command == "verify-spark":
        verify_spark(args.spark_home, spec)
    elif args.command == "install":
        install(args.root, args.spark_home, args.enabled == "true", spec)
    else:
        probe_native(args.root, spec)


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, zipfile.BadZipFile, KeyError, subprocess.SubprocessError) as error:
        print(f"Gluten packaging failed: {error}", file=sys.stderr)
        sys.exit(1)
