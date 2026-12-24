from __future__ import annotations

import json
import os
import sqlite3
import threading
import time
from collections import defaultdict
from collections.abc import Callable
from pathlib import Path
from typing import Any

import httpx

USER_AGENT = "layover-cli/0.1"
HOUR = 3600
DAY = 24 * HOUR


class SourceError(Exception):
    """A data source refused or failed a request."""


class TemporaryError(SourceError):
    """Worth another try after a pause."""


def default_cache_path() -> Path:
    base = Path(os.environ.get("XDG_CACHE_HOME") or Path.home() / ".cache")
    return base / "layover" / "cache.sqlite"


class Cache:
    """Small key/value store with expiry, plus named counters."""

    def __init__(self, path: Path | str):
        if path != ":memory:":
            Path(path).parent.mkdir(parents=True, exist_ok=True)
        self._db = sqlite3.connect(path, check_same_thread=False)
        self._lock = threading.Lock()
        with self._lock, self._db:
            self._db.execute("CREATE TABLE IF NOT EXISTS kv (k TEXT PRIMARY KEY, v TEXT, expires REAL)")
            self._db.execute("CREATE TABLE IF NOT EXISTS counters (k TEXT PRIMARY KEY, n INTEGER)")
            self._db.execute("DELETE FROM kv WHERE expires < ?", (time.time(),))

    def get(self, key: str) -> Any | None:
        with self._lock:
            row = self._db.execute("SELECT v, expires FROM kv WHERE k = ?", (key,)).fetchone()
        return json.loads(row[0]) if row and row[1] > time.time() else None

    def set(self, key: str, value: Any, ttl: float) -> None:
        self.set_many({key: value}, ttl)

    def set_many(self, items: dict[str, Any], ttl: float) -> None:
        expires = time.time() + ttl
        with self._lock, self._db:
            self._db.executemany("INSERT OR REPLACE INTO kv VALUES (?, ?, ?)",
                                 [(k, json.dumps(v), expires) for k, v in items.items()])

    def count(self, name: str, add: int = 0) -> int:
        with self._lock, self._db:
            if add:
                self._db.execute("INSERT INTO counters VALUES (?, ?) "
                                 "ON CONFLICT(k) DO UPDATE SET n = n + excluded.n", (name, add))
            row = self._db.execute("SELECT n FROM counters WHERE k = ?", (name,)).fetchone()
        return row[0] if row else 0


class Http:
    """Cached requests that stay gentle on sites we have no contract with."""

    def __init__(self, cache: Cache, client: httpx.Client | None = None, parallel: int = 3, pause: float = 1.5):
        self.cache = cache
        self.client = client or httpx.Client(timeout=30, headers={
            "User-Agent": USER_AGENT, "Accept": "application/json, text/event-stream"})
        self.pause = pause
        self._slots: dict[str, threading.Semaphore] = defaultdict(lambda: threading.Semaphore(parallel))

    def get_json(self, url: str, params: dict[str, Any], ttl: float) -> Any:
        key = f"GET {httpx.URL(url, params=params)}"
        if (hit := self.cache.get(key)) is not None:
            return hit
        data = self._fetch(url, json.loads, params=params)
        self.cache.set(key, data, ttl)
        return data

    def post(self, url: str, body: dict[str, Any], parse: Callable[[str], Any], ttl: float) -> Any:
        key = f"POST {url} {json.dumps(body, sort_keys=True)}"
        if (hit := self.cache.get(key)) is not None:
            return hit
        data = self._fetch(url, parse, json=body)
        self.cache.set(key, data, ttl)
        return data

    def _fetch(self, url: str, parse: Callable[[str], Any], **request: Any) -> Any:
        method = "POST" if "json" in request else "GET"
        host = httpx.URL(url).host
        for attempt in range(4):
            try:
                with self._slots[host]:
                    response = self.client.request(method, url, **request)
            except httpx.TransportError as e:
                error = f"{host}: {type(e).__name__}"
            else:
                if response.is_success:
                    try:
                        return parse(response.text)
                    except TemporaryError as e:
                        error = str(e)
                    except ValueError:
                        raise SourceError(f"{host}: the answer was not JSON (possibly a bot check)")
                else:
                    error = f"{host}: HTTP {response.status_code}"
                    if response.status_code != 429 and response.status_code < 500:
                        raise SourceError(error)
            time.sleep(self.pause * (attempt + 1) ** 2)
        raise SourceError(error)
