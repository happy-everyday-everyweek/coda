"""Tests for local-diff Checkstyle filtering used by PR lint."""

import pathlib
import subprocess
import sys
import unittest
import xml.etree.ElementTree as ET

sys.path.insert(0, str(pathlib.Path(__file__).parent))

from filter_checkstyle_diff import filter_checkstyle_report, parse_unified_diff


class FilterCheckstyleDiffTest(unittest.TestCase):
    def test_added_modified_deleted_and_renamed_lines(self):
        diff = """\
 diff --git a/app/src/main/Old.kt b/app/src/main/New.kt
 similarity index 80%
 rename from app/src/main/Old.kt
 rename to app/src/main/New.kt
 --- a/app/src/main/Old.kt
 +++ b/app/src/main/New.kt
 @@ -8,3 +8,5 @@
  unchanged
 -old line
 +new line
 +another new line
  trailing context
 diff --git a/app/src/main/Deleted.kt b/app/src/main/Deleted.kt
 deleted file mode 100644
 --- a/app/src/main/Deleted.kt
 +++ /dev/null
 @@ -1,2 +0,0 @@
 -gone
 -also gone
 """.replace("\n ", "\n")
        report = """\
<?xml version="1.0"?>
 <checkstyle version="8.0">
   <file name="app/src/main/New.kt">
     <error line="8" column="1" message="old" source="x"/>
     <error line="9" column="1" message="new" source="x"/>
     <error line="10" column="1" message="another" source="x"/>
     <error line="11" column="1" message="context" source="x"/>
   </file>
   <file name="app/src/main/Deleted.kt">
     <error line="1" column="1" message="deleted" source="x"/>
   </file>
 </checkstyle>
 """
        rendered, malformed = filter_checkstyle_report(report, diff)
        self.assertFalse(malformed)
        root = ET.fromstring(rendered)
        errors = root.findall("file/error")
        self.assertEqual([error.attrib["line"] for error in errors], ["9", "10"])
        self.assertEqual(root.find("file").attrib["name"], "app/src/main/New.kt")
        self.assertEqual(len(root.findall("file")), 1)

    def test_absolute_report_path_matches_relative_diff(self):
        diff = """\
 diff --git a/app/src/Foo.kt b/app/src/Foo.kt
 --- a/app/src/Foo.kt
 +++ b/app/src/Foo.kt
 @@ -20,0 +21,2 @@
 +one
 +two
 """.replace("\n ", "\n")
        report = """<checkstyle version="8.0"><file name="/home/runner/work/coda/coda/app/src/Foo.kt">
 <error line="20" column="1" message="old"/><error line="21" column="1" message="one"/>
 <error line="22" column="1" message="two"/></file></checkstyle>"""
        rendered, malformed = filter_checkstyle_report(report, diff)
        self.assertFalse(malformed)
        root = ET.fromstring(rendered)
        self.assertEqual([e.attrib["line"] for e in root.findall("file/error")], ["21", "22"])

    def test_huge_diff_and_zero_findings_are_safe(self):
        lines = ["diff --git a/app/src/Huge.kt b/app/src/Huge.kt", "--- a/app/src/Huge.kt", "+++ b/app/src/Huge.kt"]
        for start in range(1, 67001, 2):
            lines.extend([f"@@ -{start},0 +{start},2 @@", "+added", "+added again"])
        diff = "\n".join(lines) + "\n"
        self.assertEqual(parse_unified_diff(diff)["app/src/Huge.kt"], set(range(1, 67001)))
        report = '<checkstyle version="8.0"><file name="app/src/Other.kt"><error line="1"/></file></checkstyle>'
        rendered, malformed = filter_checkstyle_report(report, diff)
        self.assertFalse(malformed)
        self.assertEqual(ET.fromstring(rendered).findall("file"), [])

    def test_malformed_xml_becomes_valid_empty_report(self):
        rendered, malformed = filter_checkstyle_report("<checkstyle><file>", "")
        self.assertTrue(malformed)
        root = ET.fromstring(rendered)
        self.assertEqual(root.tag, "checkstyle")
        self.assertEqual(root.findall("file"), [])

    def test_cli_writes_filtered_report(self):
        root = pathlib.Path(__file__).parent.parent
        with self.subTest("cli"):
            import tempfile

            with tempfile.TemporaryDirectory() as directory:
                directory = pathlib.Path(directory)
                diff = directory / "change.diff"
                report = directory / "report.xml"
                output = directory / "filtered.xml"
                diff.write_text("--- a/A.kt\n+++ b/A.kt\n@@ -1,0 +2,1 @@\n+x\n", encoding="utf-8")
                report.write_text(
                    '<checkstyle version="8.0"><file name="A.kt"><error line="2"/></file></checkstyle>',
                    encoding="utf-8",
                )
                result = subprocess.run(
                    [
                        sys.executable,
                        str(root / "tools/filter_checkstyle_diff.py"),
                        "--diff",
                        str(diff),
                        "--input",
                        str(report),
                        "--output",
                        str(output),
                    ],
                    check=False,
                    capture_output=True,
                    text=True,
                )
                self.assertEqual(result.returncode, 0, result.stderr)
                self.assertEqual(len(ET.parse(output).findall("file/error")), 1)


if __name__ == "__main__":
    unittest.main()
