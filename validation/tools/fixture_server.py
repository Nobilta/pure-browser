"""Loopback HTTP servers and one-run self-signed certificates for device fixtures."""
from contextlib import contextmanager
from http.server import ThreadingHTTPServer
from pathlib import Path
import ssl
import subprocess
import tempfile
import threading


@contextmanager
def reverse_fixture_port(adb, port):
    endpoint = f"tcp:{port}"
    for line in adb("reverse", "--list").splitlines():
        if line.split()[-2:] == [endpoint, endpoint]:
            yield
            return
    adb("reverse", "--no-rebind", endpoint, endpoint)
    try:
        yield
    finally:
        adb("reverse", "--remove", endpoint)


@contextmanager
def localhost_certificate():
    with tempfile.TemporaryDirectory(prefix="pure-browser-tls-") as directory:
        cert, key = Path(directory) / "cert.pem", Path(directory) / "key.pem"
        subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                        "-keyout", str(key), "-out", str(cert), "-days", "1", "-subj", "/CN=localhost"],
                       check=True, capture_output=True)
        yield cert, key


@contextmanager
def localhost_ca_certificate():
    """A throwaway CA plus a leaf valid for 127.0.0.1 and localhost.

    Debug builds trust user-installed CAs through `debug-overrides`; the password P1
    regression installs this CA into the emulator's user store for one run and removes
    it afterwards, so certificate chain and hostname validation still run normally.
    """
    with tempfile.TemporaryDirectory(prefix="pure-browser-ca-") as directory:
        root = Path(directory)
        ca_key, ca_cert = root / "ca.key", root / "ca.crt"
        key, csr, cert = root / "server.key", root / "server.csr", root / "server.crt"
        ext = root / "server.ext"

        def openssl(*arguments):
            subprocess.run(["openssl", *arguments], check=True, capture_output=True)

        openssl("req", "-x509", "-newkey", "rsa:2048", "-nodes", "-keyout", str(ca_key),
                "-out", str(ca_cert), "-days", "2",
                "-subj", "/CN=Pure Browser Local Test CA/O=Pure Browser Validation",
                "-addext", "basicConstraints=critical,CA:TRUE",
                "-addext", "keyUsage=critical,keyCertSign,cRLSign")
        openssl("req", "-newkey", "rsa:2048", "-nodes", "-keyout", str(key),
                "-out", str(csr), "-subj", "/CN=127.0.0.1")
        ext.write_text(
            "subjectAltName=IP:127.0.0.1,DNS:localhost\n"
            "basicConstraints=CA:FALSE\n"
            "keyUsage=digitalSignature,keyEncipherment\n"
            "extendedKeyUsage=serverAuth\n", encoding="utf-8")
        openssl("x509", "-req", "-in", str(csr), "-CA", str(ca_cert), "-CAkey", str(ca_key),
                "-CAcreateserial", "-out", str(cert), "-days", "2", "-extfile", str(ext))
        yield ca_cert, cert, key


@contextmanager
def fixture_server(port, handler, *, tls=False):
    with ThreadingHTTPServer(("127.0.0.1", port), handler) as server:
        if tls:
            context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
            with localhost_certificate() as (cert, key):
                context.load_cert_chain(cert, key)
            # Perform handshakes in request threads so an idle client cannot block
            # the accept loop or shutdown during a failed device regression.
            server.socket = context.wrap_socket(server.socket, server_side=True, do_handshake_on_connect=False)
        thread = threading.Thread(target=server.serve_forever, daemon=True)
        thread.start()
        try:
            yield server
        finally:
            server.shutdown()
            thread.join()
