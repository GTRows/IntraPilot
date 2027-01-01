import io
import runpy
import tempfile
import unittest
from pathlib import Path
from zipfile import ZipFile

check_package = runpy.run_path(str(Path(__file__).with_name("verify-plugin-bytecode.py")))["check_package"]


class PluginBytecodeTest(unittest.TestCase):
    def check(self, classes, multi=False):
        with tempfile.TemporaryDirectory() as tmp:
            archive = Path(tmp) / "test.zip"
            data = io.BytesIO()
            with ZipFile(data, "w") as jar:
                if multi:
                    jar.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\r\nMulti-Release: true\r\n\r\n")
                for name, header in classes.items():
                    jar.writestr(name, header)
            with ZipFile(archive, "w") as package:
                package.writestr("IntraPilot/lib/fixture.jar", data.getvalue())
            return check_package(archive, 21)

    def test_baseline(self):
        self.assertEqual((2, 1), self.check({"Old.class": header(61), "Current.class": header(65)}))

    def test_newer_class_is_not_loadable(self):
        with self.assertRaisesRegex(ValueError, "class version 69 exceeds 65"):
            self.check({"Current.class": header(65), "Unexpected.class": header(69)})

    def test_multi_release_entries(self):
        classes = {"Base.class": header(61), "META-INF/versions/25/Base.class": header(69)}
        self.assertEqual((1, 1), self.check(classes, multi=True))
        classes["META-INF/versions/21/Base.class"] = header(69)
        with self.assertRaisesRegex(ValueError, "class version 69 exceeds 65"):
            self.check(classes, multi=True)

    def test_malformed_preview_and_empty_packages(self):
        for sample in ({"Short.class": b"\xca\xfe"}, {"Preview.class": header(65, 65535)}, {}):
            with self.subTest(sample=sample), self.assertRaises(ValueError):
                self.check(sample)


def header(major, minor=0):
    return b"\xca\xfe\xba\xbe" + minor.to_bytes(2, "big") + major.to_bytes(2, "big")


if __name__ == "__main__":
    unittest.main()
