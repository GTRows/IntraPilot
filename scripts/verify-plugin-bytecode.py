import argparse
import hashlib
import io
import re
import sys
from pathlib import Path
from zipfile import BadZipFile, ZipFile

ROOT = Path(__file__).resolve().parents[1]


def check_package(path, java):
    checked = jars = 0
    failures = []
    with ZipFile(path) as package:
        for entry in package.infolist():
            if not entry.filename.endswith(".jar"):
                continue
            jars += 1
            with ZipFile(io.BytesIO(package.read(entry))) as jar:
                manifest = jar.read("META-INF/MANIFEST.MF") if "META-INF/MANIFEST.MF" in jar.namelist() else b""
                multi = re.search(rb"(?im)^Multi-Release:[ \t]*true[ \t]*\r?$", manifest)
                for item in jar.infolist():
                    if not item.filename.endswith(".class"):
                        continue
                    version = re.match(r"META-INF/versions/([0-9]+)/", item.filename)
                    if version and (not multi or int(version[1]) > java):
                        continue
                    checked += 1
                    with jar.open(item) as stream:
                        header = stream.read(8)
                    major = int.from_bytes(header[6:], "big")
                    if len(header) != 8 or header[:4] != b"\xca\xfe\xba\xbe" or major < 45:
                        reason = "invalid class header"
                    elif major > java + 44:
                        reason = f"class version {major} exceeds {java + 44}"
                    elif major >= 56 and header[4:6] == b"\xff\xff":
                        reason = "requires preview features"
                    else:
                        continue
                    failures.append(f"{entry.filename}!{item.filename} ({reason})")
    if not checked:
        raise ValueError("No applicable classes found in the distribution JARs")
    if failures:
        raise ValueError(f"{len(failures)} incompatible classes\n" + "\n".join(failures[:10]))
    return checked, jars


def main():
    parser = argparse.ArgumentParser(description="Check the Java baseline of a local IntelliJ plugin ZIP.")
    parser.add_argument("archive", type=Path)
    args = parser.parse_args()
    properties = (ROOT / "gradle.properties").read_text(encoding="utf-8")
    versions = re.findall(r"(?m)^javaVersion\s*=\s*(\d+)\s*$", properties)
    if len(versions) != 1:
        raise ValueError("Expected one javaVersion in gradle.properties")
    java = int(versions[0])
    checked, jars = check_package(args.archive, java)
    print(f"PASS Java {java} class headers for {checked} classes across {jars} JARs")
    print("SHA-256", hashlib.sha256(args.archive.read_bytes()).hexdigest())


if __name__ == "__main__":
    try:
        main()
    except (ValueError, OSError, BadZipFile) as error:
        sys.exit(f"FAIL {error}")
