"""Exercise Servlet advice and real JDBC advice using a disposable PostgreSQL or MySQL database."""

import json
import os
from pathlib import Path
import secrets
import socket
import tempfile
import time
from contextlib import ExitStack
from urllib.request import Request, urlopen
from smoke import AGENT, ROOT, SERVER, start, wait_for


def main():
    jdbc = os.environ["SMOKE_JDBC_URL"]
    db_type = jdbc.split(":")[1]
    sample = ROOT / "tests/sample-app/target/sample-app-1.jar"
    if not sample.exists():
        raise SystemExit("Run mvn -f tests/sample-app/pom.xml package first")
    with ExitStack() as ports:
        sockets = [ports.enter_context(socket.socket()) for _ in range(3)]
        for s in sockets:
            s.bind(("127.0.0.1", 0))
        http, grpc, app = [s.getsockname()[1] for s in sockets]
    token, admin = secrets.token_hex(24), secrets.token_hex(24)
    env = {k: v for k, v in os.environ.items() if not k.startswith("JVMSCOPE_")}
    api = f"http://127.0.0.1:{http}/api/apps/demo"
    origin = f"http://127.0.0.1:{app}"

    def query(path, changes=None):
        req = Request(api + path, headers={"Authorization": "Bearer " + admin,
                                         "Content-Type": "application/json"})
        if changes is not None:
            req.method = "PUT"
            req.data = json.dumps(changes).encode()
        with urlopen(req, timeout=5) as reply:
            return json.load(reply)

    def order(number):
        req = Request(f"{origin}/orders/{number}?token=hidden", data=b"example",
                      headers={"Content-Type": "text/plain"})
        with urlopen(req, timeout=10) as reply:
            assert reply.read().decode() == f"{number}/example"

    with tempfile.TemporaryDirectory(prefix="jvmscope-sql-") as directory, ExitStack() as stack:
        temp = Path(directory)
        server = start(stack, temp / "server.log", dict(env, JVMSCOPE_TOKEN=token,
            JVMSCOPE_ADMIN_TOKEN=admin, JVMSCOPE_DATA_DIR=directory, JVMSCOPE_GRPC_PORT=str(grpc)),
            "--enable-native-access=ALL-UNNAMED", "-jar", str(SERVER), f"--server.port={http}",
            "--server.address=127.0.0.1", "--jvmscope.report-interval-sec=1")
        wait_for([server], lambda: query("/config"), "server startup")
        query("/config", {"captureBody": True, "maxBodyBytes": 4, "requestSampleRate": 1})
        host = start(stack, temp / "app.log", dict(env, JVMSCOPE_TOKEN=token),
            f"-javaagent:{AGENT}=app=demo;instance=sample;server=127.0.0.1:{grpc}",
            "-jar", str(sample), "--server.address=127.0.0.1", f"--server.port={app}")
        def healthy():
            with urlopen(origin + "/health", timeout=3) as reply:
                return reply.read() == b"ready"
        wait_for([server, host], healthy, "sample application startup")
        wait_for([server, host], lambda: query("/instances/sample/jvm"), "agent registration")
        def find(number):
            for row in query("/requests"):
                if row["uri"] == f"/orders/{number}":
                    return query("/requests/sample/" + row["traceId"])

        order(7021)
        detail = wait_for([server, host], lambda: find(7021), "template-mode request detail")
        assert detail["route"] == "/orders/{id}" and detail["status"] == 200, detail
        assert detail["pathParams"]["id"] == "7021" and detail["queryParams"]["token"] == "***", detail
        assert detail["body"] == "exam" and detail["bodyTruncated"], detail
        statements = [s for s in detail["sqls"] if s["dbType"] == db_type and "select" in s["sqlTemplate"].lower()
                      and ("?" in s["sqlTemplate"] or "$1" in s["sqlTemplate"])]
        assert len(statements) == 1 and statements[0]["sql"] == statements[0]["sqlTemplate"], detail
        query("/config", {"sqlMode": "REAL", "captureOrphanSql": True, "slowThresholdMs": 0})
        deadline = time.monotonic() + 30
        number = 7022
        while time.monotonic() < deadline:
            order(number)
            detail = wait_for([server, host], lambda: find(number), "real-mode request detail")
            if any(str(number) in s["sql"] and str(number) not in s["sqlTemplate"] for s in detail["sqls"]):
                break
            number += 1
        else:
            raise AssertionError("SQL mode change did not reach the driver")
        assert any(r["route"] == "/orders/{id}" and r["count"] >= 2 for r in query("/endpoints"))
        assert any(r["sqlTemplate"] == statements[0]["sqlTemplate"] for r in query("/sql/slow"))
        with urlopen(origin + "/background", timeout=10) as reply:
            assert reply.read() == b"73"
        wait_for([server, host], lambda: any("background" in s["sqlTemplate"] for s in query("/sql/slow")),
                 "slow SQL from a background thread")
        background = next(r for r in query("/requests") if r["uri"] == "/background")
        assert background["sqlCount"] == 0, background
        print(f"PASS: real {db_type} requests, body truncation, masked parameters, SQL linkage, live mode change and orphan SQL")


if __name__ == "__main__":
    main()
