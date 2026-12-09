"""Loopback Clash API client for live traffic streaming and tunneled ping measurement."""

from __future__ import annotations

import contextlib
import json
import socket
import threading
import time
from typing import Any, Callable, Iterator

import requests
import websocket


def find_free_loopback_port() -> int:
    """Return an available TCP port bound to 127.0.0.1."""
    with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
        sock.bind(("127.0.0.1", 0))
        return int(sock.getsockname()[1])


def parse_traffic_frame(raw: str) -> tuple[int, int]:
    """Parse a Clash /traffic WebSocket JSON message into (up_bps, down_bps)."""
    try:
        data = json.loads(raw)
        if not isinstance(data, dict):
            return 0, 0
        up = int(data.get("up", 0))
        down = int(data.get("down", 0))
        if up < 0 or down < 0:
            return 0, 0
        return up, down
    except (TypeError, ValueError, json.JSONDecodeError):
        return 0, 0


class ClashClient:
    """Queries sing-box's loopback Clash API for health, delay, and traffic."""

    def __init__(
        self,
        host: str = "127.0.0.1",
        port: int = 9090,
        secret: str = "",
        session: Any | None = None,
    ) -> None:
        self.host = host
        self.port = port
        self.secret = secret
        self._base_http = f"http://{host}:{port}"
        self._base_ws = f"ws://{host}:{port}"
        self._owns_session = session is None
        self._close_lock = threading.Lock()
        if session is not None:
            self._session = session
        else:
            owned = requests.Session()
            # Never route loopback Clash API calls through env/Windows system proxies
            owned.trust_env = False
            self._session = owned

    @contextlib.contextmanager
    def _isolated_session(self) -> Iterator[Any]:
        """Yield a thread-isolated requests.Session when owned, or the injected mock session."""
        if not self._owns_session:
            yield self._session
            return
        sess = requests.Session()
        sess.trust_env = False
        try:
            yield sess
        finally:
            try:
                sess.close()
            except Exception:
                pass

    def close(self) -> None:
        if self._owns_session:
            with self._close_lock:
                try:
                    self._session.close()
                except Exception:
                    pass

    def _headers(self) -> dict[str, str]:
        if not self.secret:
            return {}
        return {"Authorization": f"Bearer {self.secret}"}

    def is_alive(
        self,
        timeout: float = 0.25,
        connect_timeout: float = 0.025,
    ) -> bool:
        """Check whether the Clash API endpoint is accepting requests."""
        read_timeout = max(0.01, float(timeout))
        conn_timeout = min(read_timeout, max(0.005, float(connect_timeout)))
        try:
            resp = self._session.get(
                f"{self._base_http}/version",
                headers=self._headers(),
                timeout=(conn_timeout, read_timeout),
            )
            return resp.status_code == 200
        except Exception:
            return False

    def close_all_connections(self, timeout: float = 0.25) -> bool:
        """Best-effort fast close of active tunnel connections via Clash API DELETE /connections."""
        read_timeout = max(0.05, float(timeout))
        conn_timeout = min(read_timeout, 0.1)
        try:
            with self._isolated_session() as sess:
                resp = sess.delete(
                    f"{self._base_http}/connections",
                    headers=self._headers(),
                    timeout=(conn_timeout, read_timeout),
                )
                return resp.status_code in (200, 204)
        except Exception:
            return False

    def measure_delay(
        self,
        proxy_tag: str = "proxy",
        timeout_ms: int = 5000,
        url: str = "https://www.gstatic.com/generate_204",
    ) -> int | None:
        """Measure end-to-end RTT in milliseconds through the active proxy outbound."""
        try:
            with self._isolated_session() as sess:
                resp = sess.get(
                    f"{self._base_http}/proxies/{proxy_tag}/delay",
                    params={"timeout": timeout_ms, "url": url},
                    headers=self._headers(),
                    timeout=(timeout_ms / 1000.0) + 1.5,
                )
                if resp.status_code != 200:
                    return None
                payload = resp.json()
                delay = int(payload.get("delay", 0))
                return delay if delay > 0 else None
        except Exception:
            return None

    def stream_traffic(
        self,
        on_traffic: Callable[[int, int], None],
        stop_event: threading.Event,
    ) -> None:
        """Subscribe to /traffic WebSocket until stop_event is set."""
        ws_lock = threading.Lock()
        active_ws: list[websocket.WebSocketApp] = []

        def _stopper() -> None:
            stop_event.wait()
            with ws_lock:
                targets = list(active_ws)
            for ws_app in targets:
                try:
                    ws_app.close()
                except Exception:
                    pass

        stopper_thread = threading.Thread(target=_stopper, daemon=True)
        stopper_thread.start()

        while not stop_event.is_set():
            ws_app = websocket.WebSocketApp(
                f"{self._base_ws}/traffic",
                header=[f"Authorization: Bearer {self.secret}"] if self.secret else [],
                on_message=lambda _ws, msg: on_traffic(*parse_traffic_frame(msg)),
            )
            with ws_lock:
                if stop_event.is_set():
                    break
                active_ws[:] = [ws_app]
            try:
                ws_app.run_forever(
                    ping_interval=15,
                    ping_timeout=5,
                    http_no_proxy=["127.0.0.1", "localhost", self.host],
                )
            except Exception:
                pass
            finally:
                with ws_lock:
                    active_ws[:] = []
            if not stop_event.is_set():
                stop_event.wait(0.5)
