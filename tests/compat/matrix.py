"""Run the real Servlet, connection pool and ORM compatibility matrix against a disposable PostgreSQL database."""
import argparse
from contextlib import ExitStack
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import sys
import tempfile
from urllib.parse import urlencode
from urllib.request import Request, urlopen

HERE = Path(__file__).resolve().parent
sys.path.insert(0, str(HERE.parent))
from smoke import AGENT, SERVER, start, wait_for
from hashlib import sha256

VERSIONS = {
    "2.7.18": ("tomcat", "jetty", "undertow"),
    "3.4.5": ("tomcat", "jetty", "undertow"),
    "4.0.6": ("tomcat", "jetty"),
}


def port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def build(boot, container, skip):
    jar = HERE / f"target/{boot}-{container}/compat-{boot}-{container}.jar"
    if not skip:
        starter = "spring-boot-starter-webmvc" if boot.startswith("4.") else "spring-boot-starter-web"
        group = "org.hibernate" if boot.startswith("2.") else "org.hibernate.orm"
        mvn = shutil.which("mvn") or shutil.which("mvn.cmd")
        if not mvn:
            raise RuntimeError("Maven not found")
        subprocess.run([mvn, "-B", "-ntp", "-f", str(HERE / "pom.xml"), "package", f"-Dboot.version={boot}",
                        f"-Dweb.starter={starter}", f"-Dcontainer={container}", f"-Dhibernate.group={group}"], check=True)
    if not jar.is_file():
        raise FileNotFoundError(jar)
    return jar


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--boot", choices=VERSIONS)
    parser.add_argument("--container", choices=("tomcat", "jetty", "undertow"))
    parser.add_argument("--mode", choices=("startup", "attach", "both"), default="both")
    parser.add_argument("--no-build", action="store_true")
    args = parser.parse_args()
    cases = [(boot, container) for boot, containers in VERSIONS.items() for container in containers
             if (not args.boot or boot == args.boot) and (not args.container or container == args.container)]
    if not cases:
        parser.error("This Spring Boot version does not provide the selected embedded container.")
    if not os.environ.get("SMOKE_JDBC_URL", "").startswith("jdbc:postgresql:"):
        parser.error("Set SMOKE_JDBC_URL to a disposable PostgreSQL JDBC URL.")
    builds = [(boot, container, build(boot, container, args.no_build)) for boot, container in cases]
    java = os.environ.get("COMPAT_JAVA", "java")
    env = {k: v for k, v in os.environ.items() if not k.startswith("JVMSCOPE_")}
    env.setdefault("SMOKE_DB_USER", "postgres")
    env.setdefault("SMOKE_DB_PASSWORD", "")
    token, admin = secrets.token_hex(24), secrets.token_hex(24)
    grpc, http = port(), port()
    api = f"http://127.0.0.1:{http}/api/apps/demo"

    def query(path, changes=None):
        request = Request(api + path, headers={"Authorization": "Bearer " + admin,
                          "Content-Type": "application/json"}, method="PUT" if changes is not None else "GET",
                          data=None if changes is None else json.dumps(changes).encode())
        with urlopen(request, timeout=5) as reply:
            return json.load(reply)

    with tempfile.TemporaryDirectory(prefix="jvmscope-compat-") as directory, ExitStack() as stack:
        temp = Path(directory)
        server = start(stack, temp / "server.log", dict(env, JVMSCOPE_APPS_DEMO=sha256(token.encode()).hexdigest(),
                       JVMSCOPE_ADMIN_TOKEN=admin, JVMSCOPE_DATA_DIR=directory, JVMSCOPE_GRPC_PORT=str(grpc)),
                       "--enable-native-access=ALL-UNNAMED", "-jar", str(SERVER), "--server.address=127.0.0.1",
                       f"--server.port={http}", "--jvmscope.report-interval-sec=1")
        wait_for([server], lambda: query("/config"), "server startup")
        query("/config", {"requestSampleRate": 1, "sqlMode": "TEMPLATE"})
        modes = ("startup", "attach") if args.mode == "both" else (args.mode,)
        for boot, container, jar in builds:
            for mode in modes:
                instance = f"boot-{boot}-{container}-{mode}"
                app_port = port()
                origin = f"http://127.0.0.1:{app_port}"
                options = f"app=demo;instance={instance};server=127.0.0.1:{grpc}"
                startup = [f"-javaagent:{AGENT}={options}"] if mode == "startup" else []
                log = temp / f"{instance}.log"
                with ExitStack() as app:
                    process = start(app, log, dict(env, JVMSCOPE_TOKEN=token), *startup, "-jar", str(jar),
                                    f"--server.port={app_port}", "--server.address=127.0.0.1", java=java)
                    def get(path):
                        with urlopen(origin + path, timeout=8) as reply:
                            return reply.read().decode()
                    try:
                        wait_for([server, process], lambda: get("/health") == "ready", instance + " startup")
                        startup_lines = log.read_text(errors="replace").lower().splitlines()
                        assert any(container in line and "started" in line and "port" in line
                                   for line in startup_lines), f"Expected embedded {container} to start"
                        if mode == "attach":
                            assert get("/probe/hikari/jdbc/7") == "7"
                            subprocess.run([java, "-jar", str(AGENT.with_name("jvmscope-attach.jar")),
                                            str(process.pid), options], check=True, timeout=60)
                        wait_for([server, process], lambda: query(f"/instances/{instance}/jvm"), "registered " + instance)
                        expected = {}
                        for pool in ("hikari", "druid", "dbcp2", "direct"):
                            for access in ("jdbc", "mybatis", "hibernate"):
                                value = 301 + len(expected)
                                uri = f"/probe/{pool}/{access}/{value}"
                                assert get(uri) == str(value), (instance, uri)
                                expected[uri] = {"pool": pool, "access": access, "value": str(value)}
                        def recorded():
                            rows = query("/requests?" + urlencode({"keyword": "/probe/", "limit": 200}))
                            found = {r["uri"]: r for r in rows if r["instanceId"] == instance}
                            return found if expected.keys() <= found.keys() else None
                        rows = wait_for([server, process], recorded, instance + " request traces")
                        for uri, params in expected.items():
                            detail = query(f"/requests/{instance}/{rows[uri]['traceId']}")
                            assert detail["route"] == "/probe/{pool}/{access}/{value}", (instance, detail)
                            assert detail["pathParams"] == params and detail["status"] == 200, (instance, detail)
                            statements = [s for s in detail["sqls"] if s["dbType"] == "postgresql"
                                          and "cast(" in s["sqlTemplate"].lower() and not s["error"]]
                            assert len(statements) == 1, (instance, uri, detail["sqls"])
                        print(f"PASS {instance}: all 12 pool/access pairs with request and SQL attribution", flush=True)
                    except Exception:
                        tail = log.read_text(errors="replace")[-8000:]
                        for secret in (token, admin, env.get("SMOKE_DB_PASSWORD")):
                            if secret:
                                tail = tail.replace(secret, "[redacted]")
                        print(tail)
                        raise


if __name__ == "__main__":
    main()
