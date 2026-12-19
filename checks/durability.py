"""独立工作台的本机持久化验证。默认覆盖四种故障或审批路径。
只操作本次创建的临时数据库和子进程。HTTP 仅访问本机随机端口，不跟随外部代理。
"""
import argparse, csv, datetime, hashlib, http.client, json, os, re, shutil, subprocess, tempfile, time
from pathlib import Path

HERE = Path(__file__).resolve().parents[1]
parser = argparse.ArgumentParser()
parser.add_argument("--jdk", type=Path)
parser.add_argument("--rounds", type=int, default=4)
parser.add_argument("--interval", type=int, default=1)
parser.add_argument("--logs", type=Path, default=HERE/"reports")
opt = parser.parse_args()
if not 1<=opt.rounds<=450 or opt.interval<1: raise SystemExit("轮数 1 到 450，间隔至少 1 秒")
java = str(opt.jdk.resolve()/"bin"/("java.exe" if os.name=="nt" else "java")) if opt.jdk else shutil.which("java")
if not java: raise SystemExit("需要 JDK 21")
opt.logs.mkdir(exist_ok=True, parents=True)
def stamp():return datetime.datetime.now().astimezone().isoformat(timespec="seconds")
tag=datetime.datetime.now().strftime("%Y%m%d-%H%M%S")
file=opt.logs/("durability-"+tag+".csv")
meta=file.with_suffix(".json")
def verify(ok,msg):
    if not ok:raise RuntimeError(msg)
def digest(f):return hashlib.sha256(f.read_bytes()).hexdigest()
def run(tmp):
    env=os.environ.copy()
    for k in ["JAVA_TOOL_OPTIONS","_JAVA_OPTIONS","JDK_JAVA_OPTIONS"]:env.pop(k,None)
    for folder in ["standalone/app","web"]:shutil.copytree(HERE/folder,tmp/folder)
    jar=tmp/"standalone/app/taskpilot.jar"
    info=dict(start=stamp(),expected=opt.rounds,interval=opt.interval,jar=digest(jar),
              web={p.name:digest(p) for p in (tmp/"web").iterdir() if p.is_file()},
              completed=0,restarts=0,correct=0,rows=0,phase="running")
    begin=time.monotonic()
    def save():
        info.update(checked=stamp(),elapsed_s=round(time.monotonic()-begin,2))
        target=meta.with_suffix(".pending")
        target.write_text(json.dumps(info,ensure_ascii=False,indent=2),encoding="utf-8")
        target.replace(meta)
    def start():
        nonlocal p,port
        p=subprocess.Popen([java,"-XX:+UseSerialGC","-Dfile.encoding=UTF-8","-Dstdout.encoding=UTF-8","-Dtaskpilot.data.dir="+str(tmp/"store"),
                            "-Xmx180m","-jar",str(jar),"--port","0"],cwd=tmp,env=env,
                            stdout=subprocess.PIPE,stderr=subprocess.STDOUT,creationflags=getattr(subprocess,"CREATE_NO_WINDOW",0))
        for _ in range(9):
            line=p.stdout.readline()
            match=re.search(rb'http://127\.0\.0\.1:(\d+)/',line)
            if match:port=int(match[1]);return
            if p.poll() is not None:break
        raise RuntimeError("测试服务未启动，请检查 Java 21 与随包依赖")
    def end():
        if p and p.poll() is None:
            p.terminate()
            p.wait(timeout=15)
        if p and p.stdout:p.stdout.close()
    def call(path,**body):
        con=http.client.HTTPConnection("127.0.0.1",port,timeout=10)
        try:
            if path=="state":con.request("GET","/api/state")
            else:con.request("POST","/api/"+path,json.dumps(body).encode(),{"Content-Type":"application/json","Origin":f"http://127.0.0.1:{port}"})
            r=con.getresponse()
            data=json.loads(r.read())
            verify(r.status==200,"HTTP "+str(r.status)+" "+path)
            return data
        finally:con.close()
    p=None;port=None
    save()
    print("验证日志",file,flush=True)
    with file.open("x",encoding="utf-8-sig",newline="") as f:
        w=csv.writer(f);w.writerow(["round","time","scenario","restarted","expected_total","observed_total","status","elapsed_ms"]);f.flush()
        try:
            start()
            expected=0
            prev=None
            for i in range(opt.rounds):
                time.sleep(max(0,begin+opt.interval*i-time.monotonic()))
                check=time.perf_counter()
                if prev:
                    s=call("state")
                    verify((s["task"],s["entry"]["state"],s["tickets"])==prev,"轮间持久化异常")
                task=call("task")["task"]
                s=call("chat",task=task,text="给 IT 建一张 demo-42 工单")
                verify(s["entry"]["state"]=="PENDING","未进入待确认")
                args=dict(task=task,id=s["entry"]["id"])
                kind=["lost-reply","role-revoked","cancel","confirm-repeat"][i%4]
                restart=(i%20==0)
                if kind=="cancel":
                    call("cancel",**args)
                    expected_state="CANCELLED"
                elif kind=="role-revoked":
                    call("role",role="readonly")
                    s=call("confirm",**args)
                    verify(s["result"]=="DENIED" and s["tickets"]==expected,"撤权控制异常")
                    call("role",role="operator")
                    call("cancel",**args)
                    expected_state="CANCELLED"
                else:
                    lost=kind=="lost-reply"
                    s=call("confirm",loseReply=lost,**args);expected+=1
                    if lost:
                        verify(s["entry"]["state"]=="UNKNOWN" and s["tickets"]==expected,"提交状态异常")
                        if restart:
                            end();start();info["restarts"]+=1
                            verify(call("state")["entry"]["state"]=="UNKNOWN","重启后缺少记录")
                        s=call("resume",canLookup=False,**args)
                        verify(s["result"]=="NEEDS_REVIEW","不可查时未暂停")
                        s=call("resume",canLookup=True,**args)
                    verify(s["entry"]["state"]=="DONE","未取回回执")
                    replay=call("confirm",**args)
                    verify(replay["entry"]["receipt"]==s["entry"]["receipt"],"重复确认回执不一致")
                    expected_state="DONE"
                s=call("state")
                prev=(task,expected_state,expected)
                verify((s["task"],s["entry"]["state"],s["tickets"])==prev,"记录数量异常")
                w.writerow([i+1,stamp(),kind,int(restart),expected,s["tickets"],"PASS",round(1000*(time.perf_counter()-check),1)])
                f.flush()
                info.update(completed=i+1,correct=i+1,rows=expected)
                save()
            info.update(phase="passed")
        except BaseException as err:
            info.update(phase="stopped",reason=type(err).__name__)
            raise
        finally:
            end()
            save()
            print(info,flush=True)
with tempfile.TemporaryDirectory(prefix="TaskPilotCheck-") as tmp:run(Path(tmp))
