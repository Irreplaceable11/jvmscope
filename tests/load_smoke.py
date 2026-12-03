"""Compare the same synchronous Servlet on fresh JVMs with and without monitoring."""
import argparse
import concurrent.futures
from contextlib import ExitStack
import http.client
import json
import math
import os
from pathlib import Path
import secrets
import statistics
import tempfile
import time
from urllib.request import Request, urlopen
from hashlib import sha256
from attach_smoke import free_ports
from smoke import AGENT, ROOT, SERVER, start, wait_for


def load(port, count, clients, path="/probe", expected=b"ok"):
    def worker(amount):
        conn = http.client.HTTPConnection("127.0.0.1", port, timeout=10)
        times = []
        try:
            for _ in range(amount):
                began = time.perf_counter_ns()
                conn.request("GET", path)
                reply = conn.getresponse()
                if reply.status != 200 or reply.read() != expected:
                    raise AssertionError("unexpected Servlet response")
                times.append((time.perf_counter_ns() - began) / 1e6)
            return times
        finally:
            conn.close()

    began = time.perf_counter()
    with concurrent.futures.ThreadPoolExecutor(clients) as pool:
        samples = sorted(t for row in pool.map(worker,
            [count // clients + (i < count % clients) for i in range(clients)]) for t in row)
    return {"rps": round(count / (time.perf_counter() - began), 1),
            "p50_ms": round(statistics.median(samples), 3),
            "p95_ms": round(samples[math.ceil(len(samples) * .95) - 1], 3),
            "p99_ms": round(samples[math.ceil(len(samples) * .99) - 1], 3)}


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--requests", type=int, default=12000)
    parser.add_argument("--clients", type=int, default=8)
    parser.add_argument("--warmup", type=int, default=4000)
    parser.add_argument("--rounds", type=int, default=3)
    args = parser.parse_args()
    if min(vars(args).values()) < 1:
        parser.error("all counts must be positive")
    sample = ROOT / "tests/sample-app/target/sample-app-1.jar"
    http, grpc, port = free_ports(3)
    token, admin = secrets.token_hex(24), secrets.token_hex(24)
    env = {k: v for k, v in os.environ.items() if not k.startswith("JVMSCOPE_")}
    with tempfile.TemporaryDirectory(prefix="jvmscope-load-") as directory, ExitStack() as stack:
        temp = Path(directory)
        server = start(stack, temp / "server.log", dict(env, JVMSCOPE_APPS_DEMO=sha256(token.encode()).hexdigest(),
            JVMSCOPE_ADMIN_TOKEN=admin, JVMSCOPE_DATA_DIR=directory, JVMSCOPE_GRPC_PORT=str(grpc)),
            "--enable-native-access=ALL-UNNAMED", "-jar", str(SERVER), f"--server.port={http}",
            "--server.address=127.0.0.1", "--jvmscope.report-interval-sec=1")

        def read(path):
            request = Request(f"http://127.0.0.1:{http}/api/apps/demo" + path,
                              headers={"Authorization": "Bearer " + admin})
            with urlopen(request, timeout=5) as reply:
                return json.load(reply)

        wait_for([server], lambda: read("/config"), "server startup")
        modes = ("baseline", "enabled", "disabled")
        expected = 0
        for run in range(args.rounds):
            for mode in modes[run % 3:] + modes[:run % 3]:
                with ExitStack() as app_stack:
                    instance = f"r{run}-{mode}"
                    options = f"server=127.0.0.1:{grpc};app=demo;instance={instance};enabled={str(mode=='enabled').lower()}"
                    jvm_args = [] if mode == "baseline" else [f"-javaagent:{AGENT}={options}"]
                    app = start(app_stack, temp / (instance + ".log"), dict(env, JVMSCOPE_TOKEN=token),
                        "-Xms128m", "-Xmx128m", *jvm_args, "-jar", str(sample),
                        "--server.address=127.0.0.1", f"--server.port={port}")
                    def healthy():
                        with urlopen(f"http://127.0.0.1:{port}/health", timeout=2) as response:
                            return response.read() == b"ready"
                    wait_for([server,app], healthy, "Servlet startup")
                    if mode != "baseline":
                        wait_for([server,app], lambda: any(r["instanceId"] == instance for r in read("/instances")),
                                 "registration")
                    load(port, args.warmup, args.clients)
                    result = load(port, args.requests, args.clients)
                    if mode == "enabled":
                        expected += args.requests + args.warmup
                        wait_for([server,app], lambda: any(r["route"] == "/probe" and r["count"] == expected
                            for r in read("/endpoints")), "all measured requests counted")
                    print(json.dumps(dict(round=run+1, mode=mode, clients=args.clients,
                                          requests=args.requests, **result)), flush=True)


if __name__ == "__main__":
    main()
