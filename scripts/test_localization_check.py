"""Offline checks for plural quantity escaping and argument parity."""
import contextlib
import importlib.util
import io
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[1]
SCRIPT = ROOT / 'validation' / 'check-localization.py'
FOLDERS = ('values', 'values-zh', 'values-b+zh+Hant')


def load_module():
    spec = importlib.util.spec_from_file_location('check_localization', SCRIPT)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


def write_resources(res, en_items, zh_items):
    for folder in FOLDERS:
        folder_path = res / folder
        folder_path.mkdir(parents=True)
        items = en_items if folder == 'values' else zh_items
        body = '\n'.join(items)
        (folder_path / 'strings.xml').write_text(f'<resources>\n{body}\n</resources>\n', encoding='utf-8')


def plural(name, forms):
    rows = '\n'.join(f'    <item quantity="{quantity}">{text}</item>' for quantity, text in forms)
    return f'  <plurals name="{name}">\n{rows}\n  </plurals>'


class LocalizationCheckTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.module = load_module()

    def run_check(self, res):
        with contextlib.redirect_stdout(io.StringIO()):
            self.module.check(res)

    def test_duplicate_plural_and_non_default_english_form(self):
        valid = plural('pages', [('other', 'pages')])
        localized = plural('pages', [('other', '页')])
        for rows, message in [([valid, valid], 'Duplicate plurals'),
                              ([plural('pages', [('one', '一页'), ('other', 'pages')])], 'Chinese in English')]:
            with self.subTest(message=message), tempfile.TemporaryDirectory() as directory:
                write_resources(Path(directory), rows, [localized])
                with self.assertRaisesRegex(AssertionError, message):
                    self.run_check(Path(directory))

    def test_real_resources_pass_via_cli_and_function(self):
        proc = subprocess.run([sys.executable, str(SCRIPT)], cwd=ROOT, capture_output=True, text=True, timeout=30)
        self.assertEqual(proc.returncode, 0, proc.stderr)
        self.assertIn('PASS:', proc.stdout)
        with contextlib.redirect_stdout(io.StringIO()):
            self.module.check()

    def test_bare_percent_fails_in_one_and_other_quantities(self):
        for folder, bad_quantity in (('values', 'one'), ('values', 'other'), ('values-zh', 'other')):
            with self.subTest(quantity=bad_quantity, folder=folder):
                with tempfile.TemporaryDirectory() as tmp:
                    en_forms = [('one', '%1$d item'), ('other', '%1$d items')]
                    zh_forms = [('other', '%1$d 个项目')]
                    if folder == 'values':
                        en_forms = [(q, '100% %1$d' if q == bad_quantity else t) for q, t in en_forms]
                    else:
                        zh_forms = [('other', '100% %1$d')]
                    write_resources(Path(tmp), [plural('count_items', en_forms)], [plural('count_items', zh_forms)])
                    with self.assertRaisesRegex(AssertionError, rf'Unescaped percent.*\({bad_quantity}\)'):
                        self.run_check(Path(tmp))

    def test_escaped_percent_and_quantity_category_differences_pass(self):
        with tempfile.TemporaryDirectory() as tmp:
            en_forms = [('one', '%1$d item'), ('other', '%1$d items (100%%)')]
            zh_forms = [('other', '%1$d 个项目（100%%）')]
            write_resources(Path(tmp), [plural('count_items', en_forms)], [plural('count_items', zh_forms)])
            self.run_check(Path(tmp))

    def test_duplicate_plural_quantity_fails(self):
        with tempfile.TemporaryDirectory() as tmp:
            en_forms = [('one', '%1$d item'), ('one', '%1$d item again'), ('other', '%1$d items')]
            zh_forms = [('other', '%1$d 个项目')]
            write_resources(Path(tmp), [plural('count_items', en_forms)], [plural('count_items', zh_forms)])
            with self.assertRaisesRegex(AssertionError, r'Duplicate plural quantity: count_items \(one\)'):
                self.run_check(Path(tmp))

    def test_cross_language_and_cross_quantity_argument_mismatches_fail(self):
        with self.subTest('cross-language'):
            with tempfile.TemporaryDirectory() as tmp:
                en_forms = [('one', '%1$d item'), ('other', '%1$d items')]
                zh_forms = [('other', '多个项目')]
                write_resources(Path(tmp), [plural('count_items', en_forms)], [plural('count_items', zh_forms)])
                with self.assertRaisesRegex(AssertionError, 'Format arguments differ'):
                    self.run_check(Path(tmp))
        with self.subTest('cross-quantity'):
            with tempfile.TemporaryDirectory() as tmp:
                en_forms = [('one', '%1$d item'), ('other', '%1$s items')]
                zh_forms = [('other', '%1$d 个项目')]
                write_resources(Path(tmp), [plural('count_items', en_forms)], [plural('count_items', zh_forms)])
                with self.assertRaisesRegex(AssertionError, 'Plural format differs'):
                    self.run_check(Path(tmp))


if __name__ == '__main__':
    unittest.main()
