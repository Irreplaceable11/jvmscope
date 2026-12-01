"""Run after packaging with a full JDK 21+. SMOKE_ATTACH_JAVA can select the java executable."""
from contextlib import contextmanager
import os
from pathlib import Path
from queue import Queue
import subprocess
import sys
import tempfile
from threading import Thread


HERE = Path(__file__).resolve().parent
DIST = HERE / "target/jvmscope-agent"
TOOL = DIST / "jvmscope-attach.jar"
AGENT = DIST / "jvmscope-agent.jar"
JAVA = os.environ.get("SMOKE_ATTACH_JAVA", "java")
ENV = {k: v for k, v in os.environ.items() if not k.startswith("JVMSCOPE_")}
OPTIONS = "server=127.0.0.1:1;app=smoke;token=unused"


@contextmanager
def target(classes, *flags):
    with tempfile.TemporaryFile() as errors, subprocess.Popen(
        [JAVA, *flags, "-cp", classes, "AttachSmoke"],
        stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=errors, env=ENV, text=True
    ) as host:
        lines = Queue()
        def read():
            for line in host.stdout:
                lines.put(line.rstrip())
        Thread(target=read, daemon=True).start()
        try:
            assert lines.get(timeout=15) == "ready"
            def state():
                host.stdin.write("state\n")
                host.stdin.flush()
                return lines.get(timeout=10)
            yield host.pid, state
        finally:
            host.terminate()
            try:
                host.wait(timeout=5)
            except subprocess.TimeoutExpired:
                host.kill()
                host.wait()
            if sys.exc_info()[0] is not None:
                errors.seek(0)
                print(errors.read()[-5000:].decode(errors="replace"), file=sys.stderr)


def attach(pid, options, expected):
    completed = subprocess.run([JAVA, "-jar", TOOL, str(pid), options], env=ENV, text=True,
                               capture_output=True, timeout=45)
    assert completed.returncode == expected, (completed.returncode, completed.stdout, completed.stderr)
    return completed.stderr.strip()


def verify():
    with tempfile.TemporaryDirectory() as classes:
        subprocess.run(["javac", "--release", "8", "-d", classes,
                        HERE / "src/test/java/AttachSmoke.java", HERE / "src/test/java/org/postgresql/jdbc/PgStatement.java"], check=True)
        with target(classes, "-XX:+EnableDynamicAgentLoading", f"-javaagent:{AGENT}=app=incomplete") as (pid, state):
            assert state() == "absent 0"
            attach(pid, "app=incomplete", 1)
            assert state() == "absent 0"
            attach(pid, OPTIONS, 0)
            installed = state()
            assert installed.startswith("active ") and installed.endswith(" 1"), installed
            attach(pid, OPTIONS, 0)
            assert state() == installed
        with target(classes, "-XX:+EnableDynamicAgentLoading", f"-javaagent:{AGENT}={OPTIONS}") as (pid, state):
            installed = state()
            assert installed.startswith("active ") and installed.endswith(" 1"), installed
            attach(pid, OPTIONS, 0)
            assert state() == installed
        with target(classes, "-XX:-EnableDynamicAgentLoading") as (pid, state):
            error = attach(pid, OPTIONS, 1)
            assert error, "Attach rejection should include a diagnostic"
            print(error)
            assert state() == "absent 0"
        with target(classes, "-XX:+EnableDynamicAgentLoading", "-Dfixture.incompatible=true") as (pid, state):
            attach(pid, OPTIONS, 1)
            assert state() == "inactive 0"
            attach(pid, OPTIONS + ";plugin.postgresql.enabled=false", 0)
            installed = state()
            assert installed.startswith("active ") and installed.endswith(" 1"), installed
    print("PASS: installation retry, idempotence, disabled dynamic loading and transformation failure recovery")


if __name__ == "__main__":
    verify()
