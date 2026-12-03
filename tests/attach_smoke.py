"""Verify dynamic installation on a real Servlet container and live JDBC driver.

Build the distribution and tests/sample-app first. Set SMOKE_JDBC_URL, SMOKE_DB_USER,
and SMOKE_DB_PASSWORD for a disposable MySQL or PostgreSQL database. Run once per driver.
"""

import concurrent.futures
from contextlib import ExitStack, closing
import json
import os
from pathlib import Path
import re
import secrets
import socket
import sqlite3
import subprocess
import tempfile
from urllib.request import Request, urlopen
from hashlib import sha256
from smoke import AGENT, ROOT, SERVER, start, wait_for


def free_ports(count):
    with ExitStack() as stack:
        sockets = [stack.enter_context(socket.socket()) for _ in range(count)]
        for sock in sockets:
            sock.bind(("127.0.0.1", 0))
        return [sock.getsockname()[1] for sock in sockets]


def scenario(mode):
    driver = os.environ["SMOKE_JDBC_URL"].split(":")[1]
    driver_class = {"mysql": "com.mysql.cj.jdbc.ClientPreparedStatement",
                    "postgresql": "org.postgresql.jdbc.PgPreparedStatement"}[driver]
    http, rpc_port, sample_port = free_ports(3)
    token, admin = secrets.token_hex(24), secrets.token_hex(24)
    env = {k: v for k, v in os.environ.items() if not k.startswith("JVMSCOPE_")}
    api = f"http://127.0.0.1:{http}/api/apps/demo"
    origin = f"http://127.0.0.1:{sample_port}"
    sample = ROOT / "tests/sample-app/target/sample-app-1.jar"
    cli = AGENT.with_name("jvmscope-attach.jar")
    options = f"server=127.0.0.1:{rpc_port};app=demo;instance=attached"

    def query(path, changes=None):
        request = Request(api + path, headers={"Authorization": "Bearer " + admin,
            "Content-Type": "application/json"}, method="GET" if changes is None else "PUT",
            data=None if changes is None else json.dumps(changes).encode())
        with urlopen(request, timeout=5) as response:
            return json.load(response)

    def call(path, post=False, timeout=10):
        with urlopen(Request(origin + path, method="POST" if post else "GET"), timeout=timeout) as response:
            return response.read().decode()

    with tempfile.TemporaryDirectory(prefix="jvmscope-attach-") as directory, ExitStack() as stack:
        temp = Path(directory)
        interval = 5 if mode == "warm" else 1
        backend = start(stack, temp / "server.log", dict(env, JVMSCOPE_APPS_DEMO=sha256(token.encode()).hexdigest(), JVMSCOPE_ADMIN_TOKEN=admin,
            JVMSCOPE_DATA_DIR=directory, JVMSCOPE_GRPC_PORT=str(rpc_port)),
            "--enable-native-access=ALL-UNNAMED", "-jar", str(SERVER), "--server.address=127.0.0.1",
            f"--server.port={http}", f"--jvmscope.report-interval-sec={interval}")
        wait_for([backend], lambda: query("/config"), "server startup")
        query("/config", {"requestSampleRate": 1, "slowThresholdMs": 0, "captureOrphanSql": True,
                          "excludePaths": ["/health", "/fixture/**"]})
        args = [f"-javaagent:{AGENT}={options}"] if mode == "premain" else []
        app = start(stack, temp / "sample.log", dict(env, JVMSCOPE_TOKEN=token),
            "-XX:+EnableDynamicAgentLoading", *args, "-jar", str(sample), "--server.address=127.0.0.1",
            f"--server.port={sample_port}", f"--smoke.attach-dir={temp}")
        processes = [backend, app]

        def jcmd(command):
            return subprocess.run(["jcmd", str(app.pid), command], check=True, timeout=15,
                                  stdout=subprocess.PIPE, stderr=subprocess.STDOUT).stdout.decode(errors="replace")

        def thread_stack(name):
            thread = re.search(r'^"' + re.escape(name) + r'".*?(?=\r?\n\r?\n|\Z)',
                               jcmd("Thread.print"), re.M | re.S)
            return thread.group() if thread else ""

        def attach():
            result = subprocess.run(["java", "-jar", str(cli), str(app.pid), options], env=env,
                                    capture_output=True, text=True, timeout=40)
            assert result.returncode == 0, result.stderr

        def sampled(value):
            uri = f"/attach/reuse/{value}"
            matches = [r for r in query("/requests") if r["uri"] == uri]
            if not matches:
                return None
            assert len(matches) == 1 and matches[0]["status"] == 200, matches
            detail = query("/requests/attached/" + matches[0]["traceId"])
            sqls = detail["sqls"]
            assert len(sqls) == 1 and sqls[0]["dbType"] == driver and "attach-reuse" in sqls[0]["sqlTemplate"], detail
            return detail

        wait_for(processes, lambda: call("/health") == "ready", "application startup")
        with concurrent.futures.ThreadPoolExecutor(max_workers=2) as pool:
            # Always release both the Servlet gate and the database lock before joining workers.
            with ExitStack() as gates:
                gates.callback((temp / "release").touch)
                if mode == "warm":
                    call("/fixture/prepare", post=True)
                    old = json.loads(call("/attach/reuse/100"))
                    call("/fixture/lock", post=True)
                    crossing = pool.submit(call, "/attach/crossing", False, 100)
                    inflight = pool.submit(call, "/attach/inflight", False, 100)
                    wait_for(processes, (temp / "entered").exists, "old Servlet call on stack")

                    def jdbc_on_stack():
                        return driver_class + ".executeQuery(" in thread_stack("fixture-blocked-sql")

                    wait_for(processes, jdbc_on_stack, "old JDBC call on stack waiting for database lock")
                elif mode == "late":
                    assert driver_class not in jcmd("VM.class_hierarchy"), "Driver loaded before attach"

                if mode == "premain":
                    wait_for(processes, lambda: query("/instances/attached/jvm"), "premain registration")
                attach()
                if mode == "warm":
                    wait_for(processes, lambda: query("/instances"), "instance registration")

                    def config_received():
                        # First wait on the pending-batch queue is reached only after applying RegisterResponse.
                        reporter = thread_stack("jvmscope-report")
                        return "java.lang.Object.wait" in reporter and "GrpcReporter.send(" in reporter

                    wait_for(processes, config_received, "initial configuration applied before first report")
                    assert not query("/instances/attached/jvm"), "Missed first report window"
                else:
                    wait_for(processes, lambda: query("/instances/attached/jvm"), "reporter registration")
                if mode != "warm":
                    call("/fixture/prepare", post=True)
                current = json.loads(call("/attach/reuse/102"))
                assert current["value"] == 102, current
                if mode == "warm":
                    assert current["databaseSession"] == old["databaseSession"], (old, current)
                    assert current["statementIdentity"] == old["statementIdentity"], (old, current)
                    (temp / "release").touch()
                    assert json.loads(crossing.result(timeout=10))["value"] == 101
                    assert inflight.result(timeout=10) == "completed"
                wait_for(processes, lambda: sampled(102), "first new request and SQL")
                assert [(e["route"], e["count"]) for e in query("/endpoints")] == [("/attach/reuse/{value}", 1)]
                if mode == "warm":
                    with closing(sqlite3.connect((temp / "apps/demo.db").as_uri() + "?mode=ro", uri=True)) as db:
                        db.execute("BEGIN")
                        batches = db.execute("SELECT seq FROM report_batches").fetchall()
                        assert len(batches) == 1, batches
                        assert db.execute("SELECT seq FROM jvm_metrics").fetchall() == batches
                        assert db.execute("SELECT route,cnt FROM endpoint_stats").fetchall() == [("/attach/reuse/{value}", 1)]
                        assert db.execute("SELECT uri,sql_count FROM requests").fetchall() == [("/attach/reuse/102", 1)]
                        assert db.execute("SELECT count(*) FROM sql_records").fetchone() == (1,)

        attach()
        assert len(re.findall(r'^"jvmscope-report"', jcmd("Thread.print"), re.M)) == 1, "Wrong reporter count"
        assert json.loads(call("/attach/reuse/103"))["value"] == 103
        wait_for(processes, lambda: sampled(103), "request after repeat attach")
        rows = query("/requests")
        assert sorted(r["uri"] for r in rows) == ["/attach/reuse/102", "/attach/reuse/103"], rows
        assert [(e["route"], e["count"]) for e in query("/endpoints")] == [("/attach/reuse/{value}", 2)]
        assert all("attach-inflight" not in row["sqlTemplate"] for row in query("/sql/slow"))
        assert sampled(102)
    print(f"PASS {driver} {mode}: live request/SQL linkage and single reporter", flush=True)


if __name__ == "__main__":
    for case in ("warm", "late", "premain"):
        scenario(case)
