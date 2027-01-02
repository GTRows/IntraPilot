"""Probe a reviewed local IntraPilot archive with each matching IDE runtime."""
import argparse
import hashlib
import json
import os
from pathlib import Path
import subprocess
import tempfile
import zipfile

from verify_idea_targets import REQUIRED


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--ides", type=Path, nargs="+", required=True)
    args = parser.parse_args()
    results = {}
    with tempfile.TemporaryDirectory() as folder:
        root = Path(folder)
        with args.archive.open("rb") as data:
            if hashlib.file_digest(data, "sha256").hexdigest() != args.sha256:
                raise ValueError("Unexpected archive")
            with zipfile.ZipFile(data) as package:
                jar = package.extract("IntraPilot/lib/" + args.archive.stem + ".jar", root)
        source = Path(__file__).with_name("NativeApiProbe.java")
        subprocess.run(["javac", "--release", "21", "-proc:none", "-d", root, source], check=True)
        for ide in args.ides:
            build = (ide / "build.txt").read_text().strip()
            if build not in REQUIRED or build in results:
                raise ValueError("Unexpected or repeated build " + build)
            libraries = [ide / "lib", ide / "plugins/terminal/lib", ide / "plugins/DatabaseTools/lib"]
            cp = [root, Path(jar)] + [jar_path for lib in libraries for jar_path in sorted(lib.rglob("*.jar"))]
            runtime = ide / "jbr"
            if (runtime / "Contents/Home").exists():
                runtime = runtime / "Contents/Home"
            java = runtime / "bin" / ("java.exe" if os.name == "nt" else "java")
            options = root / "probe.args"
            options.write_text('-cp "' + os.pathsep.join(path.resolve().as_posix() for path in cp) + '"')
            result = subprocess.check_output([java, "-Djava.awt.headless=true", "-Xmx512m",
                                              "@" + str(options), "NativeApiProbe", build], text=True)
            if result.strip() != build + " OK":
                raise ValueError("Incomplete API probe " + build)
            results[build] = result.strip()
    if results.keys() != REQUIRED:
        raise ValueError("Incomplete API matrix")
    print(json.dumps({"sha256": args.sha256, "builds": results}))


if __name__ == "__main__":
    main()
