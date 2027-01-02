"""Run a local Plugin Verifier against five installed IDEs without downloading anything."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import tempfile


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("archive", type=Path)
    parser.add_argument("--sha256", required=True)
    parser.add_argument("--verifier", type=Path, required=True)
    parser.add_argument("--ides", type=Path, nargs=5, required=True)
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    if hashlib.sha256(args.archive.read_bytes()).hexdigest() != args.sha256:
        raise ValueError("Unexpected archive")
    args.out.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(dir=args.out) as cache:
        with (args.out / "verification.log").open("wb") as output:
            rc = subprocess.run(["java", "-XX:ActiveProcessorCount=2", "-Xmx1400m",
                                 "-Djava.io.tmpdir=" + str(Path(cache).resolve()),
                                 "-Dplugin.verifier.home.dir=" + str(Path(cache).resolve()),
                                 "-jar", args.verifier, "check-plugin", args.archive, *args.ides,
                                 "-offline", "-verification-reports-dir", args.out / "verifier"],
                                stdout=output, stderr=subprocess.STDOUT).returncode
    (args.out / "verifier.exit").write_text(str(rc))
    verdicts = {}
    for item in (args.out / "verifier").glob("*/plugins/io.github.gtrows.intrapilot/*/verification-verdict.txt"):
        build = item.relative_to(args.out / "verifier").parts[0]
        verdicts[build] = item.read_text().strip()
    if (rc or len(verdicts) != 5 or "IC-252.27397.103" not in verdicts or
            {build[3:6] for build in verdicts} != {"252", "253", "261", "262", "263"} or
            not all(text.startswith("Compatible.") for text in verdicts.values())):
        raise SystemExit("Missing target or incompatible plugin. Review the verifier output.")
    if hashlib.sha256(args.archive.read_bytes()).hexdigest() != args.sha256:
        raise ValueError("Archive changed during verification")
    result = dict(sha256=args.sha256, verifierSha256=hashlib.sha256(args.verifier.read_bytes()).hexdigest(),
                  verdicts=verdicts)
    (args.out / "matrix.json").write_text(json.dumps(result, indent=2))
    print(json.dumps(result))


if __name__ == "__main__":
    main()
