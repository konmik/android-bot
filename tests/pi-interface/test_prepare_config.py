import importlib.util
from pathlib import Path
import tempfile
import unittest


spec = importlib.util.spec_from_file_location("prepare_config", Path(__file__).resolve().parents[2] / "features/pi-interface/app-bundles-the-deepseek-development-key-without-committing-it/prepare_config.py")
config = importlib.util.module_from_spec(spec)
spec.loader.exec_module(config)


class KeyTests(unittest.TestCase):
    def parse(self, text):
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory) / ".env"
            path.write_text(text, encoding="utf-8")
            return config.read_key(path)

    def test_reads_only_requested_key(self):
        self.assertEqual(self.parse("OTHER=wrong\nDEEPSEEK_API_DEV_KEY=correct # local"), "correct")

    def test_quoted_key(self):
        self.assertEqual(self.parse('export DEEPSEEK_API_DEV_KEY="abc#123" # local'), "abc#123")

    def test_missing_or_empty_key_fails_without_printing_other_values(self):
        for text in ("OTHER=private", "DEEPSEEK_API_DEV_KEY=", 'DEEPSEEK_API_DEV_KEY="unterminated'):
            with self.subTest(text=text), self.assertRaises(ValueError):
                self.parse(text)


if __name__ == "__main__":
    unittest.main()
