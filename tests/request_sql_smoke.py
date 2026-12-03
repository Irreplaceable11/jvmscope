"""Exercise Servlet advice and real JDBC advice using a disposable PostgreSQL or MySQL database."""

import argparse
import concurrent.futures
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import time
from contextlib import ExitStack
from urllib.request import Request, urlopen
from hashlib import sha256
from smoke import AGENT, ROOT, SERVER, start, wait_for


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--attach", action="store_true")
    parser.add_argument("--virtual", action="store_true", help="exercise Java 21 virtual Servlet and child threads")
    args = parser.parse_args()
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
        server = start(stack, temp / "server.log", dict(env, JVMSCOPE_APPS_DEMO=sha256(token.encode()).hexdigest(),
            JVMSCOPE_ADMIN_TOKEN=admin, JVMSCOPE_DATA_DIR=directory, JVMSCOPE_GRPC_PORT=str(grpc)),
            "--enable-native-access=ALL-UNNAMED", "-jar", str(SERVER), f"--server.port={http}",
            "--server.address=127.0.0.1", "--jvmscope.report-interval-sec=1")
        wait_for([server], lambda: query("/config"), "server startup")
        query("/config", {"captureBody": True, "maxBodyBytes": 4, "requestSampleRate": 1,
                          "excludePaths": ["/health", "/untracked"]})
        options = f"app=demo;instance=sample;server=127.0.0.1:{grpc}"
        java = os.environ.get("SMOKE_AGENT_JAVA", "java")
        host = start(stack, temp / "app.log", dict(env, JVMSCOPE_TOKEN=token),
            *([] if args.attach else [f"-javaagent:{AGENT}={options}"]),
            "-jar", str(sample), "--server.address=127.0.0.1", f"--server.port={app}",
            f"--spring.threads.virtual.enabled={str(args.virtual).lower()}", java=java)
        def healthy():
            with urlopen(origin + "/health", timeout=3) as reply:
                return reply.read() == b"ready"
        wait_for([server, host], healthy, "sample application startup")
        if args.attach:
            subprocess.run([java, "-jar", str(AGENT.with_name("jvmscope-attach.jar")), str(host.pid), options],
                           env=dict(env, JVMSCOPE_TOKEN=token), check=True, timeout=45)
        wait_for([server, host], lambda: query("/instances/sample/jvm"), "agent registration")
        def find_uri(uri):
            for row in query("/requests"):
                if row["uri"] == uri:
                    return query("/requests/sample/" + row["traceId"])

        def find(number):
            return find_uri(f"/orders/{number}")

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
        background = wait_for([server, host], lambda: find_uri("/background"), "joined future SQL")
        sqls = [s["sqlTemplate"] for s in background["sqls"]]
        assert len(sqls) == 2 and "background" in sqls[0] and "continuation" in sqls[1], background
        if args.virtual:
            tasks = [(8101, "thread"), (8102, "submit"), (8103, "execute")]
            def parallel(task):
                number, mode = task
                with urlopen(f"{origin}/parallel/{number}?mode={mode}", timeout=15) as reply:
                    assert int(reply.read()) == number * 2
            with concurrent.futures.ThreadPoolExecutor(len(tasks)) as clients:
                list(clients.map(parallel, tasks))
            for number, _ in tasks:
                detail = wait_for([server, host], lambda: find_uri(f"/parallel/{number}"), "parallel SQL")
                sqls = [s["sql"] for s in detail["sqls"]]
                assert len(sqls) == 2 and all(str(number) in s for s in sqls), detail
                assert any("pooled" in s for s in sqls) and any("virtual" in s for s in sqls), detail
        with urlopen(origin + "/untracked", timeout=10) as reply:
            assert reply.read() == b"81"
        wait_for([server, host], lambda: any("orphan" in s["sqlTemplate"] for s in query("/sql/slow")),
                 "unassociated SQL on a reused worker")
        print(f"PASS: {db_type} request and async SQL linkage, live mode change and orphan SQL")


if __name__ == "__main__":
    main()
