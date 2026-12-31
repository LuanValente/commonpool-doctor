import json
import re
import subprocess
import sys
import time
from collections import Counter, defaultdict
from pathlib import Path

# Avaliacao cega da Fase 5. Le APENAS os pacotes em artifacts/phase5/packages.
# Nao le expected/scenarios.json nem expected/phase5-key.json.
ROOT = Path(__file__).resolve().parents[4]
M3 = ROOT / "reports" / "validation" / "phase-m3"
PKG_ROOT = M3 / "artifacts" / "phase5" / "packages"
OUT = M3 / "artifacts" / "phase5" / "answers.json"
JDK = Path(r"C:\Program Files\Eclipse Adoptium\jdk-21.0.13.10002-hotspot")
JAVA = str(JDK / "bin" / "java.exe")
JFR = str(JDK / "bin" / "jfr.exe")
CLI = str(ROOT / "cli" / "target" / "commonpool-doctor-cli-0.3.0-SNAPSHOT.jar")

WORKER_RE = re.compile(r"^ForkJoinPool\.commonPool-worker-(\d+)$")
JFR_EVENTS = "ThreadSleep,ThreadPark,JavaMonitorEnter,JavaMonitorWait,SocketRead,SocketWrite,FileRead,FileWrite"

def is_jdk(cls):
    return cls.startswith(("java.", "javax.", "jdk.", "sun.", "com.sun."))

def is_agent(cls):
    return cls.startswith("dev.commonpooldoctor.agent") or cls.startswith("dev.commonpooldoctor.bootstrap")

def is_app(cls):
    return not is_jdk(cls) and not is_agent(cls)

def simple_cls(cls):
    return cls.split("/")[0].split(".")[-1]

def split_frame_name(full):
    """Recebe class.method (sem arquivo/linha) e devolve (class, method)."""
    full = full.replace("/", ".")
    if "." not in full:
        return full, "?"
    cls, method = full.rsplit(".", 1)
    return cls, method

def norm_frame(sig):
    """dev.x.Foo.bar(Foo.java:12) -> Foo.bar"""
    name = sig.split("(")[0]
    cls, method = split_frame_name(name)
    return simple_cls(cls) + "." + method

def parse_duration_ms(value):
    if not value:
        return 0.0
    m = re.match(r"PT(?:(\d+)H)?(?:(\d+)M)?([0-9.]+)S", value)
    if not m:
        return 0.0
    h, mi, s = m.groups()
    return (int(h or 0) * 3600 + int(mi or 0) * 60 + float(s)) * 1000.0

def jfr_frames(values):
    st = values.get("stackTrace") or {}
    out = []
    for fr in st.get("frames") or []:
        meth = fr.get("method") or {}
        typ = meth.get("type") or {}
        cls = (typ.get("name") or "").replace("/", ".")
        name = meth.get("name") or "?"
        out.append((cls, name))
    return out

def app_frames(frames):
    out = []
    for cls, name in frames:
        if is_app(cls):
            out.append(simple_cls(cls) + "." + name)
    return out

def analyze_jfr(jfr_path):
    t0 = time.time()
    proc = subprocess.run(
        [JFR, "print", "--json", "--stack-depth", "32", "--events", JFR_EVENTS, str(jfr_path)],
        capture_output=True, text=True, encoding="utf-8", errors="replace")
    elapsed = round((time.time() - t0) * 1000)
    if proc.returncode != 0:
        return {"error": proc.stderr[-500:], "analysisMs": elapsed}
    data = json.loads(proc.stdout)
    events = data["recording"]["events"]
    all_workers = set()
    blocked_workers = set()
    agg = defaultdict(lambda: {"events": 0, "ms": 0.0, "workers": set()})
    total_ms = 0.0
    total_events = 0
    for e in events:
        v = e.get("values") or {}
        th = (v.get("eventThread") or {}).get("javaName") or ""
        if not WORKER_RE.match(th):
            continue
        all_workers.add(th)
        dur = parse_duration_ms(v.get("duration"))
        if dur < 10.0:
            continue
        frames = jfr_frames(v)
        types = e["type"].split(".")[-1]
        is_idle = any(name == "awaitWork" for _, name in frames)
        if is_idle:
            continue
        is_socket = types in ("SocketRead", "SocketWrite") or any(
            ("SocketInputStream" in cls and name == "read") or
            ("SocketDispatcher" in cls and name == "read0") or
            ("NioSocketImpl" in cls and name == "read")
            for cls, name in frames)
        apps = app_frames(frames)
        if not apps:
            continue
        if is_socket:
            method = "SocketInputStream.read / " + apps[0]
            caller = apps[0]
        else:
            method = apps[0]
            caller = apps[1] if len(apps) > 1 else "-"
        key = (method, caller)
        agg[key]["events"] += 1
        agg[key]["ms"] += dur
        agg[key]["workers"].add(th)
        blocked_workers.add(th)
        total_ms += dur
        total_events += 1
    if not blocked_workers:
        return {"method": "nenhum", "caller": "-", "endpoint": "-", "workersBlocked": "nenhum",
                "verdict": "PASS", "blockedMs": 0, "events": 0, "workersSeen": len(all_workers),
                "analysisMs": elapsed, "note": "JFR JDK blocking events >= 10ms em workers do commonPool"}
    key = max(agg.keys(), key=lambda k: (agg[k]["ms"], agg[k]["events"]))
    nb = len(blocked_workers)
    tw = max(len(all_workers), nb)
    wb = "todo o parallelism (%d/%d)" % (nb, tw) if nb >= tw else "parcial (%d/%d)" % (nb, tw)
    return {"method": key[0], "caller": key[1], "endpoint": "-", "workersBlocked": wb,
            "verdict": "FAIL", "blockedMs": round(total_ms), "events": total_events,
            "workersSeen": len(all_workers), "analysisMs": elapsed,
            "note": "JFR JDK blocking events >= 10ms em workers do commonPool (sem eventos custom do agente)"}

def parse_dump_frames(lines_between):
    frames = []
    for line in lines_between:
        s = line.strip()
        if not s.startswith("at "):
            continue
        token = s[3:].strip().split("(")[0]
        cls, name = split_frame_name(token)
        frames.append((cls, name))
    return frames

def parse_thread_dump(path):
    lines = path.read_text(encoding="utf-8", errors="replace").splitlines()
    threads = []
    i = 0
    while i < len(lines):
        m = re.match(r'^"([^"]+)"', lines[i])
        if not m:
            i += 1
            continue
        name = m.group(1)
        state = ""
        body = []
        j = i + 1
        while j < len(lines) and not lines[j].startswith('"'):
            s = lines[j].strip()
            if s.startswith("java.lang.Thread.State:"):
                state = s.split(":", 1)[1].strip()
            elif s.startswith("at "):
                body.append(lines[j])
            j += 1
        threads.append((name, state, parse_dump_frames(body)))
        i = j
    return threads

def analyze_thread_dumps(case_dir):
    t0 = time.time()
    dumps = sorted(case_dir.glob("thread-dump-*.txt"))
    agg = defaultdict(lambda: {"snapshots": 0, "workers": set()})
    max_blocked = 0
    max_workers = 0
    for dump in dumps:
        threads = parse_thread_dump(dump)
        workers = [(n, s, f) for n, s, f in threads if WORKER_RE.match(n)]
        max_workers = max(max_workers, len({n for n, _, _ in workers}))
        blocked_here = []
        for name, state, frames in workers:
            is_idle = any(name_ == "awaitWork" for _, name_ in frames)
            if is_idle:
                continue
            apps = []
            for cls, name_ in frames:
                if is_agent(cls) or is_jdk(cls):
                    continue
                apps.append(simple_cls(cls) + "." + name_)
            is_socket = any(
                ("SocketInputStream" in cls and name_ == "read") or
                ("SocketDispatcher" in cls and name_ == "read0") or
                ("NioSocketImpl" in cls and name_ == "read")
                for cls, name_ in frames)
            is_monitor = state.startswith("BLOCKED")
            is_sleep = any(cls == "java.lang.Thread" and name_ in ("sleep", "sleep0") for cls, name_ in frames)
            is_waiting_app = bool(apps) and ("WAITING" in state or "TIMED_WAITING" in state)
            if not (is_socket or is_monitor or is_sleep or is_waiting_app):
                continue
            if not apps:
                continue
            if is_socket:
                method = "SocketInputStream.read / " + apps[0]
                caller = apps[0]
            else:
                method = apps[0]
                caller = apps[1] if len(apps) > 1 else "-"
            agg[(method, caller)]["snapshots"] += 1
            agg[(method, caller)]["workers"].add(name)
            blocked_here.append(name)
        max_blocked = max(max_blocked, len(set(blocked_here)))
    elapsed = round((time.time() - t0) * 1000)
    if not agg:
        return {"method": "nenhum", "caller": "-", "endpoint": "-", "workersBlocked": "nenhum",
                "verdict": "PASS", "blockedMs": None, "events": None,
                "analysisMs": elapsed, "dumps": len(dumps)}
    key = max(agg.keys(), key=lambda k: (agg[k]["snapshots"], len(agg[k]["workers"])))
    wb = "todo o parallelism" if max_workers and max_blocked >= max_workers else ("parcial (%d/%d)" % (max_blocked, max_workers) if max_blocked else "nenhum")
    return {"method": key[0], "caller": key[1], "endpoint": "-", "workersBlocked": wb,
            "verdict": "FAIL" if max_blocked else "PASS", "blockedMs": None, "events": None,
            "maxBlockedWorkers": max_blocked, "workersSeen": max_workers,
            "analysisMs": elapsed, "dumps": len(dumps)}

def analyze_cli(jfr_path):
    t0 = time.time()
    proc = subprocess.run(
        [JAVA, "-jar", CLI, "report", str(jfr_path), "--format", "json"],
        capture_output=True, text=True, encoding="utf-8", errors="replace")
    elapsed = round((time.time() - t0) * 1000)
    gate = subprocess.run(
        [JAVA, "-jar", CLI, "gate", str(jfr_path), "--fail-over", "blockedEvents=0"],
        capture_output=True, text=True, encoding="utf-8", errors="replace")
    verdict = "PASS" if gate.returncode == 0 else "FAIL"
    if proc.returncode != 0:
        return {"error": proc.stderr[-500:], "analysisMs": elapsed}
    d = json.loads(proc.stdout)
    s = d["summary"]
    eps = d.get("endpoints") or []
    events = s.get("blockEvents", 0) + s.get("noContextEvents", 0)
    if not eps or events == 0:
        return {"method": "nenhum", "caller": "-", "endpoint": "-", "workersBlocked": "nenhum",
                "verdict": verdict, "blockedMs": 0, "events": 0, "analysisMs": elapsed}
    ep = eps[0]
    stacks = ep.get("stacks") or []
    stack0 = stacks[0] if stacks else {}
    sig = stack0.get("signature", "")
    method = norm_frame(sig)
    frames = stack0.get("frames") or []
    caller = norm_frame(frames[1]) if len(frames) > 1 else "-"
    par = s.get("parallelism") or 0
    if events >= par and par > 0:
        wb = "todo o parallelism"
    else:
        wb = "parcial (%d/%d)" % (events, par)
    return {"method": method, "caller": caller, "endpoint": ep.get("endpoint", "-"),
            "workersBlocked": wb, "verdict": verdict, "blockedMs": s.get("blockedMs"),
            "events": events, "analysisMs": elapsed,
            "starvationEpisodes": s.get("starvationEpisodes")}

def main():
    if not PKG_ROOT.exists():
        print("sem pacotes; rode phase5_package.py")
        return 1
    out = {}
    for case in sorted(p for p in PKG_ROOT.iterdir() if p.is_dir()):
        jfr = case / "recording.jfr"
        print("CASE", case.name, flush=True)
        out[case.name] = {
            "cli": analyze_cli(jfr),
            "jfrManual": analyze_jfr(jfr),
            "threadDump": analyze_thread_dumps(case),
        }
        print("  cli", out[case.name]["cli"], flush=True)
        print("  jfr", out[case.name]["jfrManual"], flush=True)
        print("  dump", out[case.name]["threadDump"], flush=True)
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_text(json.dumps(out, ensure_ascii=False, indent=2), encoding="utf-8")
    print("WROTE", OUT)
    return 0

if __name__ == "__main__":
    sys.exit(main())
