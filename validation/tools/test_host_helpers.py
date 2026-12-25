"""Shared helpers preserve SDK selection, Unicode input and evidence file identity."""
import base64
import importlib.util
from http.server import BaseHTTPRequestHandler
from http.client import HTTPSConnection
from pathlib import Path
import socket
import ssl
import sys
import tempfile
import threading
import unittest
import xml.etree.ElementTree as ET
from unittest.mock import Mock, call, patch

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / 'scripts'))
import androidhost
from fixture_server import fixture_server, reverse_fixture_port


class FixtureServerTest(unittest.TestCase):
    def test_existing_device_mapping_is_preserved(self):
        adb = Mock(return_value="UsbFfs tcp:8877 tcp:8877")
        with reverse_fixture_port(adb, 8877):
            pass
        adb.assert_called_once_with("reverse", "--list")

    def test_new_device_mapping_is_removed_after_failure(self):
        adb = Mock(return_value="")
        with self.assertRaisesRegex(RuntimeError, "device failed"):
            with reverse_fixture_port(adb, 8877):
                raise RuntimeError("device failed")
        self.assertEqual(adb.call_args_list, [call("reverse", "--list"),
                         call("reverse", "--no-rebind", "tcp:8877", "tcp:8877"),
                         call("reverse", "--remove", "tcp:8877")])

    def test_unfinished_tls_handshake_does_not_block_requests_or_shutdown(self):
        class Handler(BaseHTTPRequestHandler):
            def log_message(self, *args):
                pass

        with fixture_server(0, Handler, tls=True) as server:
            accepting = threading.Event()
            get_request = server.get_request

            def accept():
                accepting.set()
                return get_request()

            server.get_request = accept
            idle = socket.create_connection(server.server_address, timeout=3)
            stopped = threading.Event()

            def shutdown():
                server.shutdown()
                stopped.set()

            closer = threading.Thread(target=shutdown)
            try:
                self.assertTrue(accepting.wait(3), 'Server did not accept the idle connection')
                client = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
                client.check_hostname = False
                client.verify_mode = ssl.CERT_NONE
                connection = HTTPSConnection(*server.server_address, timeout=3, context=client)
                try:
                    connection.request('GET', '/')
                    with connection.getresponse() as response:
                        self.assertEqual(response.status, 501)
                        response.read()
                finally:
                    connection.close()
                closer.start()
                self.assertTrue(stopped.wait(3), 'Unfinished handshake blocked shutdown')
            finally:
                idle.close()
                if closer.ident is not None:
                    closer.join(3)

    def test_temporary_certificate_supports_tls_and_port_closes_on_failure(self):
        class Handler(BaseHTTPRequestHandler):
            def do_GET(self):
                self.send_response(204)
                self.end_headers()

            def log_message(self, *args):
                pass

        with self.assertRaisesRegex(RuntimeError, 'end regression'):
            with fixture_server(0, Handler, tls=True) as server:
                address = server.server_address
                client = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
                client.check_hostname = False
                client.verify_mode = ssl.CERT_NONE
                connection = HTTPSConnection(*address, timeout=3, context=client)
                try:
                    connection.request('GET', '/')
                    with connection.getresponse() as response:
                        self.assertEqual(response.status, 204)
                        response.read()
                finally:
                    connection.close()
                raise RuntimeError('end regression')
        with self.assertRaises(OSError):
            socket.create_connection(address, timeout=3)


class AndroidHostTest(unittest.TestCase):
    def test_configured_sdk_handles_spaces_numeric_versions_and_windows_tools(self):
        with tempfile.TemporaryDirectory() as folder:
            root = Path(folder)
            sdk = root / 'Android SDK'
            for version in ('9.0.0', '10.0.0'):
                tool = sdk / 'build-tools' / version / 'apksigner.bat'
                tool.parent.mkdir(parents=True)
                tool.touch()
                tool.chmod(0o755)
            for version in ('9.0', '10.0', 'latest'):
                tool = sdk / 'cmdline-tools' / version / 'bin/sdkmanager.bat'
                tool.parent.mkdir(parents=True)
                tool.touch()
                tool.chmod(0o755)
            (root / 'local.properties').write_text('sdk.dir=' + str(sdk).replace('\\', r'\\').replace(' ', r'\ '), encoding='utf-8')
            with patch.object(androidhost, 'ROOT', root), patch.dict('os.environ', {}, clear=True):
                self.assertEqual(sdk, androidhost.sdk_root())
                self.assertEqual(sdk / 'build-tools/10.0.0/apksigner.bat', androidhost.find_tool('apksigner'))
                self.assertEqual(sdk / 'cmdline-tools/latest/bin/sdkmanager.bat', androidhost.find_tool('sdkmanager'))
        self.assertEqual('C:\\Android SDK', androidhost.unescape_property(r'C\:\\Android SDK'))

    def test_path_tools_work_without_an_sdk_but_sdk_only_operations_report_failure(self):
        with tempfile.TemporaryDirectory() as folder, patch.object(androidhost, 'ROOT', Path(folder)), \
                patch.dict('os.environ', {}, clear=True), patch.object(androidhost.shutil, 'which', return_value='/tools/adb'):
            self.assertEqual(Path('/tools/adb'), androidhost.find_tool('adb'))
            with self.assertRaises(SystemExit):
                androidhost.sdk_root()


class UiHelperTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        spec = importlib.util.spec_from_file_location('ux_helpers', ROOT / 'validation/tools/emulator-ux.py')
        cls.ux = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(cls.ux)

    def test_omnibar_click_label_and_stock_dump_identify_the_same_button(self):
        ux = self.ux
        for strings in ux._translations:
            for probe in (True, False):
                with self.subTest(language=strings['ui_edit_address'], probe=probe):
                    root = ET.fromstring('''<hierarchy>
                      <node class="android.webkit.WebView" bounds="[0,200][1000,1200]">
                        <node clickable="true" content-desc="Page title" bounds="[20,300][900,405]"/>
                      </node>
                      <node class="android.view.View" clickable="true" bounds="[120,30][880,150]">
                        <node content-desc="Page title" bounds="[120,30][880,150]"/>
                      </node>
                      <node clickable="true" bounds="[880,30][1000,150]">
                        <node bounds="[910,60][970,120]"/>
                      </node>
                    </hierarchy>''')
                    if probe:
                        root[1].set('click-label', strings['ui_edit_address'])
                    else:
                        root[2][0].set('content-desc', strings['cd_reload'])
                    self.assertIs(ux.match(root, '编辑网址'), root[1])
                    with patch.object(ux, 'nodes', return_value=(root, '')), patch.object(ux, 'tap_node') as tap:
                        ux.tap_resource('ui_edit_address', timeout=.01)
                        tap.assert_called_once_with(root[1])
                    root.remove(root[1])
                    self.assertIsNone(ux.match(root, 'Edit address'))

    def test_snapshot_preserves_dotted_names_and_supplied_hierarchy(self):
        root, raw, png = object(), '<hierarchy/>', b'PNG fixture'
        with tempfile.TemporaryDirectory() as folder, patch.object(self.ux, 'nodes') as nodes, \
                patch.object(self.ux.subprocess, 'check_output', return_value=png):
            prefix = Path(folder) / 'focus-2.0'
            self.assertEqual((root, png), self.ux.snapshot(prefix, state=(root, raw)))
            self.assertEqual(raw, (Path(folder) / 'focus-2.0.xml').read_text(encoding='utf-8'))
            self.assertEqual(png, (Path(folder) / 'focus-2.0.png').read_bytes())
            nodes.assert_not_called()

    def test_text_entry_passes_unicode_and_shell_metacharacters_as_encoded_data(self):
        text = "中文 ' $() `code`\n下一行"
        with patch.object(self.ux, 'adb', return_value='Text entered') as adb:
            self.assertEqual('Text entered', self.ux.set_text(text))
        self.assertEqual(text, base64.b64decode(adb.call_args.args[-1]).decode())
        self.assertEqual('setText', adb.call_args.args[-2])


if __name__ == '__main__':
    unittest.main()
