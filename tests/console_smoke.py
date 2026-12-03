"""Exercise the packaged console, session lifecycle and durable application management."""
from contextlib import ExitStack
from hashlib import sha256
from http.cookiejar import CookieJar
import json
import os
from pathlib import Path
import re
import secrets
import tempfile
from urllib.error import HTTPError
from urllib.request import build_opener, HTTPCookieProcessor, Request
from attach_smoke import free_ports
from smoke import AGENT, SERVER, start, wait_for


def main():
    http, grpc = free_ports(2)
    origin = f"http://127.0.0.1:{http}"
    cookies = CookieJar()
    browser = build_opener(HTTPCookieProcessor(cookies))
    password = secrets.token_urlsafe(32)

    def api(path, method="GET", body=None, status=200, marker=True):
        headers = {"Content-Type": "application/json"}
        if marker:
            headers["X-JvmScope-Request"] = "1"
        req = Request(origin + "/api" + path, method=method, headers=headers,
                      data=None if body is None else json.dumps(body).encode())
        try:
            reply = browser.open(req, timeout=5)
        except HTTPError as exc:
            reply = exc
        with reply:
            assert reply.code == status, (method, path, reply.code, status)
            raw = reply.read()
            return json.loads(raw) if raw and reply.code < 400 else None

    with tempfile.TemporaryDirectory(prefix="jvmscope-console-") as directory:
        env = {k: v for k, v in os.environ.items() if not k.startswith("JVMSCOPE_")}
        config = Path(directory) / "application.properties"
        config.write_text(f"jvmscope.admin-username=operator\njvmscope.admin-password={password}\n", encoding="utf-8")
        login = {"username": "operator", "password": password}
        env.update(JVMSCOPE_DATA_DIR=directory, JVMSCOPE_GRPC_PORT=str(grpc))
        def launch(stack):
            server = start(stack, Path(directory) / "server.log", env, "--enable-native-access=ALL-UNNAMED",
                           "-jar", str(SERVER), "--server.address=127.0.0.1", f"--server.port={http}",
                           "--spring.config.additional-location=" + config.as_uri())
            def html():
                with browser.open(origin + "/", timeout=5) as reply:
                    return reply.read().decode()
            return wait_for([server], html, "packaged UI")

        with ExitStack() as stack:
            index = launch(stack)
            assets = re.findall(r'(?:src|href)="([^"]+\.(?:js|css))"', index)
            assert assets
            for asset in assets:
                with browser.open(origin + "/" + asset.lstrip("/"), timeout=5) as reply:
                    assert reply.status == 200 and len(reply.read()) > 100
            api("/apps", status=401)
            api("/login", "POST", {**login, "password": "incorrect"}, 401)
            api("/login", "POST", {**login, "username": "incorrect"}, 401)
            api("/login", "POST", {"password": password}, 401)
            api("/login", "POST", login, 204)
            assert any(c.has_nonstandard_attr("HttpOnly") for c in cookies)
            # Exercise the same URL and session as the download link in the console.
            with browser.open(origin + "/api/agent/download", timeout=10) as reply:
                assert reply.headers.get_content_type() == "application/zip"
                assert "no-store" in reply.headers.get("Cache-Control", "").lower()
                downloaded = sha256(reply.read()).hexdigest()
            distribution = AGENT.parent.with_suffix(".zip")
            assert downloaded == sha256(distribution.read_bytes()).hexdigest(), "Downloaded Agent differs from this build"
            print(f"PASS: downloaded Agent matches distribution SHA-256 {downloaded}")
            assert api("/apps") == []
            api("/apps", "POST", {"id":"orders"}, 403, marker=False)
            fresh = api("/apps", "POST", {"id":"orders"}, 201)
            assert fresh["id"] == "orders" and fresh["token"]
            listed = api("/apps")
            assert len(listed) == 1 and listed[0]["onlineCount"] == 0 and "token" not in listed[0]
            assert api("/apps/orders/token/rotate", "POST")["token"] != fresh["token"]
            assert api("/apps/orders/config", "PUT", {"sqlMode":"REAL"})["sqlMode"] == "REAL"
            api("/logout", "POST", status=204)
            api("/apps/orders/config", status=401)
        with ExitStack() as stack:
            launch(stack)
            api("/login", "POST", login, 204)
            assert api("/apps/orders/config")["sqlMode"] == "REAL"
            api("/apps/orders", "DELETE", status=204)
            assert api("/apps") == []
    print("PASS: packaged SPA, session login/logout, write protection, application CRUD, config persistence")


if __name__ == "__main__":
    main()
