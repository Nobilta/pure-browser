"""Host-only checks for video boost waits and playback sample assertions."""
from contextlib import redirect_stderr
import importlib.util
import io
import json
from pathlib import Path
import tempfile
import unittest
from unittest.mock import Mock, call, patch


SCRIPT = Path(__file__).resolve().parents[1] / 'regressions/video-boost-regression.py'
spec = importlib.util.spec_from_file_location('video_boost', SCRIPT)
boost = importlib.util.module_from_spec(spec)
spec.loader.exec_module(boost)


class FakeClock:
    def __init__(self):
        self.now = 0.0
        self.sleeps = []

    def monotonic(self):
        return self.now

    def sleep(self, delay):
        self.sleeps.append(delay)
        self.now += delay


class WaitEvidenceTests(unittest.TestCase):
    def setUp(self):
        self.clock = FakeClock()
        self.enterContext(patch.object(boost, 'time', self.clock))

    def test_timeout_includes_case_flags_condition_and_recent_telemetry(self):
        older = {'capturedAt': 1000, 'currentTime': 1.0, 'event': 'ratechange'}
        latest = {'capturedAt': 1300, 'currentTime': 1.2, 'event': 'tick'}
        polls = []

        def read_events():
            polls.append(self.clock.now)
            return [older, latest]

        with self.assertRaises(AssertionError) as raised:
            boost.wait_for_telemetry(
                read_events, lambda state: state['event'] == 'playing',
                'playing after 2x', 'boost-timeout', True, False, timeout=.5)

        evidence = json.loads(str(raised.exception))
        self.assertEqual(evidence['case'], 'boost-timeout')
        self.assertIs(evidence['slow'], True)
        self.assertIs(evidence['held'], False)
        self.assertEqual(evidence['waitingFor'], 'playing after 2x')
        self.assertEqual(evidence['latestTelemetry'], latest)
        self.assertEqual(evidence['recentTelemetry'], [older, latest])
        self.assertEqual(len(polls), 3)
        self.assertEqual(self.clock.sleeps, [.2, .2, .2])

    def test_telemetry_timeout_is_bounded_and_keeps_error_evidence(self):
        def read_events():
            raise TimeoutError('socket timed out')

        with self.assertRaises(AssertionError) as raised:
            boost.wait_for_telemetry(
                read_events, lambda state: True, 'any telemetry',
                'boost-no-telemetry', False, True, timeout=.3)

        evidence = json.loads(str(raised.exception))
        self.assertEqual(evidence['case'], 'boost-no-telemetry')
        self.assertIs(evidence['slow'], False)
        self.assertIs(evidence['held'], True)
        self.assertEqual(evidence['waitingFor'], 'any telemetry')
        self.assertIsNone(evidence['latestTelemetry'])
        self.assertEqual(evidence['recentTelemetry'], [])
        self.assertIn('socket timed out', evidence['telemetryError'])
        self.assertEqual(self.clock.now, .4)


class CleanupTests(unittest.TestCase):
    def test_fullscreen_must_exit_even_after_successful_playback(self):
        wait = Mock(side_effect=AssertionError('still fullscreen'))
        with patch.object(boost.ux, 'adb') as adb:
            with self.assertRaisesRegex(AssertionError, 'still fullscreen'):
                boost.finish_case(None, True, wait)
            adb.assert_called_once_with('shell', 'input', 'keyevent', '4')

    def test_failure_to_stop_gesture_preserves_primary_error_and_attempts_exit(self):
        gesture = Mock()
        gesture.poll.return_value = None
        gesture.terminate.side_effect = OSError('termination failed')
        wait = Mock()
        with patch.object(boost.ux, 'adb') as adb, redirect_stderr(io.StringIO()) as errors:
            with self.assertRaisesRegex(AssertionError, 'playback failed'):
                try:
                    raise AssertionError('playback failed')
                finally:
                    boost.finish_case(gesture, True, wait)
            adb.assert_called_once_with('shell', 'input', 'keyevent', '4')
            wait.assert_called_once()
            self.assertIn('termination failed', errors.getvalue())

    def test_rotation_failure_still_restores_remaining_settings_and_only_owned_reverse(self):
        for existing in (False, True):
            with self.subTest(existing=existing), tempfile.TemporaryDirectory() as output:
                def device(*args):
                    if args[:2] == ('reverse', '--list'):
                        return 'host tcp:8875 tcp:8875' if existing else ''
                    if args[:3] == ('shell', 'settings', 'get'):
                        return 'null' if args[-1] == 'user_rotation' else '1'
                    if args[:3] == ('shell', 'settings', 'put'):
                        raise RuntimeError('rotation failed')
                    return ''

                with patch.object(boost.ux, 'adb', side_effect=device) as adb, patch.object(boost, 'run_case'):
                    with self.assertRaisesRegex(AssertionError, 'rotation failed'):
                        boost.main(['--serial', 'emulator-5554', '--output', output])
                adb.assert_any_call('shell', 'settings', 'delete', 'system', 'user_rotation')
                self.assertEqual(call('reverse', '--remove', 'tcp:8875') in adb.call_args_list, not existing)
                self.assertEqual(call('reverse', '--no-rebind', 'tcp:8875', 'tcp:8875') in adb.call_args_list,
                                 not existing)


class BoostSampleTests(unittest.TestCase):
    @staticmethod
    def sample(captured_at, current_time):
        return {'capturedAt': captured_at, 'currentTime': current_time}

    def classify(self, samples, prepared):
        return boost.classify_boost_samples(samples, prepared)

    def assert_progress(self, row):
        return boost.assert_boost_progress(row)

    def test_sufficient_buffer_uses_the_existing_95_percent_threshold(self):
        state = {'duration': 30, 'buffered': [[0, 28.5]]}
        self.assertFalse(boost.sufficiently_buffered(state))
        state['buffered'] = [[0, 28.6]]
        self.assertTrue(boost.sufficiently_buffered(state))

    def test_advancing_prepared_samples_pass_the_progress_assertion(self):
        row = self.classify([self.sample(1000, 2), self.sample(2300, 4.5)], True)
        self.assertEqual(row, {
            'sampleStatus': 'advanced', 'boostSamples': 2,
            'advance': 2.5, 'elapsed': 1.3,
        })
        self.assertIsNone(self.assert_progress(row))

    def test_prepared_samples_without_advance_are_stalled_and_fail(self):
        for final_time in (2, 1):
            with self.subTest(final_time=final_time):
                row = self.classify([self.sample(1000, 2), self.sample(2300, final_time)], True)
                self.assertEqual(row['sampleStatus'], 'stalled')
                with self.assertRaisesRegex(AssertionError, 'did not advance'):
                    self.assert_progress(row)

    def test_underprepared_samples_are_recorded_without_a_buffered_progress_claim(self):
        for final_time in (2, 4.5):
            with self.subTest(final_time=final_time):
                row = self.classify([self.sample(1000, 2), self.sample(2300, final_time)], False)
                self.assertEqual(row['sampleStatus'], 'underprepared')
                self.assertEqual(row['advance'], final_time - 2)
                self.assertIsNone(self.assert_progress(row))

    def test_underprepared_playback_must_not_move_backwards(self):
        row = self.classify([self.sample(1000, 2), self.sample(2300, 1)], False)
        with self.assertRaisesRegex(AssertionError, 'backwards'):
            self.assert_progress(row)

    def test_missing_or_incomparable_samples_never_pass(self):
        cases = [
            [],
            [self.sample(1000, 2)],
            [self.sample(1000, 2), self.sample(1000, 2)],
            [self.sample(2000, 2), self.sample(1000, 2)],
            [self.sample(1000, 2), self.sample(2300, float('nan'))],
            [self.sample(1000, 2), self.sample(float('inf'), 3)],
        ]
        for prepared in (False, True):
            for samples in cases:
                with self.subTest(samples=samples, prepared=prepared):
                    row = self.classify(samples, prepared)
                    self.assertEqual(row['sampleStatus'], 'unsampled')
                    with self.assertRaisesRegex(AssertionError, 'No comparable 2x telemetry'):
                        self.assert_progress(row)


if __name__ == '__main__':
    unittest.main()
