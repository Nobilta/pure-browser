#!/usr/bin/env python3
"""Lightweight in-memory WebDAV fixture (PROPFIND Depth 0/1, MKCOL, PUT, GET, DELETE, Basic auth).

Stores all payloads in RAM only (never writes backup contents to disk). Namespace prefixes can be
switched between 'd', 'D' and 'default' to verify namespace-independent clients.
"""
import base64
import email.utils
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import posixpath
import threading
import time
from urllib.parse import quote, unquote, urlsplit
from xml.sax.saxutils import escape

DAV_NS = "DAV:"


class InMemoryWebDavServer:
    def __init__(self, username="davuser", password="davpass123", prefix_style="d", port=0, collection_redirect=None):
        self.username = username
        self.password = password
        self.prefix_style = prefix_style
        self.files = {}
        self.mtimes = {}
        self.created_at = time.time()
        self.collections = {"/"}
        self.get_counts = {}
        self.propfind_paths = []
        self.put_paths = []
        self.delete_conditions = {}
        self.weak_etags = False
        self.lock = threading.RLock()
        outer = self

        class Handler(BaseHTTPRequestHandler):
            def log_message(self, fmt, *args):
                pass

            def _reply(self, code, body=b"", headers=()):
                self.send_response(code)
                for k, v in headers:
                    self.send_header(k, v)
                if code != 204:
                    self.send_header("Content-Length", str(len(body)))
                self.end_headers()
                if body and self.command != "HEAD":
                    self.wfile.write(body)

            def _authed(self):
                expected = "Basic " + base64.b64encode(f"{outer.username}:{outer.password}".encode()).decode()
                if self.headers.get("Authorization") != expected:
                    self._reply(401, b"", [("WWW-Authenticate", 'Basic realm="fixture-dav"')])
                    return False
                return True

            def _path(self):
                raw = urlsplit(self.path).path
                decoded = unquote(raw)
                if ".." in decoded.split("/") or "\x00" in decoded:
                    self._reply(400)
                    return None
                norm = posixpath.normpath("/" + decoded.lstrip("/"))
                if collection_redirect:
                    alias, target = collection_redirect
                    if norm == alias or norm.startswith(alias + "/"):
                        location = quote(target + norm[len(alias):], safe="/")
                        if decoded.endswith("/"):
                            location += "/"
                        self._reply(307, headers=[("Location", location)])
                        return None
                return norm

            def _body(self):
                try:
                    if self.headers.get("Transfer-Encoding", "").lower() == "chunked":
                        chunks = bytearray()
                        while True:
                            size = int(self.rfile.readline().split(b";", 1)[0], 16)
                            if size < 0:
                                raise ValueError()
                            if size == 0:
                                while self.rfile.readline() not in (b"\r\n", b""):
                                    pass
                                return bytes(chunks)
                            chunks.extend(self.rfile.read(size))
                            if self.rfile.read(2) != b"\r\n":
                                raise ValueError()
                    length = int(self.headers.get("Content-Length") or 0)
                    if length < 0:
                        raise ValueError()
                    return self.rfile.read(length)
                except (ValueError, OverflowError):
                    self._reply(400)
                    return None

            def do_PROPFIND(self):
                if not self._authed():
                    return
                if self._body() is None:
                    return
                path = self._path()
                if path is None:
                    return
                depth = self.headers.get("Depth", "1")
                with outer.lock:
                    outer.propfind_paths.append((path, depth))
                    is_col = path in outer.collections
                    exists = is_col or path in outer.files
                    if not exists:
                        self._reply(404)
                        return
                    items = [path]
                    if depth != "0" and is_col:
                        children = {item for item in outer.collections | outer.files.keys()
                                    if item != path and posixpath.dirname(item) == path}
                        items.extend(sorted(children))
                    xml = outer._multistatus(items)
                body = xml.encode("utf-8")
                self._reply(207, body, [("Content-Type", "application/xml; charset=utf-8"), ("DAV", "1, 2")])

            def do_MKCOL(self):
                if not self._authed():
                    return
                path = self._path()
                if path is None:
                    return
                with outer.lock:
                    if path in outer.collections or path in outer.files:
                        self._reply(405)
                        return
                    parent = posixpath.dirname(path.rstrip("/")) or "/"
                    if parent not in outer.collections:
                        self._reply(409)
                        return
                    outer.collections.add(path)
                self._reply(201)

            def _preconditions_met(self, path):
                # Check the current revision while holding the same lock as the mutation.
                exists = path in outer.files or path in outer.collections
                etag = outer._etag(path) if path in outer.files else None
                match = self.headers.get("If-Match")
                if match is not None:
                    matches = exists if match == "*" else (etag is not None and not etag.startswith("W/") and
                        etag in [tag.strip() for tag in match.split(",")])
                    if not matches:
                        return False
                elif path in outer.mtimes and (since := self.headers.get("If-Unmodified-Since")):
                    try:
                        limit = email.utils.parsedate_to_datetime(since).timestamp()
                    except (TypeError, ValueError, OverflowError):
                        pass
                    else:
                        if int(outer.mtimes[path]) > limit:
                            return False
                none = self.headers.get("If-None-Match")
                if none is not None:
                    if none == "*":
                        return not exists
                    return etag is None or etag.removeprefix("W/") not in [tag.strip().removeprefix("W/") for tag in none.split(",")]
                return True

            def do_PUT(self):
                if not self._authed():
                    return
                path = self._path()
                if path is None:
                    return
                data = self._body()
                if data is None:
                    return
                with outer.lock:
                    parent = posixpath.dirname(path.rstrip("/")) or "/"
                    if parent not in outer.collections:
                        self._reply(409)
                        return
                    if not self._preconditions_met(path):
                        self._reply(412)
                        return
                    if path in outer.collections:
                        self._reply(405)
                        return
                    created = path not in outer.files
                    outer.files[path] = data
                    outer.mtimes[path] = time.time()
                    outer.put_paths.append(path)
                    etag = outer._etag(path)
                self._reply(201 if created else 204, headers=[("ETag", etag)])

            def do_GET(self):
                if not self._authed():
                    return
                path = self._path()
                if path is None:
                    return
                with outer.lock:
                    outer.get_counts[path] = outer.get_counts.get(path, 0) + 1
                    data = outer.files.get(path)
                    etag = outer._etag(path) if data is not None else None
                    modified = outer.mtimes.get(path, outer.created_at)
                if data is None:
                    self._reply(404)
                    return
                self._reply(200, data, [
                    ("Content-Type", "application/octet-stream"),
                    ("ETag", etag),
                    ("Last-Modified", email.utils.formatdate(modified, usegmt=True)),
                ])

            def do_DELETE(self):
                if not self._authed():
                    return
                path = self._path()
                if path is None:
                    return
                if path == "/":
                    self._reply(403)
                    return
                with outer.lock:
                    outer.delete_conditions[path] = (self.headers.get("If-Match"), self.headers.get("If-Unmodified-Since"))
                    found = path in outer.files or path in outer.collections
                    # A missing resource already fails the unconditional DELETE (RFC 9110 §13.2.1).
                    if found and not self._preconditions_met(path):
                        self._reply(412)
                        return
                    if found:
                        outer.remove(path)
                self._reply(204 if found else 404)

        self.httpd = ThreadingHTTPServer(("127.0.0.1", port), Handler)
        self.httpd.daemon_threads = True
        self.port = self.httpd.server_address[1]
        self.thread = None

    def _wrap(self, tag, content=""):
        if self.prefix_style == "default":
            return f"<{tag}>{content}</{tag}>"
        return f"<{self.prefix_style}:{tag}>{content}</{self.prefix_style}:{tag}>"

    def _etag(self, path):
        digest = hashlib.sha256(self.files[path]).hexdigest()[:16]
        return ('W/' if self.weak_etags else '') + f'"{digest}"'

    def _multistatus(self, items):
        ms_open = '<multistatus xmlns="DAV:">' if self.prefix_style == "default" else f'<{self.prefix_style}:multistatus xmlns:{self.prefix_style}="DAV:">'
        ms_close = "</multistatus>" if self.prefix_style == "default" else f"</{self.prefix_style}:multistatus>"
        out = [ms_open]
        for p in items:
            href = quote(p, safe="/")
            is_col = p in self.collections
            if is_col:
                rt = self._wrap("collection")
            else:
                rt = ""
            size = 0 if is_col else len(self.files[p])
            name = escape(p.rstrip("/").split("/")[-1] or "dav")
            resourcetype = self._wrap("resourcetype", rt)
            length = self._wrap("getcontentlength", str(size))
            etag = "" if is_col else self._wrap("getetag", escape(self._etag(p)))
            display = self._wrap("displayname", name)
            lm = self._wrap("getlastmodified", email.utils.formatdate(self.mtimes.get(p, self.created_at), usegmt=True))
            prop = self._wrap("prop", resourcetype + length + etag + lm + display)
            status = self._wrap("status", "HTTP/1.1 200 OK")
            propstat = self._wrap("propstat", prop + status)
            out.append(self._wrap("response", self._wrap("href", href) + propstat))
        out.append(ms_close)
        return "".join(out)

    def add_file(self, path, data: bytes):
        path = posixpath.normpath("/" + path.lstrip("/"))
        parent = posixpath.dirname(path.rstrip("/")) or "/"
        with self.lock:
            parts = [s for s in parent.split("/") if s]
            cur = ""
            self.collections.add("/")
            for seg in parts:
                cur += "/" + seg
                self.collections.add(cur)
            self.files[path] = data
            self.mtimes[path] = time.time()

    def remove(self, path):
        with self.lock:
            if path in self.collections:
                prefix = path + "/"
                self.collections.difference_update({p for p in self.collections if p.startswith(prefix)})
                self.collections.discard(path)
                for child in list(self.files):
                    if child.startswith(prefix):
                        del self.files[child]
                        self.mtimes.pop(child, None)
            self.files.pop(path, None)
            self.mtimes.pop(path, None)

    def snapshot(self):
        with self.lock:
            return self.files.copy()

    def set_namespace_style(self, style):
        assert style in ("d", "D", "default")
        with self.lock:
            self.prefix_style = style

    def __enter__(self):
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()
        return self

    def __exit__(self, exc_type, exc, tb):
        self.httpd.shutdown()
        self.httpd.server_close()
        if self.thread:
            self.thread.join(timeout=5)


if __name__ == "__main__":
    import time
    server = InMemoryWebDavServer()
    with server:
        print(f"WebDAV fixture listening on 127.0.0.1:{server.port} user={server.username}", flush=True)
        try:
            while True:
                time.sleep(3600)
        except KeyboardInterrupt:
            pass
