import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
M3 = ROOT / "reports" / "validation" / "phase-m3"
ANSWERS = M3 / "artifacts" / "phase5" / "answers.json"
KEY = M3 / "expected" / "phase5-key.json"
EXPECTED = M3 / "expected" / "scenarios.json"
OUT = M3 / "artifacts" / "phase5" / "scored.json"
METHODS = ["cli", "jfrManual", "threadDump"]

def is_none_method(m):
    return m.strip().lower() in ("nenhum", "none", "-", "")

def method_ok(method, scenario):
    m = method.lower()
    if scenario in ("d-cpu", "e-idle"):
        return is_none_method(method)
    if scenario == "a-ratelimit":
        return "waituntilreset" in m or "ratelimit" in m
    if scenario == "b-socket":
        return ("socket" in m or "read0" in m) and "doblocking" in m
    if scenario == "c-lock":
        return "lockscenario" in m or "monitorenter" in m
    if scenario == "j-jenkins":
        return "githublimithandler" in m or "wait.onerror" in m
    return False

def caller_ok(answer, expected):
    exp = expected["caller"]
    if exp == "-":
        return answer.get("caller", "-") in ("-", "", "nenhum", "none")
    hay = (str(answer.get("caller", "")) + " " + str(answer.get("method", ""))).lower()
    return exp.split(".")[-1].lower() in hay

def endpoint_ok(answer, expected):
    exp = expected["endpoint"]
    got = str(answer.get("endpoint", "-"))
    if exp == "-":
        return got in ("-", "", "nenhum", "none")
    return got == exp

def workers_ok(answer, expected):
    exp = expected["workers_blocked"]
    got = str(answer.get("workersBlocked", "")).lower()
    if exp == "nenhum":
        return got == "nenhum" or got == "none"
    return got.startswith("todo")

def verdict_ok(answer, scenario):
    expected_verdict = "PASS" if scenario in ("d-cpu", "e-idle") else "FAIL"
    return str(answer.get("verdict", "")).upper() == expected_verdict

def main():
    answers = json.loads(ANSWERS.read_text(encoding="utf-8"))
    key = json.loads(KEY.read_text(encoding="utf-8"))["packages"]
    scenarios = json.loads(EXPECTED.read_text(encoding="utf-8"))["scenarios"]
    scored = {"cases": {}, "summary": {}}
    totals = {m: {"rootCause": 0, "caller": 0, "endpoint": 0, "workersBlocked": 0, "verdict": 0} for m in METHODS}
    for case, scenario in key.items():
        exp = scenarios[scenario]
        scored["cases"][case] = {"scenario": scenario, "methods": {}}
        for m in METHODS:
            ans = answers[case][m]
            res = {
                "rootCause": bool(method_ok(str(ans.get("method", "")), scenario)),
                "caller": bool(caller_ok(ans, exp)),
                "endpoint": bool(endpoint_ok(ans, exp)),
                "workersBlocked": bool(workers_ok(ans, exp)),
                "verdict": bool(verdict_ok(ans, scenario)),
            }
            req = exp.get("endpoint")
            if scenario in ("d-cpu", "e-idle"):
                req = "nenhum"
            scored["cases"][case]["methods"][m] = {
                "answer": ans, "score": res,
                "expected": {"blocking_method": exp["blocking_method"], "caller": exp["caller"],
                             "endpoint": exp["endpoint"], "workers_blocked": exp["workers_blocked"],
                             "verdict": "PASS" if scenario in ("d-cpu", "e-idle") else "FAIL"},
            }
            for k in res:
                if res[k]:
                    totals[m][k] += 1
    n = len(key)
    scored["summary"] = {"cases": n, "maxPerField": n, "correct": totals}
    OUT.write_text(json.dumps(scored, ensure_ascii=False, indent=2), encoding="utf-8")
    print("RESUMO (acertos / %d)" % n)
    print("metodo       rootCause caller endpoint workers verdict")
    for m in METHODS:
        t = totals[m]
        print("%-12s %9d %6d %8d %7d %7d" % (m, t["rootCause"], t["caller"], t["endpoint"], t["workersBlocked"], t["verdict"]))
    print()
    for case, scenario in key.items():
        line = [case, scenario]
        for m in METHODS:
            sc = scored["cases"][case]["methods"][m]["score"]
            bad = [k for k, v in sc.items() if not v]
            line.append(m + "=" + ("OK" if not bad else "FALHA:" + ",".join(bad)))
        print(" | ".join(line))
    print("WROTE", OUT)
    return 0

if __name__ == "__main__":
    sys.exit(main())
