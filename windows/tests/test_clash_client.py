from unittest.mock import MagicMock

from core import clash_client


def test_measure_delay_returns_ms_and_handles_errors():
    session = MagicMock()

    ok_resp = MagicMock()
    ok_resp.status_code = 200
    ok_resp.json.return_value = {"delay": 84}
    session.get.return_value = ok_resp

    client = clash_client.ClashClient("127.0.0.1", 19090, "sec-123", session=session)
    assert client.measure_delay() == 84
    call_kwargs = session.get.call_args.kwargs
    assert call_kwargs["headers"]["Authorization"] == "Bearer sec-123"
    assert "timeout=5000" in session.get.call_args.args[0] or call_kwargs["params"]["timeout"] == 5000

    timeout_resp = MagicMock()
    timeout_resp.status_code = 504
    session.get.return_value = timeout_resp
    assert client.measure_delay() is None

    session.get.side_effect = OSError("conn refused")
    assert client.measure_delay() is None


def test_parse_traffic_frame_parses_up_and_down():
    assert clash_client.parse_traffic_frame('{"up": 1024, "down": 20480}') == (1024, 20480)
    assert clash_client.parse_traffic_frame("bad-json") == (0, 0)
    assert clash_client.parse_traffic_frame('{"up": -5, "down": "x"}') == (0, 0)


def test_clash_client_bypasses_env_and_system_proxies(monkeypatch):
    import threading

    monkeypatch.setenv("HTTP_PROXY", "http://127.0.0.1:9999")
    client = clash_client.ClashClient("127.0.0.1", 19099, "sec")
    assert client._session.trust_env is False

    seen_kwargs = {}

    class FakeWsApp:
        def __init__(self, url, **_kwargs):
            seen_kwargs["url"] = url

        def run_forever(self, **kwargs):
            seen_kwargs["run_forever"] = kwargs
            stop_ev.set()

        def close(self):
            pass

    monkeypatch.setattr(clash_client.websocket, "WebSocketApp", FakeWsApp)
    stop_ev = threading.Event()
    client.stream_traffic(lambda _u, _d: None, stop_ev)
    assert "127.0.0.1" in seen_kwargs["run_forever"]["http_no_proxy"]
    client.close()


def test_is_alive_uses_fast_connect_timeout_on_closed_and_open_loopback_ports():
    import http.server
    import socketserver
    import threading
    import time

    # 1) Mocked session verifies fast connect timeout tuple
    mock_session = MagicMock()
    ok_resp = MagicMock(status_code=200)
    mock_session.get.return_value = ok_resp
    mocked = clash_client.ClashClient("127.0.0.1", 19090, "sec", session=mock_session)
    assert mocked.is_alive(0.25) is True
    assert mock_session.get.call_args.kwargs["timeout"] == (0.025, 0.25)

    # 2) Real closed loopback port fails quickly (< 100ms instead of ~257ms)
    closed_port = clash_client.find_free_loopback_port()
    closed_client = clash_client.ClashClient("127.0.0.1", closed_port, "sec")
    t0 = time.perf_counter()
    assert closed_client.is_alive(0.25) is False
    elapsed_ms = (time.perf_counter() - t0) * 1000.0
    closed_client.close()
    assert elapsed_ms < 120.0

    # 3) Real open loopback /version server returns True
    class _Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            self.send_response(200)
            self.end_headers()
            self.wfile.write(b"{}")

        def log_message(self, *_args):
            pass

    srv = socketserver.TCPServer(("127.0.0.1", 0), _Handler)
    t = threading.Thread(target=srv.serve_forever, daemon=True)
    t.start()
    open_client = clash_client.ClashClient("127.0.0.1", srv.server_address[1], "sec")
    try:
        assert open_client.is_alive(0.25) is True
    finally:
        open_client.close()
        srv.shutdown()
        srv.server_close()


def test_close_all_connections_sends_delete_and_handles_errors():
    session = MagicMock()
    session.delete.return_value = MagicMock(status_code=204)
    client = clash_client.ClashClient("127.0.0.1", 19090, "sec-123", session=session)
    assert client.close_all_connections(timeout=0.25) is True
    session.delete.assert_called_once()
    assert session.delete.call_args.args[0] == "http://127.0.0.1:19090/connections"
    assert session.delete.call_args.kwargs["headers"] == {"Authorization": "Bearer sec-123"}
    assert session.delete.call_args.kwargs["timeout"] == (0.1, 0.25)

    session.delete.side_effect = OSError("closed")
    assert client.close_all_connections(timeout=0.25) is False


def test_stream_traffic_closes_active_ws_on_stop_event_without_race(monkeypatch):
    import threading

    closed_ws = []
    entered = threading.Event()
    ws_closed = threading.Event()

    class BlockingWsApp:
        def __init__(self, url, **_kwargs):
            self.url = url

        def run_forever(self, **_kwargs):
            entered.set()
            ws_closed.wait(timeout=2.0)

        def close(self):
            closed_ws.append(self.url)
            ws_closed.set()

    monkeypatch.setattr(clash_client.websocket, "WebSocketApp", BlockingWsApp)
    client = clash_client.ClashClient("127.0.0.1", 19099, "sec")
    stop_ev = threading.Event()
    t = threading.Thread(target=client.stream_traffic, args=(lambda _u, _d: None, stop_ev), daemon=True)
    t.start()
    assert entered.wait(timeout=1.5)
    stop_ev.set()
    t.join(timeout=1.5)
    assert not t.is_alive()
    assert ws_closed.is_set()
    assert closed_ws == ["ws://127.0.0.1:19099/traffic"]
    client.close()
