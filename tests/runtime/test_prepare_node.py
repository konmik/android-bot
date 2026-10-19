import importlib.util
import io
from pathlib import Path
import struct
import tarfile
import tempfile
import unittest
from unittest.mock import patch


spec = importlib.util.spec_from_file_location("prepare_node", Path(__file__).resolve().parents[2] / "scripts/runtime/prepare_node.py")
runtime = importlib.util.module_from_spec(spec)
spec.loader.exec_module(runtime)


def elf(*dependencies):
    payload = bytearray(1024)
    payload[:6] = b"\x7fELF\x02\x01"
    struct.pack_into("<Q", payload, 32, 64)
    struct.pack_into("<HH", payload, 54, 56, 2)
    struct.pack_into("<IIQQQQQQ", payload, 64, 1, 0, 0, 4096, 0, 1024, 1024, 0)
    struct.pack_into("<IIQQQQQQ", payload, 120, 2, 0, 256, 4352, 0, (len(dependencies) + 2) * 16, 0, 0)
    struct.pack_into("<qQ", payload, 256, 5, 4608)
    offset = 0
    for index, dependency in enumerate(dependencies):
        struct.pack_into("<qQ", payload, 272 + index * 16, 1, offset)
        name = dependency.encode() + b"\0"
        payload[512 + offset:512 + offset + len(name)] = name
        offset += len(name)
    return bytes(payload)


def archive(files):
    stream = io.BytesIO()
    with tarfile.open(fileobj=stream, mode="w") as output:
        for name, payload in files.items():
            member = tarfile.TarInfo(runtime.PREFIX + name)
            member.size = len(payload)
            output.addfile(member, io.BytesIO(payload))
    stream.seek(0)
    return tarfile.open(fileobj=stream, mode="r")


class RuntimeTests(unittest.TestCase):
    def setUp(self):
        self.packages = {
            name: runtime.Package(name, "1", f"{name}.deb", "hash", dependencies)
            for name, dependencies in {
                "nodejs": (),
                "bash": ("readline", "termux-tools"),
                "readline": (),
            }.items()
        }
        self.files = {
            "nodejs": {"bin/node": elf("libc.so"), "etc/tls/cert.pem": b"unused certificates"},
            "bash": {"bin/bash": elf("libreadline.so.8"), "share/doc/bash/COPYING": b"Bash license"},
            "readline": {"lib/libreadline.so.8": elf("libc.so"), "share/doc/readline/COPYING": b"Readline license"},
        }

    def prepare(self, output):
        with patch.object(runtime, "package_index", return_value=self.packages), patch.object(
            runtime, "package_payload", side_effect=lambda package, cache: archive(self.files[package.name])
        ):
            return runtime.prepare_architecture("x86_64", output, output)

    def test_packages_both_commands_and_licenses_on_repeated_builds(self):
        with tempfile.TemporaryDirectory() as directory:
            output = Path(directory)
            self.prepare(output)
            native = output / "jniLibs/x86_64"
            (native / "libstale.so").write_bytes(b"old")
            metadata = self.prepare(output)
            self.assertEqual({path.name for path in native.iterdir()}, {"libnode_exec.so", "libbash_exec.so", "libreadline.so"})
            self.assertEqual(runtime.normalize_elf((native / "libbash_exec.so").read_bytes())[1], ["libreadline.so"])
            licenses = output / "assets/runtime/node/licenses"
            self.assertEqual((licenses / "bash/COPYING").read_bytes(), b"Bash license")
            self.assertEqual((licenses / "readline/COPYING").read_bytes(), b"Readline license")
            self.assertFalse((output / "assets/runtime/node/cert.pem").exists())
            self.assertEqual(metadata["version"], "1")
            self.assertEqual(metadata["bashVersion"], "1")
            self.assertEqual({package["name"] for package in metadata["packages"]}, {"nodejs", "bash", "readline"})

    def test_rejects_missing_bash_library(self):
        self.files["readline"] = {}
        with tempfile.TemporaryDirectory() as directory, self.assertRaisesRegex(ValueError, "Missing dependencies for libbash_exec.so"):
            self.prepare(Path(directory))

    def test_rejects_missing_bash_executable(self):
        del self.files["bash"]["bin/bash"]
        with tempfile.TemporaryDirectory() as directory, self.assertRaisesRegex(ValueError, "Missing runtime commands"):
            self.prepare(Path(directory))


if __name__ == "__main__":
    unittest.main()
