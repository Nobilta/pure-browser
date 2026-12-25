"""Read/write the app backup envelope for migration fixtures (requires cryptography)."""
import base64
import hashlib
import json
import os
from cryptography.hazmat.primitives.ciphers.aead import AESGCM
FORMAT = 'pure-browser-encrypted-backup'
PASSWORD = 'migration-test-password'

def decode(payload):
    assert payload['format'] == FORMAT and type(payload['version']) is int and payload['version'] == 1
    salt = base64.b64decode(payload['salt'], validate=True)
    iv = base64.b64decode(payload['iv'], validate=True)
    assert len(salt) == 16 and len(iv) == 12
    key = hashlib.pbkdf2_hmac('sha256', PASSWORD.encode(), salt, 600_000, 32)
    return json.loads(AESGCM(key).decrypt(iv, base64.b64decode(payload['data'], validate=True), (FORMAT+'-1').encode()))

def encode(payload):
    salt, iv = os.urandom(16), os.urandom(12)
    key = hashlib.pbkdf2_hmac('sha256', PASSWORD.encode(), salt, 600_000, 32)
    data = AESGCM(key).encrypt(iv, json.dumps(payload, ensure_ascii=False).encode(), (FORMAT+'-1').encode())
    return dict(format=FORMAT, version=1, salt=base64.b64encode(salt).decode(), iv=base64.b64encode(iv).decode(), data=base64.b64encode(data).decode())
