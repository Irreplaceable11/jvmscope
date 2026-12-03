"""Run after building the distribution and tests/sample-app. No database service is needed."""
import argparse
from contextlib import ExitStack
from hashlib import sha256
import json
import os
from pathlib import Path
import secrets
import statistics
import subprocess
import tempfile
import time
from urllib.request import Request, urlopen
from attach_smoke import free_ports
from load_smoke import load
from smoke import AGENT, ROOT, SERVER, start, wait_for


def scenario(attach, measure):
    http, grpc, web = free_ports(3)
    token, admin = secrets.token_hex(24), secrets.token_hex(24)
    env = {k: v for k, v in os.environ.items() if not k.startswith("JVMSCOPE_")}
    base = f"http://127.0.0.1:{http}/api/apps/test"
    origin = f"http://127.0.0.1:{web}"
    package = "io.jvmscope.test.methods"

    def api(path, update=None):
        request = Request(base + path, headers={"Authorization": "Bearer " + admin, "Content-Type": "application/json"},
                          method="GET" if update is None else "PUT",
                          data=None if update is None else json.dumps(update).encode())
        with urlopen(request, timeout=5) as reply:
            return json.load(reply)

    with tempfile.TemporaryDirectory(prefix="jvmscope-methods-") as directory, ExitStack() as stack:
        temp = Path(directory)
        backend = start(stack, temp / "server.log", dict(env, JVMSCOPE_APPS_TEST=sha256(token.encode()).hexdigest(),
            JVMSCOPE_ADMIN_TOKEN=admin, JVMSCOPE_DATA_DIR=directory, JVMSCOPE_GRPC_PORT=str(grpc)),
            "--enable-native-access=ALL-UNNAMED", "-jar", str(SERVER), "--server.address=127.0.0.1",
            f"--server.port={http}", "--jvmscope.report-interval-sec=1")
        defaults = wait_for([backend], lambda: api("/config"), "server startup")
        assert defaults["traceMethods"] is False and defaults["methodPackages"] == []
        api("/config", {"requestSampleRate": 1, "slowThresholdMs": 0})
        options = f"server=127.0.0.1:{grpc};app=test;instance=sample;overhead_budget_pct=0"
        startup = [] if attach else [f"-javaagent:{AGENT}={options}"]
        sample = ROOT / "tests/sample-app/target/sample-app-1.jar"
        app = start(stack, temp / "sample.log", dict(env, JVMSCOPE_TOKEN=token),
            "-XX:+EnableDynamicAgentLoading", *startup, "-jar", str(sample),
            "--server.address=127.0.0.1", f"--server.port={web}")
        processes = [backend, app]

        def hit(path):
            with urlopen(origin + path, timeout=5) as reply:
                return reply.read() == b"42"

        wait_for(processes, lambda: hit("/methods/warm/1"), "warm business classes")
        if attach:
            subprocess.run(["java", "-jar", str(AGENT.with_name("jvmscope-attach.jar")), str(app.pid), options],
                           env=dict(env, JVMSCOPE_TOKEN=token), check=True, timeout=45)
        wait_for(processes, lambda: api("/instances/sample/jvm"), "first sample")

        def capture(step, count, expected):
            path = f"/methods/{step}/{count}"
            seen = set()
            def check():
                assert hit(path)
                for row in api("/requests?limit=100"):
                    if row["uri"] == path and row["traceId"] not in seen:
                        seen.add(row["traceId"])
                        tree = api("/requests/sample/" + row["traceId"]).get("methodTrace")
                        if expected(tree):
                            return (tree,)
                return None
            return wait_for(processes, check, step)[0]

        absent = lambda tree: tree is None
        capture("off", 2, absent)
        api("/config", {"traceMethods": True, "methodPackages": [package]})
        tree = capture("on", 2, lambda t: t and t["calls"])
        calls = tree["calls"]
        names = [c["method"].rsplit(".", 1)[1] for c in calls]
        assert names == ["run", "price", "check", "check", "fail", "worker"], calls
        assert calls[1]["method"] == package + ".PricingService.price"
        assert [c["parentId"] for c in calls] == [0, 1, 2, 2, 2, 2], calls
        assert [c["failed"] for c in calls] == [False, False, False, False, True, False], calls
        assert calls[0]["durationMs"] > 0 and not tree["truncated"]
        assert all(not c["incomplete"] and c["durationMs"] >= 0 for c in calls)
        tree = capture("accessors", 300, lambda t: t and t["calls"])
        names = [c["method"].rsplit(".", 1)[1] for c in tree["calls"]]
        assert names == ["run", "getRolePage", "setCheckedCount", "isSuperAdmin", "getVisibleRolePage"], names[:12]
        assert [c["parentId"] for c in tree["calls"]] == [0, 1, 2, 2, 2] and not tree["truncated"]
        full = capture("cap", 300, lambda t: t and t["truncated"])
        assert len(full["calls"]) == 256
        api("/config", {"methodPackages": [package[:-1]]})
        capture("changed", 2, lambda t: t is not None and t["calls"] == [])
        api("/config", {"methodPackages": [package], "requestSampleRate": 0})
        capture("unsampled-slow", 2, absent)
        api("/config", {"requestSampleRate": 1})
        capture("enabled-again", 2, lambda t: t and t["calls"])
        api("/config", {"traceMethods": False})
        capture("disabled-again", 2, absent)
        if measure:
            results = {False: [], True: []}
            for i, enabled in enumerate((False, True, True, False, False, True)):
                api("/config", {"requestSampleRate": 0.05, "slowThresholdMs": 1000, "traceMethods": enabled})
                since = time.time() * 1000
                wait_for(processes, lambda: sum(p["timestampMs"] >= since for p in api("/instances/sample/jvm")) >= 3,
                         "new reporting windows")
                path = f"/methods/load-{i}/20"
                load(web, 4000, 8, path, b"42")
                result = load(web, 12000, 8, path, b"42")
                rows = [r for r in api("/requests?limit=100") if r["uri"] == path]
                assert rows, "no sampled requests in measured window"
                for row in rows[:5]:
                    tree = api("/requests/sample/" + row["traceId"]).get("methodTrace")
                    assert (tree is not None) == enabled
                    if enabled:
                        assert len(tree["calls"]) == 24
                results[enabled].append(result)
                print(f"method tracing {enabled}: {result}", flush=True)
            for enabled, rows in results.items():
                print(f"median ({enabled}):", {k: statistics.median(r[k] for r in rows) for k in rows[0]})
    print("PASS: packaged method tracing, " + ("attach" if attach else "premain") +
          ", default off, hot packages, repeats, exceptions, async parent, 256-call cap and head sampling;"
          " 300 iterations of 4 accessors, 5 business calls retained without truncation")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--attach", action="store_true")
    parser.add_argument("--load", action="store_true", help="compare method tracing off/on at 5% request sampling")
    args = parser.parse_args()
    scenario(args.attach, args.load)
