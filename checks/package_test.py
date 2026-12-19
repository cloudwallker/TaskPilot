"""Run the Maven artifact in an empty directory, with the project tree out of reach."""
import argparse
import hashlib
import shutil
import tempfile
from http.client import HTTPConnection
from pathlib import Path
from zipfile import ZipFile

from planner_eval import ROOT, api, check, runtime, server


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jdk", type=Path)
    args = parser.parse_args()
    java, env, _ = runtime(args.jdk)
    original = ROOT / "target/taskpilot.jar"
    with tempfile.TemporaryDirectory(prefix="taskpilot-smoke-") as work:
        jar = Path(work) / original.name
        shutil.copyfile(original, jar)
        with ZipFile(jar) as archive:
            names = set(archive.namelist())
            check("web/index.html" in names, "missing embedded UI")
            check(not any(n.startswith("dev/taskpilot/") and n.endswith(("Test.class","Demo.class"))
                          for n in names), "test or demo leaked into the runtime")
        with server(java, env, jar, False, external_web=False) as port:
            for resource in ("index.html", "app.js", "style.css", "agent.html", "agent.js", "agent.css"):
                connection = HTTPConnection("127.0.0.1", port, timeout=5)
                try:
                    connection.request("GET", "/" + resource)
                    response = connection.getresponse()
                    check(response.status == 200 and response.read() == (ROOT / "web" / resource).read_bytes(),
                          "packaged UI differs from " + resource)
                finally:
                    connection.close()
            state = api(port, "state")
            response = api(port, "chat", task=state["task"], text="给 IT 建一张 demo-12 工单")
            check(response["entry"]["state"] == "PENDING" and response["attempts"] == 0,
                  "package smoke check failed")
        print("PASS: runnable JAR, embedded UI and approval gate", hashlib.sha256(jar.read_bytes()).hexdigest())


if __name__ == "__main__":
    main()
