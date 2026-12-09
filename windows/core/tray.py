"""Windows system tray integration running detached alongside pywebview."""

from __future__ import annotations

from pathlib import Path
import threading
from typing import Callable

import pystray
from PIL import Image, ImageDraw


def _create_tray_image(state: str, icon_path: Path | None = None) -> Image.Image:
    """Draw a 64x64 shield tray icon with a crisp tunnel-state status badge."""
    color_map = {
        "connected": "#22C55E",
        "connecting": "#F59E0B",
        "error": "#DC2626",
        "disconnected": "#64748B",
    }
    ring_color = color_map.get(state, "#64748B")
    base_img: Image.Image | None = None
    if icon_path is not None:
        try:
            path = Path(icon_path)
            if path.is_file():
                with Image.open(path) as loaded:
                    base_img = loaded.convert("RGBA").resize((64, 64), Image.Resampling.LANCZOS)
        except Exception:
            base_img = None

    if base_img is not None:
        draw = ImageDraw.Draw(base_img)
        draw.ellipse((38, 38, 62, 62), fill="#0F172A", outline="#0F172A")
        draw.ellipse((41, 41, 59, 59), fill=ring_color, outline="#FFFFFF", width=1)
        return base_img

    img = Image.new("RGBA", (64, 64), (0, 0, 0, 0))
    draw = ImageDraw.Draw(img)
    draw.ellipse((4, 4, 60, 60), fill="#0F172A", outline=ring_color, width=5)
    draw.ellipse((22, 22, 42, 42), fill=ring_color)
    return img


class TrayManager:
    """Manages a detached pystray system tray icon and dynamic connection menu."""

    def __init__(
        self,
        on_show: Callable[[], None],
        on_toggle_connect: Callable[[], None],
        on_quit: Callable[[], None],
        icon_path: Path | None = None,
    ) -> None:
        self._on_show = on_show
        self._on_toggle_connect = on_toggle_connect
        self._on_quit = on_quit
        self._icon_path = Path(icon_path) if icon_path is not None else None
        self._state = "disconnected"
        self._icon: pystray.Icon | None = None
        self._lock = threading.Lock()

    def _status_label(self, _item: pystray.MenuItem) -> str:
        labels = {
            "connected": "Durum: Bağlı (TUN Aktif)",
            "connecting": "Durum: Bağlanıyor...",
            "error": "Durum: Hata",
            "disconnected": "Durum: Bağlı Değil",
        }
        return labels.get(self._state, "Durum: Bağlı Değil")

    def _toggle_label(self, _item: pystray.MenuItem) -> str:
        return "Bağlantıyı Kes" if self._state in ("connected", "connecting") else "Bağlan"

    def start(self) -> None:
        """Start the tray icon in a detached background thread (Windows non-blocking)."""
        with self._lock:
            if self._icon is not None:
                return
            menu = pystray.Menu(
                pystray.MenuItem(self._status_label, lambda _i, _m: None, enabled=False),
                pystray.Menu.SEPARATOR,
                pystray.MenuItem("Pencereyi Göster", lambda _i, _m: self._on_show(), default=True),
                pystray.MenuItem(self._toggle_label, lambda _i, _m: self._on_toggle_connect()),
                pystray.Menu.SEPARATOR,
                pystray.MenuItem("Çıkış", lambda _i, _m: self._on_quit()),
            )
            icon = pystray.Icon(
                "SingTun",
                icon=_create_tray_image(self._state, self._icon_path),
                title="SingTun — TUN Koruma",
                menu=menu,
            )
            self._icon = icon
        icon.run_detached()

    def set_state(self, state: str) -> None:
        """Update icon badge and dynamic menu labels cleanly."""
        with self._lock:
            self._state = state
            icon = self._icon
        if icon is None:
            return
        try:
            icon.icon = _create_tray_image(state, self._icon_path)
            icon.update_menu()
        except Exception:
            pass

    def stop(self) -> None:
        """Stop and remove the tray icon."""
        with self._lock:
            icon = self._icon
            self._icon = None
        if icon is None:
            return
        try:
            icon.stop()
        except Exception:
            pass
