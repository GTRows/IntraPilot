"""Validate a reviewed offline overlay and report outstanding release prerequisites."""
import argparse
import hashlib
import io
import json
import re
import subprocess
import sys
import xml.etree.ElementTree as ET
from pathlib import Path
from zipfile import ZipFile

from verify_idea_targets import validate

ROOT = Path(__file__).resolve().parents[1]
SCRIPTS = ROOT / "scripts"
ID = "io.github.gtrows.intrapilot"


def require(value, why):
    if not value:
        raise ValueError(why)


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def run(*command):
    return subprocess.check_output(list(command), cwd=ROOT, text=True).strip()


def verify_archive(directory, expected):
    meta = read(directory / "verified.json")
    require(re.fullmatch("[0-9a-f]{64}", expected) and meta["sha256"] == expected, "Unexpected receipt")
    props = dict(re.findall(r"^(\w+) *= *(\S+)", (ROOT / "gradle.properties").read_text(), re.M))
    version = props["pluginVersion"] + "-" + props["pluginSinceBuild"]
    archive = directory / "packed2" / f"IntraPilot-{version}.zip"
    require(hashlib.sha256(archive.read_bytes()).hexdigest() == expected, "Archive changed")
    require(re.fullmatch("[0-9a-f]{40}", meta["commit"]), "Invalid code revision")
    run("git", "merge-base", "--is-ancestor", meta["commit"], "HEAD")
    run("git", "diff", "--exit-code", meta["commit"], "--", "src", "gradle.properties", "build.gradle.kts")
    inputs = read(directory / "inputs.json")
    require(inputs and len(inputs) == meta["sourcesVerified"], "Missing source manifest")
    for name, digest in inputs.items():
        file = (ROOT / name.replace("\\", "/")).resolve()
        require(file.is_relative_to(ROOT / "src") and hashlib.sha256(file.read_bytes()).hexdigest() == digest,
                "Source does not match build input")
    with ZipFile(archive) as package:
        require(not package.testzip() and len(set(package.namelist())) == len(package.namelist()), "Invalid ZIP")
        with ZipFile(io.BytesIO(package.read("IntraPilot/lib/" + archive.stem + ".jar"))) as jar:
            xml = ET.fromstring(jar.read("META-INF/plugin.xml"))
            require(xml.findtext("id") == ID and xml.findtext("version") == version, "Wrong plugin or version")
            require(xml.find("idea-version").attrib == {"since-build": "252.27397.103", "until-build": "263.*"},
                    "Unexpected build range")
            classes = list((directory / "patch").rglob("*.class"))
            require(classes and len(classes) == meta["overlayClassesMatched"], "Incomplete patch")
            for file in classes:
                require(jar.read(file.relative_to(directory / "patch").as_posix()) == file.read_bytes(), "Class mismatch")
    checks = {}
    for ide in meta["pluginVerifier"]:
        require(re.fullmatch(r"(IU|IC)-\d+\.\d+\.\d+", ide), "Invalid verifier target")
        verdict = directory / "packed2" / "verifier" / ide / "plugins" / ID / version / "verification-verdict.txt"
        result = verdict.read_text().strip()
        require(result == meta["pluginVerifier"][ide] and result.startswith("Compatible."), "Verifier mismatch")
        checks[ide] = result
    require("IC-252.27397.103" in checks and {x[3:6] for x in checks} == {"252","253","261","262","263"}
            and (directory / "packed2/verifier.exit").read_text().strip() == "0", "Missing verifier line")
    validate(checks)
    return archive, checks


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--out", required=True, type=Path)
    for name in ("image", "jna", "compiler"):
        parser.add_argument("--" + name, required=True)
    args = parser.parse_args()
    d = args.directory.resolve()
    out = args.out.resolve()
    out.mkdir(parents=True, exist_ok=False)
    archive, checks = verify_archive(d, args.sha256)
    report = dict(sha256=args.sha256, verifier=checks,
                  bootstrap=run(sys.executable, SCRIPTS / "verify-bootstrap.py"),
                  bytecode=run(sys.executable, SCRIPTS / "verify-plugin-bytecode.py", archive),
                  blockers=[p.name for p in (ROOT / "config/security").glob("*_BLOCKED")],
                  publicationAuthorized=False)
    for mode in ("offline", "https"):
        command = [sys.executable, SCRIPTS / "verify-isolated-runtime.py", "--image", args.image,
                   "--archive", archive, "--sha256", args.sha256, "--harness", d / "release-check.args",
                   "--jna", args.jna, "--out", out / mode]
        if mode == "https":
            command.extend(["--compiler", args.compiler])
        run(*command)
        result = read(out / mode / "result.json")
        require(result["passed"] and result["sha256"] == args.sha256, "Lab verification failed")
        report[mode] = result
    report["certificate"] = json.loads(run("pwsh", "-NoProfile", "-NonInteractive", "-File",
                                           SCRIPTS / "Manage-SigningIdentity.ps1"))
    require(report["certificate"].pop("PairVerified"), "Signing identity check failed")
    report["certificate"].pop("Certificate")
    (out / "preflight.json").write_text(json.dumps(report, indent=2))
    print("Local checks passed. Review SECURITY.md. No signing or publication.")
    if report["blockers"]:
        print("HOLD", *report["blockers"])
        return 2
    return 0


if __name__ == "__main__":
    sys.exit(main())
