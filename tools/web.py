"""Small cached HTTP client. Every response is kept in tools/cache, so a rerun is quick
and the operators' sites are asked as little as possible. Delete the folder to refresh."""
import hashlib
import json
import threading
import time
import urllib.request
from concurrent.futures import ThreadPoolExecutor
from pathlib import Path

CACHE = Path(__file__).parent / "cache"
WORKERS = 4
_stats = threading.Lock()
requests_made = 0


def fetch(url, data=None, headers=None, timeout=60, tries=3, accept=None):
    """Return the response body as bytes. `data` makes it a POST. `accept` may refuse a reply."""
    global requests_made
    key = hashlib.sha256(url.encode() + b"\0" + (data or b"")).hexdigest()[:32]
    path = CACHE / key
    if path.exists():
        return path.read_bytes()
    for attempt in range(tries):
        try:
            req = urllib.request.Request(url, data, {"User-Agent": "Mozilla/5.0", **(headers or {})})
            with urllib.request.urlopen(req, timeout=timeout) as r:
                body = r.read()
            if accept and not accept(body):
                raise OSError("incomplete reply")
            break
        except OSError:
            if attempt == tries - 1:
                raise
            time.sleep(2 * (attempt + 1))
    CACHE.mkdir(parents=True, exist_ok=True)
    tmp = path.with_suffix(f".{threading.get_ident()}.tmp")
    tmp.write_bytes(body)
    tmp.replace(path)
    with _stats:
        requests_made += 1
    return body


def fetch_json(url, payload=None):
    if payload is None:
        return json.loads(fetch(url))
    return json.loads(fetch(url, json.dumps(payload).encode(), {"Content-Type": "application/json"}))


def parallel(fn, items):
    """Run fn over items a few at a time, keeping order. Errors are raised."""
    with ThreadPoolExecutor(WORKERS) as pool:
        return list(pool.map(fn, items))
