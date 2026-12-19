"""Exercise the Build workflow's actual cache-input step (stdlib only)."""

import os
from pathlib import Path
import subprocess
import tempfile
import textwrap
import unittest

ROOT = Path(__file__).resolve().parents[1]
# Read the literal run block so the regression test covers the real caller.
# This step has no Actions expressions that would require runner expansion.
WORKFLOW = (ROOT / ".github/workflows/build.yml").read_text()
BLOCK = WORKFLOW.split("      id: robolectric-sdk\n      run: |\n", 1)[1].split(
    "\n\n", 1
)[0]
STEP = {"run": textwrap.dedent(BLOCK)}


class RobolectricCacheKeyTest(unittest.TestCase):
    def key(self, source="", properties=None, helper=None):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            tests = root / "mobile/src/test"
            tests.mkdir(parents=True)
            (tests / "Example.kt").write_text(source)
            if helper is not None:
                (tests / "Constants.kt").write_text(helper)
            if properties is not None:
                resources = tests / "resources"
                resources.mkdir()
                (resources / "robolectric.properties").write_text(properties)
            # Run the production invocation, not a second implementation of it.
            (root / "scripts").symlink_to(ROOT / "scripts", target_is_directory=True)
            output = root / "output"
            subprocess.run(
                ["bash", "-eo", "pipefail", "-c", STEP["run"]],
                cwd=root,
                env={**os.environ, "GITHUB_OUTPUT": str(output)},
                check=True,
            )
            value = output.read_text().strip()
            self.assertRegex(value, r"^hash=[0-9a-f]{16}$")
            return value

    def test_sdk_configuration_changes_invalidate_cache(self):
        for annotation in (
            "@Config(sdk = [SDK])",
            "@Config(sdk = intArrayOf(SDK))",
            "@Config(sdk = {28, SDK})",
            "@Config(sdk = SDK)",
            "@Config(sdk = [\n  28,\n  SDK\n])",
            "@Config(minSdk = SDK, maxSdk = 35)",
            "@org.robolectric.annotation.Config(sdk = SDK)",
        ):
            with self.subTest(annotation=annotation):
                self.assertNotEqual(
                    self.key(annotation.replace("SDK", "29")),
                    self.key(annotation.replace("SDK", "33")),
                )

    def test_sdk_constant_changes_invalidate_cache(self):
        # The annotation text is identical; only the shared constant differs.
        for annotation, constant in (
            ("@Config(sdk = [TEST_SDK])", "const val TEST_SDK = {}"),
            ("@Config(sdk = [TEST_SDK])", "private const val TEST_SDK: Int = {}"),
            ("@Config(sdk = {TEST_SDK})", "static final int TEST_SDK = {};"),
        ):
            with self.subTest(constant=constant):
                self.assertNotEqual(
                    self.key(annotation, helper=constant.format(29)),
                    self.key(annotation, helper=constant.format(33)),
                )

    def test_properties_changes_invalidate_cache(self):
        self.assertNotEqual(
            self.key(properties="sdk=29"), self.key(properties="sdk=33")
        )

    def test_test_body_edits_do_not_invalidate_cache(self):
        annotation = "@Config(sdk = intArrayOf(28, 33))\n"
        self.assertEqual(
            self.key(annotation + "fun test() { assertEquals(1, value) }"),
            self.key(annotation + "fun test() { assertEquals(2, value) }"),
        )

    def test_empty_configuration_is_stable(self):
        self.assertEqual(self.key(), self.key("fun test() {}"))


if __name__ == "__main__":
    unittest.main()
