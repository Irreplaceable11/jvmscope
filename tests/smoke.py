"""Run after mvn clean verify, with JDK 25 on PATH. Uses only the Python standard library."""

import argparse
from hashlib import sha256
import json
import os
from pathlib import Path
import secrets
import socket
import sqlite3
import subprocess
import tempfile
import time
from contextlib import ExitStack, closing
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen


ROOT = Path(__file__).resolve().parents[1]
SERVER = ROOT / "jvmscope-server/target/jvmscope-server-0.1.0-SNAPSHOT.jar"
AGENT = ROOT / "jvmscope-agent/agent-dist/target/jvmscope-agent/jvmscope-agent.jar"


def start(stack, log, env, *args, java="java"):
    stream = stack.enter_context(log.open("wb"))
    process = subprocess.Popen([java, *args], stdout=stream, stderr=stream, env=env)

    def stop():
        if process.poll() is None:
            process.terminate()
            try:
                process.wait(5)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()

    stack.callback(stop)
    return process


def wait_for(processes, check, description):
    deadline = time.monotonic() + 60
    while time.monotonic() < deadline:
        if any(process.poll() is not None for process in processes):
            raise RuntimeError(f"JVM exited while waiting for {description}")
        try:
            value = check()
            if value:
                return value
        except HTTPError as exc:
            if exc.code != 404:
                raise
        except (URLError, TimeoutError, ConnectionError):
            pass
        time.sleep(0.25)
    raise TimeoutError(description)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--attach", action="store_true", help="load the agent into the running sample JVM")
    parser.add_argument("--tls", action="store_true", help="exercise verified gRPC TLS using a temporary OpenSSL certificate")
    args = parser.parse_args()
    if not (SERVER.is_file() and AGENT.is_file()):
        raise SystemExit("Build the distribution first with mvn clean verify")
    with socket.socket() as http, socket.socket() as grpc:
        http.bind(("127.0.0.1", 0))
        grpc.bind(("127.0.0.1", 0))
        http_port, grpc_port = http.getsockname()[1], grpc.getsockname()[1]
    base = f"http://127.0.0.1:{http_port}/api/apps/demo/instances"
    admin = secrets.token_hex(24)
    token = secrets.token_hex(24)
    env = {k: v for k, v in os.environ.items() if not k.startswith("JVMSCOPE_")}

    def read(suffix="", credential=admin):
        request = Request(base + suffix, headers={"Authorization": "Bearer " + credential})
        with urlopen(request, timeout=3) as response:
            return json.load(response)

    with tempfile.TemporaryDirectory(prefix="jvmscope-") as directory:
        temp = Path(directory)
        try:
            with ExitStack() as stack:
                server_env = dict(env, JVMSCOPE_APPS_DEMO=sha256(token.encode()).hexdigest(),
                    JVMSCOPE_ADMIN_TOKEN=admin, JVMSCOPE_DATA_DIR=directory,
                    JVMSCOPE_GRPC_PORT=str(grpc_port))
                host = "127.0.0.1"
                if args.tls:
                    host = "localhost"
                    cert, key = temp / "cert.pem", temp / "key.pem"
                    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes",
                                    "-subj", "/CN=localhost", "-addext", "subjectAltName=DNS:localhost",
                                    "-days", "1", "-keyout", str(key), "-out", str(cert)],
                                   check=True, stdout=subprocess.DEVNULL, stderr=subprocess.PIPE)
                    server_env.update(JVMSCOPE_GRPC_TLS_CERT=str(cert), JVMSCOPE_GRPC_TLS_KEY=str(key))
                server = start(stack, temp / "server.log", server_env, "--enable-native-access=ALL-UNNAMED",
                    "-jar", str(SERVER), f"--server.port={http_port}", "--server.address=127.0.0.1",
                    "--jvmscope.report-interval-sec=1")
                wait_for([server], lambda: read() == [], "empty application registry")
                try:
                    read(credential=token)
                except HTTPError as exc:
                    assert exc.code in (401, 403), exc.code
                else:
                    raise AssertionError("Ingest token granted administrative read access")

                source = temp / "Sample.java"
                source.write_text("class Sample { public static void main(String[] args) throws "
                                  'Exception { System.out.println("ready"); Thread.sleep(120000); } }', encoding="ascii")
                subprocess.run(["javac", "--release", "8", "-d", directory, str(source)], check=True)
                options = f"server={host}:{grpc_port};app=untrusted;instance=sample"
                if args.tls:
                    options += f";tls=true;tls_ca={cert}"
                startup = [] if args.attach else [f"-javaagent:{AGENT}={options}"]
                agent = start(stack, temp / "agent.log", dict(env, JVMSCOPE_TOKEN=token), *startup,
                    "-cp", directory, "Sample", java=os.environ.get("SMOKE_AGENT_JAVA", "java"))
                if args.attach:
                    wait_for([agent], lambda: b"ready" in (temp / "agent.log").read_bytes(), "sample JVM startup")
                    tool_java = os.environ.get("SMOKE_ATTACH_JAVA", os.environ.get("SMOKE_AGENT_JAVA", "java"))
                    subprocess.run([tool_java, "-jar", str(AGENT.with_name("jvmscope-attach.jar")),
                                    str(agent.pid), options], check=True, timeout=45)
                instances = wait_for([server, agent], read, "agent registration")
                assert instances[0]["instanceId"] == "sample", instances
                def periodic_samples():
                    samples = read("/sample/jvm")
                    return samples if len({p["timestampMs"] for p in samples}) >= 2 else None

                points = wait_for([server, agent], periodic_samples, "two periodic JVM samples")
                assert points[0]["heapUsed"] > 0 and points[0]["threadsLive"] > 0, points[0]
                if args.tls:
                    negative = {
                        "wrong-host": options.replace("server=localhost:", "server=127.0.0.1:"),
                        "untrusted-ca": options.split(";tls_ca=", 1)[0],
                    }
                    for name, wrong in negative.items():
                        log = temp / (name + ".log")
                        rejected = start(stack, log, dict(env, JVMSCOPE_TOKEN=token),
                                         f"-javaagent:{AGENT}={wrong.replace('instance=sample', 'instance=' + name)}",
                                         "-cp", directory, "Sample", java=os.environ.get("SMOKE_AGENT_JAVA", "java"))
                        wait_for([server, rejected], lambda: b"report retry" in log.read_bytes(), name + " rejection")
                        assert all(row["instanceId"] != name for row in read())
            database = temp / "apps/demo.db"
            with closing(sqlite3.connect(database.as_uri() + "?mode=ro", uri=True)) as db:
                count = db.execute("SELECT count(*) FROM jvm_metrics WHERE instance_id = ?",
                                   ("sample",)).fetchone()[0]
                assert count >= 2, count
            print("PASS: agent registration, token isolation, periodic reporting and SQLite persistence"
                  + (", trusted CA, hostname and untrusted certificate rejection" if args.tls else ""))
        except Exception:
            for log in sorted(temp.glob("*.log")):
                print(log.name, log.read_text(errors="replace")[-5000:]
                      .replace(token, "[redacted]").replace(admin, "[redacted]"))
            raise


if __name__ == "__main__":
    main()
