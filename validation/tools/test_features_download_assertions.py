"""Offline checks for isolated GM storage counts and download request ownership."""
import importlib.util
from pathlib import Path
import sys
import unittest
from unittest.mock import Mock, patch

VALIDATION = Path(__file__).resolve().parents[1]


def load(relative):
    spec = importlib.util.spec_from_file_location(Path(relative).stem.replace('-', '_') + '_assertion_tests',
                                                  VALIDATION / relative)
    module = importlib.util.module_from_spec(spec)
    with patch.object(sys, 'path', [str(VALIDATION), *sys.path]):
        spec.loader.exec_module(module)
    return module


class FeatureStorageAssertionTests(unittest.TestCase):
    def setUp(self):
        self.module = load('regressions/features-regression.py')
        self.url = 'http://127.0.0.1:8875/feature-fixture.html?case=isolated&visit=current'

    def test_one_normal_navigation_has_an_exact_increment_of_one(self):
        events = [
            {'url': self.url, 'ready': 'complete'},
            {'url': self.url, 'storageCount': 7},
            {'url': self.url, 'storageCount': 8},
            # Non-storage telemetry from a background document is not a storage visit.
            {'url': 'http://127.0.0.1:8875/other', 'ready': 'complete'},
        ]
        latest = self.module.check_isolated_normal_visit(events, self.url, 7)
        self.assertEqual(latest['storageCount'], 8)

    def test_background_storage_reports_are_rejected_even_when_the_delta_is_one(self):
        events = [{'url': self.url, 'storageCount': 8},
                  {'url': self.url + '&background=1', 'storageCount': 9}]
        with self.assertRaisesRegex(AssertionError, 'Background pages polluted'):
            self.module.check_isolated_normal_visit(events, self.url, 7)

    def test_an_earlier_excess_cannot_be_hidden_by_a_later_plus_one_report(self):
        events = [{'url': self.url, 'storageCount': 9},
                  {'url': self.url, 'storageCount': 8}]
        with self.assertRaisesRegex(AssertionError, 'more than once before settling'):
            self.module.check_isolated_normal_visit(events, self.url, 7)

    def test_zero_or_multiple_normal_increments_do_not_pass(self):
        for observed in (7, 9, 12):
            with self.subTest(observed=observed), self.assertRaises(AssertionError) as error:
                self.module.check_isolated_normal_visit(
                    [{'url': self.url, 'storageCount': observed}], self.url, 7)
            if observed == 7:
                details = error.exception.args[0]
                self.assertEqual(details, {'baseline': 7, 'observed': 7, 'expected': 8})
            else:
                self.assertIn('more than once before settling', str(error.exception))


class DownloadRequestAssertionTests(unittest.TestCase):
    def test_request_snapshot_matches_the_complete_source_case_not_a_filename_prefix(self):
        module = load('regressions/download-management-regression.py')
        current = 'manage-current-manage-current-A.bin-slow-a'
        events = [
            {'query': 'case=pure-resume-test.bin', 'start': 0},
            {'query': 'case=' + current, 'start': 0},
            {'query': 'case=' + current, 'start': 65536, 'ifRange': '"etag"'},
            {'query': 'case=' + current + '-old', 'start': 0},
            {'query': 'case=manage-current-manage-current-A.bin-slow-b', 'start': 0},
        ]
        rows = module.requests_for_case(events, current)
        self.assertEqual([row['start'] for row in rows], [0, 65536])
        self.assertEqual(rows[1]['ifRange'], '"etag"')

    def test_cancel_requires_observed_transfer_and_a_truly_quiet_followup(self):
        module = load('regressions/download-management-regression.py')
        module.check_cancelled_requests([{'start': 0}], [{'start': 0}], 'current.bin')
        with self.assertRaisesRegex(AssertionError, 'No transfer requests observed'):
            module.check_cancelled_requests([], [], 'current.bin')
        with self.assertRaisesRegex(AssertionError, 'another request'):
            module.check_cancelled_requests([{'start': 0}], [{'start': 0}, {'start': 65536}],
                                            'current.bin')

    def test_published_names_come_from_the_real_default_download_directory(self):
        module = load('regressions/download-management-regression.py')
        adb = Mock(return_value='old.bin\ncurrent.bin\n')
        self.assertEqual(module.published_download_names(adb), {'old.bin', 'current.bin'})
        adb.assert_called_once_with('shell', 'ls', '-1', '/sdcard/Download/')


if __name__ == '__main__':
    unittest.main()
