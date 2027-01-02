"""Run an existing Windows headless test selection with a restricted Linux JDK container."""
import argparse
import contextlib
import hashlib
import json
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import uuid
import zipfile


def require(ok, message):
    if not ok:
        raise ValueError(message)


def compile_probe(harness, archive, target, compiler):
    lines = [line.strip('"') for line in harness.read_text().splitlines()]
    cp = lines[lines.index("-cp") + 1]
    plugin = harness.parent / "IntraPilot/lib" / (archive.stem + ".jar")
    source = Path(__file__).with_name("ScopedTransportTest.kt").resolve()
    options = ["-jvm-target", "21", "-api-version", "2.2", "-no-stdlib", "-no-reflect", "-Xfriend-paths=" + plugin.resolve().as_posix(),
               "-classpath", cp, "-d", target.resolve().as_posix(), source.as_posix()]
    argfile = target.parent / "compile.args"
    argfile.write_text("\n".join(f'"{f}"' for f in options))
    subprocess.run(["java", "-XX:ActiveProcessorCount=2", "-Xmx1000m", "-cp", str(compiler / "*"),
                    "org.jetbrains.kotlin.cli.jvm.K2JVMCompiler", "@" + str(argfile)], check=True)
    argfile.unlink()


@contextlib.contextmanager
def network(transport):
    if not transport:
        yield ["--network=none"]
        return
    name = "intrapilot-qa-" + uuid.uuid4().hex
    mode = "com.docker.network.bridge.gateway_mode_ipv4"
    subprocess.run(["docker", "network", "create", "--driver=bridge", "--internal",
                    "--opt", mode + "=isolated", "--opt", "com.docker.network.bridge.enable_icc=false",
                    name], check=True, stdout=subprocess.DEVNULL)
    try:
        config = json.loads(subprocess.check_output(["docker", "network", "inspect", name]))[0]
        require(config["Internal"] and not config["EnableIPv6"] and config["Options"][mode] == "isolated"
                and not config["Containers"], "Network isolation unavailable")
        yield ["--network=" + name, "--dns=127.0.0.1"]
    finally:
        subprocess.run(["docker", "network", "rm", name], check=True, stdout=subprocess.DEVNULL)


TLS = """
test "$(ls /sys/class/net | sort | xargs)" = 'eth0 lo'
awk 'NR > 1 && $2 == "00000000" {exit 35}' /proc/net/route
export LAB_ADDRESS="$(hostname -i | cut -d' ' -f1)"
test -n "$LAB_ADDRESS"
export LAB_TLS="$(openssl rand -hex 24)"
keytool -genkeypair -alias synthetic -keystore /tmp/lab/test.p12 -storetype PKCS12 -storepass:env LAB_TLS -keyalg RSA -keysize 2048 -validity 1 -dname CN=review.invalid -ext SAN=dns:review.invalid,dns:model.invalid
keytool -exportcert -alias synthetic -keystore /tmp/lab/test.p12 -storepass:env LAB_TLS -file /tmp/lab/test.crt
keytool -importcert -noprompt -alias synthetic -keystore /tmp/lab/trust.p12 -storepass:env LAB_TLS -file /tmp/lab/test.crt
printf '"-Djavax.net.ssl.trustStore=/tmp/lab/trust.p12"\\n"-Djavax.net.ssl.trustStorePassword=%s"\\n' "$LAB_TLS" > /tmp/lab/trust.args
"""

def stage(args, root):
    lines = [line.strip('"') for line in args.harness.read_text().splitlines()]
    cp = lines.index("-cp")
    require(lines[cp+2] == "Check" and "-Djava.awt.headless=true" in lines, "Expected reviewed Check launcher")
    tests = lines[cp+3:]
    require(tests and all(re.fullmatch(r"ee\.carlrobert\.codegpt\.[\w.#$]+", t) for t in tests), "Invalid selector")
    flags = [flag for flag in lines[:cp] if flag.startswith(("-D", "--add-opens="))
             and ":/" not in flag and "sun.awt.windows" not in flag]
    sdk = Path(next(flag.split("=", 1)[1] for flag in lines if flag.startswith("-Didea.home.path=")))
    plugin = args.harness.parent / "IntraPilot"
    require(all(not flag.startswith(("-Djava.system.class.loader", "-Djava.security.")) for flag in flags),
            "Unsupported JVM override")
    paths = []
    libs = set()
    with zipfile.ZipFile(args.archive) as package:
        for n, entry in enumerate(lines[cp+1].split(";")):
            path = Path(entry)
            if path.is_dir():
                target = root / f"tests{n}"
                launcher = path / "Check.class"
                sources = [launcher] if launcher.is_file() else list((path / "ee").rglob("*.class"))
                require(sources, "Empty test directory")
                target = target.with_suffix(".jar")
                with zipfile.ZipFile(target, "w") as classes:
                    for source in sources:
                        classes.write(source, source.relative_to(path).as_posix())
            else:
                require(path.suffix == ".jar", "Only reviewed test jars supported")
                if path.is_relative_to(sdk):
                    target = root / "idea" / path.relative_to(sdk)
                elif path.is_relative_to(plugin):
                    member = "IntraPilot/" + path.relative_to(plugin).as_posix()
                    require(package.read(member) == path.read_bytes(), "Unexpected plugin dependency")
                    libs.add(member)
                    target = root / member
                else:
                    target = root / "junit" / path.name
                target.parent.mkdir(parents=True, exist_ok=True)
                shutil.copyfile(path, target)
            paths.append("/tmp/lab/fixture/" + target.relative_to(root).as_posix())
        require(libs == {p for p in package.namelist() if p.endswith(".jar")} and libs, "Incomplete JAR set")
    for file in ("bin/idea.properties", "build.txt", "product-info.json"):
        out = root / "idea" / file
        out.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(sdk / file, out)
    shutil.copyfile(args.jna, root / "libjnidispatch.so")
    if args.compiler:
        compile_probe(args.harness, args.archive, root / "transport", args.compiler)
        paths.insert(0, "/tmp/lab/fixture/transport")
        tests = ["ee.carlrobert.codegpt.integrations.ScopedTransportTest"]
    flags += ["-ea", "-Xmx1650m", "-XX:ActiveProcessorCount=2", "-Duser.home=/tmp/lab/home",
              "-Didea.home.path=/tmp/lab/fixture/idea", "-Didea.plugin.path=/tmp/lab/fixture/IntraPilot",
              "-Djna.boot.library.path=/fixture", "-Djava.io.tmpdir=/tmp/lab/temp"]
    flags += [f"-Didea.{k}.path=/tmp/lab/{k}" for k in ("config", "system", "plugins", "log")]
    (root / "suite.args").write_text("\n".join(f'"{f}"' for f in flags + ["-cp", ":".join(paths), "Check"] + tests))
    return len(libs)


RUN = """
set -eu
grep -q '^CapEff:[[:space:]]*0000000000000000$' /proc/self/status
grep -q '^NoNewPrivs:[[:space:]]*1$' /proc/self/status
test "$(id -u)" = 65534
test ! -S /var/run/docker.sock
test ! -w /fixture
mkdir -p /tmp/lab/work /tmp/lab/home /tmp/lab/temp
cd /tmp/lab/work
cp -r /fixture /tmp/lab/fixture
chmod -R a-w /tmp/lab/fixture
NETWORK_SETUP
echo ISOLATION_OK
jfr configure --input none +jdk.ProcessStart#enabled=true +jdk.ProcessStart#stackTrace=true +jdk.SocketRead#enabled=true +jdk.SocketRead#threshold=0ms +jdk.SocketWrite#enabled=true +jdk.SocketWrite#threshold=0ms --output /tmp/probe.jfc
rc=0
java -XX:StartFlightRecording=settings=/tmp/probe.jfc,filename=/tmp/probe.jfr TRUST_OPTIONS @/tmp/lab/fixture/suite.args || rc=$?
jfr summary /tmp/probe.jfr | grep -E 'jdk.(SocketRead|SocketWrite|ProcessStart)'
jfr print --events jdk.ProcessStart --stack-depth 8 /tmp/probe.jfr | sed -E 's|(command = "[^ ]*) .*|\\1 [args omitted]"|'
exit "$rc"
"""


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ("archive", "harness", "jna", "out"):
        parser.add_argument("--" + option, type=Path, required=True)
    parser.add_argument("--compiler", type=Path, help="Kotlin compiler lib directory for private HTTPS fixture")
    parser.add_argument("--image", required=True)
    parser.add_argument("--sha256", required=True)
    args = parser.parse_args()
    require(re.fullmatch("sha256:[0-9a-f]{64}", args.image), "Pin a local JDK image ID")
    require(hashlib.sha256(args.archive.read_bytes()).hexdigest() == args.sha256, "Unexpected archive")
    args.out.mkdir(parents=True, exist_ok=False)
    with tempfile.TemporaryDirectory(dir=args.out) as temp, network(args.compiler) as links:
        root = Path(temp).resolve()
        jars = stage(args, root)
        offline = 'test "$(ls /sys/class/net)" = lo\ntest "$(wc -l </proc/net/route)" = 1'
        script = RUN.replace("NETWORK_SETUP", TLS if args.compiler else offline)
        script = script.replace("TRUST_OPTIONS", "@/tmp/lab/trust.args" if args.compiler else "")
        cmd = ["docker", "run", "--rm", "--pull=never", *links, "--read-only",
               "--cap-drop=ALL", "--security-opt=no-new-privileges", "--user=65534:65534",
               "--memory=4200m", "--pids-limit=420", "--cpus=2", "--env=HOME=/tmp",
               "--tmpfs=/tmp:rw,nosuid,nodev,size=2100m,mode=1777", "--workdir=/tmp",
               "--mount", f"type=bind,src={root},target=/fixture,readonly",
               "--entrypoint=/usr/bin/timeout", args.image, "900", "sh", "-c", script]
        with (args.out / "suite.log").open("wb") as log:
            result = subprocess.run(cmd, stdout=log, stderr=subprocess.STDOUT)
    text = (args.out / "suite.log").read_text(errors="replace")
    events = {k: int(v) for k, v in re.findall(r"jdk\.(ProcessStart|SocketRead|SocketWrite)\s+(\d+)", text)}
    counts = {k: int(v) for v, k in re.findall(r"(\d+) tests (found|successful|failed|skipped|aborted)", text)}
    commands = re.findall(r'command = "([^ "]+)', text)
    passed = (result.returncode == 0 and "ISOLATION_OK" in text and len(events) == 3
              and "Unable to load JNA" not in text and "CoroutinesInternalError" not in text
              and len(commands) == events["ProcessStart"] and all(c == "/sbin/ldconfig" for c in commands)
              and text.count("com.sun.jna.NativeLibrary.getLinuxLdPaths()") == len(commands)
              and all((events[event] > 0) == bool(args.compiler) for event in ("SocketRead", "SocketWrite"))
              and (not args.compiler or "PASS HTTPS synthetic" in text)
              and counts.get("found", 0) > 0 and counts["found"] == counts.get("successful"))
    report = dict(harnessHash=hashlib.sha256(args.harness.read_bytes()).hexdigest(),
                  jnaHash=hashlib.sha256(args.jna.read_bytes()).hexdigest(), image=args.image, sha256=args.sha256, jars=jars, tests=counts, jfr=events,
                  processes=commands, network="isolated" if args.compiler else "none", passed=passed, releaseAcceptance=False)
    (args.out / "result.json").write_text(json.dumps(report, indent=2))
    print(json.dumps(report))
    raise SystemExit(0 if passed else 1)


if __name__ == "__main__":
    main()
