# 对注入后的固定布局运行真实写入器，只检查生成的 AArch64 指令，不执行 Android 代码。
import struct
import subprocess
import tempfile
import unittest
from pathlib import Path

SCRIPTS = Path(__file__).resolve().parents[1] / "kernel/zcode/apps/zcode-cli/packages/cli/scripts"
CAVE = 0x216AC5C
GETAUXVAL_PLT = 0x2A7D970


class SeaAndroidBionicFixTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.binary = Path(tmp.name) / "sea"
        # 稀疏 fixture 只写脚本定位所需的 ELF 头、回调和 PLT 桩。
        with self.binary.open("wb") as f:
            f.write(b"\x7fELF\x02\x01")
            f.seek(18)
            f.write(struct.pack("<H4xQ", 0xB7, 0x1695000))
            f.seek(0x1813888)
            f.write(struct.pack("<II", 0xD503245F, 0xAA0003E8))
            f.seek(GETAUXVAL_PLT + 4)
            f.write(struct.pack("<II", 0xF944DA11, 0x9126C210))

    def apply_fix(self, check=True):
        return subprocess.run(
            ["node", "--input-type=module", "-e",
             "import { applyAndroidBionicFix } from \"./sea-android-bionic-fix.mjs\";"
             "await applyAndroidBionicFix({binaryPath: process.argv[1]});", str(self.binary)],
            cwd=SCRIPTS, capture_output=True, text=True, check=check,
        )

    def cave(self):
        with self.binary.open("rb") as f:
            f.seek(CAVE)
            return struct.unpack("<19I", f.read(76))

    def test_getauxval_supplies_address_and_count(self):
        self.apply_fix()
        words = self.cave()
        for index, tag in ((4, 3), (7, 5)):  # AT_PHDR, AT_PHNUM (not AT_PHENT=4)
            self.assertEqual(words[index], 0x52800000 | (tag << 5), f"mov w0, #{tag}")
            pc = CAVE + (index + 1) * 4
            self.assertEqual(words[index + 1], 0x94000000 | ((GETAUXVAL_PLT - pc) >> 2))
        self.assertEqual(words[6], 0xAA0003F4)  # mov x20, x0
        self.assertEqual(words[9], 0x2A0003EC)  # mov w12, w0
        self.assertEqual(words[13], 0xF9000A74)  # str x20, [x19, #16] (dlpi_phdr)
        self.assertEqual(words[14], 0x7900326C)  # strh w12, [x19, #24] (dlpi_phnum)

    def test_only_exact_legacy_patch_is_upgraded(self):
        self.apply_fix()
        expected = self.cave()
        with self.binary.open("r+b") as f:
            f.seek(CAVE + 7 * 4)
            f.write(struct.pack("<I", 0x52800080))  # 旧版 mov w0, #4
        self.apply_fix()
        self.assertEqual(self.cave()[7], 0x528000A0)  # mov w0, #5
        self.assertEqual(self.cave(), expected)
        self.assertIn("跳过", self.apply_fix().stdout)
        with self.binary.open("r+b") as f:
            f.seek(CAVE + 7 * 4)
            f.write(struct.pack("<II", 0x52800080, 0))  # 旧参数，但 bl 已损坏
        before = self.cave()
        result = self.apply_fix(check=False)
        self.assertNotEqual(result.returncode, 0)
        self.assertIn("代码洞", result.stderr)
        self.assertEqual(self.cave(), before)
