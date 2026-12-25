"""Host checks for device fixtures, page ownership and download controls."""
import importlib.util
import io
import json
from pathlib import Path
import threading
import unittest
from unittest.mock import Mock, patch
import urllib.request
from urllib.parse import parse_qs, urlsplit

ROOT = Path(__file__).resolve().parents[2]


def load_script(relative):
    path = ROOT / relative
    spec = importlib.util.spec_from_file_location(path.stem.replace('-', '_'), path)
    module = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(module)
    return module


class DeviceFixtureTests(unittest.TestCase):
    def test_video_telemetry_follows_the_current_variant_or_repeated_popup(self):
        module = load_script('validation/regressions/video-regression.py')
        with patch.object(module.ux, 'adb', return_value='37'), patch.object(module.ux, 'ADB', []):
            video = module.Regression('emulator-test', 'square')

        def read(url, timeout):
            case = parse_qs(urlsplit(url).query)['case'][0]
            return io.BytesIO(json.dumps([{'case': case, 'receivedAt': 1}]).encode())

        with patch.object(module.urllib.request, 'urlopen', read):
            video.case += '-320-200'
            self.assertEqual(video.case, video.events()[0]['case'])
            video.popup_case = video.case + '-repeat-1'
            self.assertEqual(video.popup_case, video.events()[0]['case'])

    def test_previous_page_cannot_supply_the_reloaded_blocking_result(self):
        module = load_script('validation/regressions/block-element-regression.py')
        regression = module.Regression.__new__(module.Regression)
        regression.base, regression.case = 'http://127.0.0.1/', 'test'
        reports = {}

        def case(url):
            return parse_qs(urlsplit(url).query)['case'][0]

        def read(url, timeout):
            return io.BytesIO(json.dumps(reports.get(case(url), [])).encode())

        with patch.object(module.time, 'time_ns', return_value=1), \
                patch.object(module.ux, 'launch') as launch, patch.object(urllib.request, 'urlopen', read):
            regression.page()
            previous = case(launch.call_args.args[0])
            regression.page()
            current = case(launch.call_args.args[0])
            self.assertNotEqual(previous, current)
            reports[previous] = [{'inlineHidden': 2, 'receivedAt': 10**11}]
            self.assertIsNone(regression.latest())
            reports[current] = [{'inlineHidden': 0}]
            self.assertEqual(regression.latest()['inlineHidden'], 0)

    def test_pushed_document_is_indexed_under_its_exact_device_name(self):
        ux = load_script('validation/tools/emulator-ux.py')
        with patch.object(ux, 'adb') as adb:
            ux.push_download_document(Path('test.html'), 'unique.html')
        push, touch, scan = adb.call_args_list
        self.assertEqual(push.args, ('push', 'test.html', '/sdcard/Download/unique.html'))
        self.assertEqual(touch.args, ('shell', 'touch', push.args[-1]))
        self.assertEqual(scan.args[-3:], ('android.intent.action.MEDIA_SCANNER_SCAN_FILE',
                                          '-d', 'file://' + push.args[-1]))


class CapabilityDownloadFixtureTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.fixture = load_script('validation/fixtures/qa-server.py')
        cls.regression = load_script('validation/regressions/capabilities-regression.py')

    def test_fixture_propagates_the_page_query_to_the_download(self):
        html = (ROOT / 'validation/fixtures/capabilities-fixture.html').read_text(encoding='utf-8')
        self.assertIn('<a id="download" href="/download-resume.bin">', html)
        self.assertIn("document.getElementById('download').search = location.search;", html)

    def test_content_disposition_and_telemetry_share_the_suffixed_filename(self):
        from http.server import ThreadingHTTPServer

        query = 'visit=B27-current-123'
        expected = 'pure-resume-test-B27-current-123.bin'
        self.fixture.EVENTS['download-requests'].clear()
        server = ThreadingHTTPServer(('127.0.0.1', 0), self.fixture.Handler)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        try:
            base = 'http://127.0.0.1:%d/' % server.server_port
            request = urllib.request.Request(base + 'download-resume.bin?' + query,
                                             headers={'Range': 'bytes=0-0'})
            with opener.open(request, timeout=5) as response:
                self.assertEqual(response.status, 206)
                self.assertEqual(response.headers.get_filename(), expected)
                self.assertEqual(response.read(), b'\0')
            events = json.load(opener.open(base + '__state?case=download-requests', timeout=5))
            current = [event for event in events if event.get('query') == query]
            self.assertEqual(len(current), 1)
            self.assertEqual(current[0]['filename'], expected)
            self.assertEqual(current[0]['path'], '/download-resume.bin')
        finally:
            server.shutdown()
            server.server_close()
            thread.join(timeout=5)
            self.fixture.EVENTS['download-requests'].clear()

    def test_pause_and_resume_controls_use_only_the_current_run_filename(self):
        current_query = 'visit=987654321'
        current_name = 'pure-resume-test-987654321.bin'
        events = [
            {'path': '/download-resume.bin', 'query': 'visit=old', 'filename': 'pure-resume-test.bin',
             'receivedAt': 101},
            {'path': '/download-resume.bin', 'query': 'visit=older-suffix',
             'filename': 'pure-resume-test-older-suffix.bin', 'receivedAt': 102},
            {'path': '/download-resume.bin', 'query': current_query, 'filename': current_name,
             'start': 0, 'receivedAt': 103},
            {'path': '/download-resume.bin', 'query': current_query, 'filename': current_name,
             'start': 65536, 'receivedAt': 104},
        ]
        regression = self.regression.Regression.__new__(self.regression.Regression)
        regression.base = 'http://fixture.invalid/'
        regression.url = 'http://127.0.0.1:8875/capabilities-fixture.html?' + current_query
        response = io.BytesIO(json.dumps(events).encode('utf-8'))
        with patch.object(self.regression.urllib.request, 'urlopen', return_value=response), \
                patch.object(self.regression.ux, 'download_row_action',
                             side_effect=lambda action, filename: action + ':' + filename) as row_action:
            controls = regression.download_controls(100)
        self.assertEqual(controls, ('pause:' + current_name, 'resume:' + current_name))
        self.assertEqual([call.args for call in row_action.call_args_list],
                         [('pause', current_name), ('resume', current_name)])

    def test_controls_wait_for_the_current_response_instead_of_using_an_old_name(self):
        current_name = 'pure-resume-test-current.bin'
        regression = self.regression.Regression.__new__(self.regression.Regression)
        requests = Mock(side_effect=[[], [{'filename': current_name}]])
        with patch.object(regression, 'download_requests', requests), \
                patch.object(self.regression.time, 'sleep'), \
                patch.object(self.regression.ux, 'download_row_action',
                             side_effect=lambda action, filename: action + ':' + filename):
            controls = regression.download_controls(100)
        self.assertEqual(controls, ('pause:' + current_name, 'resume:' + current_name))
        self.assertEqual(requests.call_count, 2)


if __name__ == '__main__':
    unittest.main()
