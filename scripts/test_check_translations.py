# SPDX-License-Identifier: GPL-3.0-or-later

from __future__ import annotations

import contextlib
import importlib.util
import io
from pathlib import Path
import sys
import tempfile
import unittest
import xml.etree.ElementTree as ET

CHECKER = Path(__file__).resolve().parent / "check-translations.py"
SPEC = importlib.util.spec_from_file_location("check_translations", CHECKER)
check_translations = importlib.util.module_from_spec(SPEC)
sys.modules[SPEC.name] = check_translations
SPEC.loader.exec_module(check_translations)


def string(text, **attrs):
    node = ET.fromstring(f"<string{' ' + ' '.join(f'{k}={v!r}' for k, v in attrs.items()) if attrs else ''}></string>")
    node.text = text
    return node


class ArgumentsTest(unittest.TestCase):
    def test_plain_and_escaped_text(self):
        self.assertEqual(check_translations.arguments(string("Hello")), [])
        self.assertEqual(check_translations.arguments(string("100\\% done")), [])
        self.assertEqual(check_translations.arguments(string("line\\nbreak")), [])

    def test_numbered_arguments_are_sorted(self):
        self.assertEqual(
            check_translations.arguments(string("%2$d items in %1$s")),
            [(1, "s"), (2, "d")],
        )
        self.assertEqual(check_translations.arguments(string("%1$s")), [(1, "s")])

    def test_unnumbered_single_argument_is_allowed(self):
        self.assertEqual(check_translations.arguments(string("Count: %d")), [(1, "d")])

    def test_unnumbered_multiple_arguments_are_rejected(self):
        with self.assertRaisesRegex(ValueError, "number each argument"):
            check_translations.arguments(string("%d and %s"))

    def test_empty_text_is_rejected(self):
        for text in ("", "   ", "\\n\\t"):
            with self.assertRaisesRegex(ValueError, "empty text"):
                check_translations.arguments(string(text))

    def test_percent_handling(self):
        self.assertEqual(check_translations.arguments(string("100%% ready %1$d")), [(1, "d")])
        self.assertEqual(check_translations.arguments(string("100% ready")), [])

    def test_formatted_false_skips_format_checks(self):
        self.assertEqual(
            check_translations.arguments(string("100% text", formatted="false")), []
        )
        self.assertEqual(
            check_translations.arguments(string("%d of %d", formatted="false")), []
        )


class PluralTest(unittest.TestCase):
    def node(self, forms):
        body = "".join(
            f'<item quantity="{q}">{text}</item>' for q, text in forms
        )
        return ET.fromstring(f"<plurals>{body}</plurals>")

    def test_valid_plurals(self):
        forms = check_translations.plural_arguments(
            self.node([("one", "%1$d item"), ("other", "%1$d items")])
        )
        self.assertEqual(forms["one"], [(1, "d")])
        self.assertEqual(forms["other"], [(1, "d")])

    def test_missing_other_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "missing plural quantity: other"):
            check_translations.plural_arguments(self.node([("one", "%1$d")]))

    def test_invalid_quantity_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "invalid plural quantity"):
            check_translations.plural_arguments(self.node([("other", "x"), ("lots", "y")]))

    def test_duplicate_quantity_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "duplicate plural quantity"):
            check_translations.plural_arguments(self.node([("other", "x"), ("other", "y")]))

    def test_unnumbered_plural_arguments_are_rechecked(self):
        with self.assertRaisesRegex(ValueError, "one: unsupported format"):
            check_translations.plural_arguments(
                self.node([("one", "100%"), ("other", "%d files")])
            )


class ResourceTreeTest(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.res = Path(tmp.name) / "res"
        (self.res / "values").mkdir(parents=True)

    def write(self, folder, xml):
        path = self.res / folder
        path.mkdir(parents=True, exist_ok=True)
        (path / "strings.xml").write_text(xml, encoding="utf-8")

    def run_check(self, missing=None, required=()):
        out = io.StringIO()
        with contextlib.redirect_stdout(out):
            check_translations.check(self.res, missing, list(required))
        return out.getvalue()

    def test_complete_translation_passes(self):
        self.write(
            "values",
            '<resources><string name="ok">Hello %1$s</string>'
            '<string name="no" translatable="false">Keep</string></resources>',
        )
        self.write(
            "values-de",
            '<resources><string name="ok">Hallo %1$s</string></resources>',
        )
        out = self.run_check()
        self.assertIn("values-de: 1/1 resources present", out)

    def test_missing_resources_are_only_errors_when_required(self):
        self.write("values", '<resources><string name="a">A</string><string name="b">B</string></resources>')
        self.write("values-de", '<resources><string name="a">A-de</string></resources>')
        out = self.run_check(missing="values-de")
        self.assertIn("strings.xml: b", out)
        with self.assertRaisesRegex(ValueError, "missing resources"):
            self.run_check(required=("values-de",))

    def test_wrong_argument_type_is_reported(self):
        self.write("values", '<resources><string name="s">%1$d</string></resources>')
        self.write("values-de", '<resources><string name="s">%1$s</string></resources>')
        with self.assertRaisesRegex(ValueError, r"expected \[\[\(1, 'd'\)\]\], got \[\[\(1, 's'\)\]\]"):
            self.run_check()

    def test_extra_translation_is_reported(self):
        self.write("values", '<resources><string name="a">A</string></resources>')
        self.write("values-de", '<resources><string name="extra">X</string></resources>')
        with self.assertRaisesRegex(ValueError, "no default resource"):
            self.run_check()

    def test_translatable_false_target_is_reported(self):
        self.write("values", '<resources><string name="a" translatable="false">A</string></resources>')
        self.write("values-de", '<resources><string name="a">A-de</string></resources>')
        with self.assertRaisesRegex(ValueError, 'marked translatable="false"'):
            self.run_check()

    def test_duplicate_names_report_both_files(self):
        self.write(
            "values",
            '<resources><string name="a">A</string></resources>',
        )
        (self.res / "values" / "more.xml").write_text(
            '<resources><string name="a">B</string></resources>', encoding="utf-8"
        )
        with self.assertRaisesRegex(ValueError, "duplicate a"):
            self.run_check()

    def test_unnamed_resource_is_reported(self):
        self.write("values", "<resources><string>A</string></resources>")
        with self.assertRaisesRegex(ValueError, "unnamed string"):
            self.run_check()

    def test_plural_forms_accept_any_declared_argument(self):
        self.write(
            "values",
            '<resources><plurals name="p">'
            '<item quantity="one">%1$d of %2$s</item>'
            '<item quantity="other">%1$d items of %2$s</item></plurals></resources>',
        )
        self.write(
            "values-de",
            '<resources><plurals name="p">'
            '<item quantity="one">%1$d Teil</item>'
            '<item quantity="other">%1$d Teile von %2$s</item></plurals></resources>',
        )
        self.assertIn("values-de: 1/1 resources present", self.run_check())

    def test_plural_form_with_extra_argument_is_reported(self):
        self.write(
            "values",
            '<resources><plurals name="p">'
            '<item quantity="one">%1$d item</item>'
            '<item quantity="other">%1$d items</item></plurals></resources>',
        )
        self.write(
            "values-de",
            '<resources><plurals name="p">'
            '<item quantity="one">%1$d und %2$s</item>'
            '<item quantity="other">%1$d Teile</item></plurals></resources>',
        )
        with self.assertRaisesRegex(ValueError, "unsupported arguments"):
            self.run_check()

    def test_invalid_language_directory_is_reported(self):
        self.write("values", '<resources><string name="a">A</string></resources>')
        with self.assertRaisesRegex(ValueError, "language resource directory"):
            self.run_check(missing="spanish")

    def test_empty_defaults_are_reported(self):
        self.write("values", "<resources></resources>")
        with self.assertRaisesRegex(ValueError, "no default strings"):
            self.run_check()

    def test_malformed_xml_is_reported(self):
        self.write("values", "<resources><string name='a'>A</resources>")
        with self.assertRaisesRegex(ValueError, "strings.xml"):
            self.run_check()

    def test_cli_reports_success_and_failure(self):
        self.write("values", '<resources><string name="a">A</string></resources>')
        self.write("values-es", '<resources><string name="a">A</string></resources>')
        import subprocess

        ok = subprocess.run(
            [sys.executable, str(CHECKER), "--res", str(self.res)],
            capture_output=True,
            text=True,
        )
        self.assertEqual(ok.returncode, 0, ok.stderr)
        self.assertIn("values-es: 1/1 resources present", ok.stdout)

        self.write("values-fr", '<resources><string name="wrong">W</string></resources>')
        bad = subprocess.run(
            [sys.executable, str(CHECKER), "--res", str(self.res)],
            capture_output=True,
            text=True,
        )
        self.assertNotEqual(bad.returncode, 0)
        self.assertIn("no default resource", bad.stderr)


if __name__ == "__main__":
    unittest.main()
