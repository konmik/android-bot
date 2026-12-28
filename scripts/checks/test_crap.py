from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parent))
import check_crap


def report_xml(methods_xml, *, package='com/zoffl/android/bot/app', cls='com/zoffl/android/bot/app/Sample', source='Sample.kt'):
    return (
        '<?xml version="1.0" encoding="UTF-8"?>'
        '<report name="androidApp">'
        f'<package name="{package}">'
        f'<class name="{cls}" sourcefilename="{source}">'
        f'{methods_xml}'
        '</class>'
        '</package>'
        '</report>'
    )


def method_xml(name, desc, line, *, complexity, line_counts=None, branch_counts=None, instruction_counts=None):
    counters = []
    if instruction_counts is not None:
        counters.append(f'<counter type="INSTRUCTION" missed="{instruction_counts[0]}" covered="{instruction_counts[1]}"/>')
    if branch_counts is not None:
        counters.append(f'<counter type="BRANCH" missed="{branch_counts[0]}" covered="{branch_counts[1]}"/>')
    if line_counts is not None:
        counters.append(f'<counter type="LINE" missed="{line_counts[0]}" covered="{line_counts[1]}"/>')
    counters.append(f'<counter type="COMPLEXITY" missed="{complexity[0]}" covered="{complexity[1]}"/>')
    counters.append('<counter type="METHOD" missed="0" covered="1"/>')
    return f'<method name="{name}" desc="{desc}" line="{line}">{"".join(counters)}</method>'


class CheckCrapTest(unittest.TestCase):
    def write_report(self, directory, content):
        path = Path(directory) / 'coverage.xml'
        path.write_text(content, encoding='utf-8')
        return path

    def test_crap_score_matches_standard_formula(self):
        self.assertAlmostEqual(6.0, check_crap.crap_score(6, 1.0))
        self.assertAlmostEqual(6.0, check_crap.crap_score(2, 0.0))
        self.assertAlmostEqual(12.0, check_crap.crap_score(3, 0.0))
        self.assertAlmostEqual(6.0, check_crap.crap_score(4, 0.5))
        self.assertAlmostEqual(8.125, check_crap.crap_score(5, 0.5))

    def test_kotlin_and_compose_limits_are_enforced_separately(self):
        methods = ''.join([
            method_xml('kotlinAtLimit', '()V', 10, complexity=(0, 6), line_counts=(0, 6), branch_counts=(0, 10)),
            method_xml(
                'composeAtLimit',
                '(Landroidx/compose/runtime/Composer;I)V',
                20,
                complexity=(0, 8),
                line_counts=(0, 8),
                branch_counts=(0, 14),
            ),
        ])
        with tempfile.TemporaryDirectory() as directory:
            report = self.write_report(directory, report_xml(methods))
            code, stdout, stderr = check_crap.run(report, kotlin_max=6.0, compose_max=8.0)
            self.assertEqual(0, code, stderr)
            self.assertIn('2 methods checked', stdout)

    def test_kotlin_fails_above_six_while_compose_allows_up_to_eight(self):
        methods = ''.join([
            method_xml('kotlinSeven', '()V', 10, complexity=(0, 7), line_counts=(0, 7), branch_counts=(0, 12)),
            method_xml(
                'composeSeven',
                '(Landroidx/compose/runtime/Composer;I)V',
                20,
                complexity=(0, 7),
                line_counts=(0, 7),
                branch_counts=(0, 12),
            ),
            method_xml(
                'composeNine',
                '(Landroidx/compose/runtime/Composer;I)V',
                30,
                complexity=(0, 9),
                line_counts=(0, 9),
                branch_counts=(0, 16),
            ),
        ])
        with tempfile.TemporaryDirectory() as directory:
            report = self.write_report(directory, report_xml(methods))
            code, _, stderr = check_crap.run(report, kotlin_max=6.0, compose_max=8.0)
            self.assertEqual(1, code)
            self.assertIn('Sample.kotlinSeven [kotlin] CRAP 7.00 > 6', stderr)
            self.assertIn('Sample.composeNine [compose] CRAP 9.00 > 8', stderr)
            self.assertNotIn('composeSeven', stderr)

    def test_untested_branches_on_covered_lines_raise_crap(self):
        methods = method_xml('branchy', '(ZZ)Z', 15, complexity=(2, 3), line_counts=(0, 1), branch_counts=(4, 4))
        with tempfile.TemporaryDirectory() as directory:
            report = self.write_report(directory, report_xml(methods))
            code, _, stderr = check_crap.run(report, kotlin_max=6.0, compose_max=8.0)
            self.assertEqual(1, code)
            self.assertIn('CRAP 8.12 > 6', stderr)
            self.assertIn('coverage=50.0%', stderr)

    def test_uncovered_lines_with_covered_branches_raise_crap(self):
        methods = method_xml('partialLines', '(Z)V', 18, complexity=(1, 4), line_counts=(5, 5), branch_counts=(0, 8))
        with tempfile.TemporaryDirectory() as directory:
            report = self.write_report(directory, report_xml(methods))
            code, _, stderr = check_crap.run(report, kotlin_max=6.0, compose_max=8.0)
            self.assertEqual(1, code)
            self.assertIn('CRAP 8.12 > 6', stderr)

    def test_instruction_coverage_is_used_when_line_and_branch_counters_are_absent(self):
        methods = method_xml('synthetic', '()V', 5, complexity=(3, 0), instruction_counts=(10, 0))
        with tempfile.TemporaryDirectory() as directory:
            report = self.write_report(directory, report_xml(methods))
            code, _, stderr = check_crap.run(report, kotlin_max=6.0, compose_max=8.0)
            self.assertEqual(1, code)
            self.assertIn('CRAP 12.00 > 6', stderr)

    def test_missing_or_empty_report_fails(self):
        with tempfile.TemporaryDirectory() as directory:
            missing = Path(directory) / 'missing.xml'
            code, _, stderr = check_crap.run(missing)
            self.assertEqual(1, code)
            self.assertIn('not found', stderr)

            empty = self.write_report(directory, report_xml(''))
            code, _, stderr = check_crap.run(empty)
            self.assertEqual(1, code)
            self.assertIn('no methods', stderr)


if __name__ == '__main__':
    unittest.main()
