#!/usr/bin/env python3
import base64
import sys
import unittest
from pathlib import Path
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "validation" / "fixtures"))
from webdav_server import InMemoryWebDavServer  # noqa: E402


class WebDavFixtureTest(unittest.TestCase):
    def _request(self, server, method, path, body=b"", auth=True, headers=None):
        url = f"http://127.0.0.1:{server.port}{path}"
        req = urllib.request.Request(url, data=body if method in ("PUT", "PROPFIND", "MKCOL") else None, method=method)
        if auth:
            token = base64.b64encode(f"{server.username}:{server.password}".encode()).decode()
            req.add_header("Authorization", "Basic " + token)
        for k, v in (headers or {}).items():
            req.add_header(k, v)
        try:
            with urllib.request.urlopen(req, timeout=5) as resp:
                return resp.status, dict(resp.headers), resp.read()
        except urllib.error.HTTPError as e:
            with e:
                return e.code, dict(e.headers), e.read()

    def test_root_depth_one_contains_only_direct_children(self):
        with InMemoryWebDavServer() as server:
            server.add_file("/bookmarks.xbel", b"root")
            server.add_file("/PureBrowser/snap.pb", b"nested")
            for depth, expected in (("0", ["/"]), ("1", ["/", "/PureBrowser", "/bookmarks.xbel"])):
                with self.subTest(depth=depth):
                    code, _, body = self._request(server, "PROPFIND", "/", headers={"Depth": depth})
                    self.assertEqual(code, 207)
                    self.assertCountEqual([node.text for node in ET.fromstring(body).iter("{DAV:}href")], expected)

    def test_chunked_upload_and_recursive_collection_delete(self):
        with InMemoryWebDavServer() as server:
            server.add_file("//one/sub/old", b"old")
            server.add_file("/one-more/keep", b"keep")
            status, headers, _ = self._request(server, "PUT", "/one/new", iter([b"a", b"bc"]))
            self.assertEqual((status, headers["Content-Length"]), (201, "0"))
            self.assertEqual(self._request(server, "GET", "/%2Fone/new")[2], b"abc")
            self.assertEqual(self._request(server, "DELETE", "/")[0], 403)
            status, headers, _ = self._request(server, "DELETE", "/one/")
            self.assertEqual(status, 204)
            self.assertNotIn("Content-Length", headers)
            self.assertEqual(server.snapshot(), {"/one-more/keep": b"keep"})
            self.assertEqual(server.collections, {"/", "/one-more"})
            self.assertEqual(self._request(server, "DELETE", "/one/new", headers={"If-Match": "*"})[0], 404)

    def test_conditional_writes_and_deletes_use_current_revision(self):
        with InMemoryWebDavServer() as server:
            path = "/bookmarks.xbel"
            create = {"If-None-Match": "*"}
            self.assertEqual(self._request(server, "PUT", path, b"old", headers={"If-Match": "*"})[0], 412)
            status, headers, _ = self._request(server, "PUT", path, b"first", headers=create)
            self.assertEqual(status, 201)
            first = headers["ETag"]
            self.assertEqual(self._request(server, "PUT", path, b"lost update", headers=create)[0], 412)
            self.assertEqual(self._request(server, "GET", path)[1]["ETag"], first)
            self.assertEqual(self._request(server, "PUT", path, b"weak", headers={"If-Match": "W/" + first})[0], 412)

            status, headers, _ = self._request(server, "PUT", path, b"second", headers={"If-Match": first})
            self.assertEqual(status, 204)
            second = headers["ETag"]
            self.assertNotEqual(first, second)
            self.assertEqual(self._request(server, "PUT", path, b"stale", headers={"If-Match": first})[0], 412)
            self.assertEqual(self._request(server, "DELETE", path, headers={"If-Match": first})[0], 412)
            self.assertEqual(server.put_paths, [path, path])
            _, headers, data = self._request(server, "GET", path)
            self.assertEqual((headers["ETag"], data), (second, b"second"))
            _, _, body = self._request(server, "PROPFIND", path, headers={"Depth": "0"})
            self.assertEqual(ET.fromstring(body).findtext(".//{DAV:}getetag"), second)
            self.assertEqual(self._request(server, "DELETE", path, headers={"If-Match": second})[0], 204)
            self.assertEqual(self._request(server, "GET", path)[0], 404)

    def test_weak_tags_and_date_conditions_on_snapshot_deletion(self):
        with InMemoryWebDavServer() as server:
            server.weak_etags = True
            path = "/snapshot.pb"
            server.add_file(path, b"first")
            _, headers, _ = self._request(server, "GET", path)
            self.assertEqual(self._request(server, "DELETE", path, headers={"If-Match": headers["ETag"]})[0], 412)
            server.add_file(path, b"replacement")
            server.mtimes[path] += 60
            since = {"If-Unmodified-Since": headers["Last-Modified"]}
            self.assertEqual(self._request(server, "DELETE", path, headers=since)[0], 412)
            _, headers, body = self._request(server, "GET", path)
            self.assertEqual(body, b"replacement")
            self.assertEqual(self._request(server, "DELETE", path, headers={"If-Unmodified-Since": headers["Last-Modified"]})[0], 204)

    def test_propfind_namespaces_mkcol_put_get_delete_and_auth(self):
        with InMemoryWebDavServer() as server:
            self.assertEqual(self._request(server, "PROPFIND", "/", auth=False)[0], 401)
            self.assertEqual(self._request(server, "MKCOL", "/PureBrowser")[0], 201)
            self.assertEqual(self._request(server, "MKCOL", "/PureBrowser")[0], 405)
            self.assertEqual(self._request(server, "MKCOL", "/missing/child")[0], 409)
            self.assertEqual(self._request(server, "PUT", "/PureBrowser/snap.pb", b"abc")[0], 201)
            server.add_file("/PureBrowser/.lock", b"{}")

            for style in ("d", "D", "default"):
                server.set_namespace_style(style)
                code, _, xml_bytes = self._request(server, "PROPFIND", "/PureBrowser", headers={"Depth": "1"})
                self.assertEqual(code, 207)
                root = ET.fromstring(xml_bytes)
                hrefs = [el.text for el in root.iter("{DAV:}href")]
                self.assertIn("/PureBrowser/snap.pb", hrefs)
                self.assertIn("/PureBrowser/.lock", hrefs)
                code, _, xml_bytes = self._request(server, "PROPFIND", "/bookmarks.xbel", headers={"Depth": "0"})
                self.assertEqual(code, 404)

            self.assertEqual(self._request(server, "GET", "/PureBrowser/snap.pb")[2], b"abc")
            self.assertEqual(self._request(server, "DELETE", "/PureBrowser/snap.pb")[0], 204)
            self.assertEqual(self._request(server, "GET", "/PureBrowser/snap.pb")[0], 404)


if __name__ == "__main__":
    unittest.main()
