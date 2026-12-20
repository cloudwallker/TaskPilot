"""使用 JDK 21 与校验过的本地依赖，离线构建 TaskPilot。"""

import argparse
import hashlib
import os
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
from xml.etree import ElementTree as ET


BASE = Path(__file__).resolve().parent
STANDALONE = BASE / "standalone"
APP = STANDALONE / "app"
LOCK = STANDALONE / "dependencies.sha256"
EXE = ".exe" if os.name == "nt" else ""
OPTS = ["-Xms16m", "-Xmx224m", "-XX:+UseSerialGC", "-Dfile.encoding=UTF-8", "-Dstdout.encoding=UTF-8", "-Dstderr.encoding=UTF-8"]
ENV = os.environ.copy()
for key in ("JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS", "JDK_JAVAC_OPTIONS", "_JAVA_OPTIONS", "CLASSPATH"):
    ENV.pop(key, None)


def find_jdk(specified):
    if specified:
        homes = [specified]
    else:
        homes = [Path(ENV[k]) for k in ("JAVA_HOME", "JDK_HOME") if ENV.get(k)]
        javac = shutil.which("javac")
        if javac:
            homes.append(Path(javac).resolve().parent.parent)
        for folder in (Path.home() / ".jdks", Path(ENV.get("ProgramFiles", "C:/Program Files")) / "Java"):
            if folder.is_dir():
                homes.extend(sorted(folder.glob("*21*")))
    for home in homes:
        home = home.expanduser().resolve()
        tools = [home / "bin" / (name + EXE) for name in ("java", "javac", "jar")]
        if not all(p.is_file() for p in tools):
            continue
        proc = subprocess.run([tools[1], "-J-XX:+UseSerialGC", "-J-Xmx96m", "-version"], env=ENV, capture_output=True)
        match = re.search(rb"javac (\d+)", proc.stdout + proc.stderr)
        if proc.returncode == 0 and match and int(match[1]) >= 21:
            return tools
    raise SystemExit("需要 JDK 21 或更高版本。请设置 JAVA_HOME 或传入 --jdk 目录。")


def stage_libraries(repo, output):
    hashes = {}
    for line in LOCK.read_text("ascii").splitlines():
        digest, name = line.split()
        hashes[name] = digest
    root = ET.parse(BASE / "pom.xml").getroot()
    output.mkdir()
    files = []
    for dep in root.findall("{*}dependencies/{*}dependency"):
        if dep.findtext("{*}scope") == "test":
            continue
        group, name, version = (dep.findtext("{*}" + k) for k in ("groupId", "artifactId", "version"))
        jar = f"{name}-{version}.jar"
        target = output / jar
        source = APP / "lib" / jar
        if not source.is_file():
            source = repo / group.replace(".", "/") / name / version / jar
        if not source.is_file():
            raise SystemExit(f"缺少 {jar}，请先运行 mvn compile 或使用 --m2 指定本地 Maven 仓库。")
        shutil.copyfile(source, target)
        if hashes.get(jar) != hashlib.sha256(target.read_bytes()).hexdigest():
            raise SystemExit(f"{jar} 校验失败，请核对 standalone/dependencies.sha256。")
        files.append(target)
    if not files or len(files) != len(hashes):
        raise SystemExit("pom.xml 依赖与独立版校验清单不一致。")
    return files


def run(cmd, cwd):
    result = subprocess.run(cmd, cwd=cwd, env=ENV)
    if result.returncode:
        raise SystemExit(result.returncode)


def build(options):
    java, javac, jar = find_jdk(options.jdk)
    sources = sorted((BASE / "src/main/java").rglob("*.java"))
    if not any(p.name == "AgentServer.java" for p in sources):
        raise SystemExit("应用源文件不完整，缺少 AgentServer.java。")
    APP.mkdir(parents=True, exist_ok=True)
    with tempfile.TemporaryDirectory(prefix=".build-", dir=STANDALONE) as work:
        tmp = Path(work)
        classes = tmp / "classes"
        classes.mkdir()
        libs = stage_libraries(options.m2, tmp / "lib")
        cp = os.pathsep.join(map(str, libs))
        print(f"正在编译 {len(sources)} 个源文件，使用 {len(libs)} 个已核验的离线依赖。", flush=True)
        run([javac, *("-J" + opt for opt in OPTS), "--release", "21", "-encoding", "UTF-8",
             "-proc:none", "-sourcepath", classes, "-cp", cp, "-d", classes, *sources], tmp)
        shutil.copytree(BASE / "src/main/resources", classes, dirs_exist_ok=True)
        (classes / "web").mkdir()
        for name in ("app.js", "index.html", "style.css", "agent.html", "agent.js", "agent.css"):
            shutil.copyfile(BASE / "web" / name, classes / "web" / name)
        manifest = tmp / "MANIFEST.MF"
        manifest.write_text("Manifest-Version: 1.0\nMain-Class: dev.taskpilot.Workbench\nClass-Path: "
                            + " ".join("lib/" + f.name for f in libs) + "\n\n", encoding="ascii")
        archive = tmp / "taskpilot.jar"
        run([jar, "-J-XX:+UseSerialGC", "-J-Xmx128m", "--create", "--file", archive, "--manifest", manifest,
             "--date=2026-12-19T00:00:00Z", "-C", classes, "."], tmp)
        run([java, *OPTS, "-jar", archive, "--help"], tmp)
        if options.test:
            tests = sorted(p for p in (BASE / "src/test/java").rglob("*.java")
                           if p.name != "MavenSuiteTest.java")
            test_classes = tmp / "tests"
            test_classes.mkdir()
            run([javac, *("-J" + opt for opt in OPTS), "--release", "21", "-encoding", "UTF-8",
                 "-proc:none", "-sourcepath", test_classes, "-cp", archive, "-d", test_classes, *tests], tmp)
            for entry in ("AgentTest", "AgentLoopTest", "WorkspaceTest", "ConversationTest", "RecoveryTest", "ScheduleReplay", "SessionTest", "AgentRouteTest", "AgentPlannerTest", "AgentServerTest"):
                if not (test_classes / "dev/taskpilot" / (entry + ".class")).is_file():
                    raise SystemExit(f"缺少 {entry}，无法完成回归测试。")
                print("正在测试 " + entry, flush=True)
                run([java, "-ea", *OPTS, "-Dtaskpilot.query.dir=" + str(BASE / "queries"),
                     "-Dtaskpilot.web.dir=" + str(BASE / "web"), "-Dtaskpilot.data.dir=" + str(tmp / "test-data"),
                     "-cp", os.pathsep.join(map(str, [archive, test_classes])), "dev.taskpilot." + entry], tmp)
        # 保留已核验的同名库，只补齐缺失项。通过所选检查后再替换旧应用。
        (APP / "lib").mkdir(exist_ok=True)
        for f in libs:
            destination = APP / "lib" / f.name
            if not destination.exists():
                f.replace(destination)
        archive.replace(APP / archive.name)
    print("已生成 standalone/app/taskpilot.jar，可双击 运行工作台.cmd。")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--jdk", type=Path, help="JDK 21+ 所在目录")
    parser.add_argument("--m2", type=Path, default=Path.home() / ".m2/repository",
                        help="只在随包依赖缺失时使用的本地 Maven 仓库")
    parser.add_argument("--test", action="store_true", help="重建后执行离线回归测试")
    build(parser.parse_args())
