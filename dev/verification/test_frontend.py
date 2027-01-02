import subprocess
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

from .frontend import probe


class FrontendTest(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.directory = Path(temp.name)

    @patch("dev.verification.frontend.subprocess.run")
    def test_cuobj_checks_source_without_emitting_a_binary(self, run):
        run.return_value = subprocess.CompletedProcess([], 0, "", "")
        probe("slangc", self.directory, "cuobj", False)
        self.assertEqual(run.call_args.args[0], [
            "slangc", "valid.slang", "-entry", "main", "-target", "cuobj", "-no-codegen", "-o", "file.cubin",
        ])
        (self.directory / "file.cubin").touch()
        with self.assertRaisesRegex(ValueError, "unexpected output"):
            probe("slangc", self.directory, "cuobj", False)

    @patch("dev.verification.frontend.subprocess.run")
    def test_failure_must_identify_the_bad_source(self, run):
        for code, diagnostic in ((255, "error[E52009]: cannot emit reflection JSON"),
                                 (255, "error[E30015]: unrelated"),
                                 (-11, "error[E30015]: invalid.slang:4: missingFunction")):
            run.return_value = subprocess.CompletedProcess([], code, "", diagnostic)
            with self.assertRaisesRegex(ValueError, "expected undefined identifier"):
                probe("slangc", self.directory, "cuobj", True)
