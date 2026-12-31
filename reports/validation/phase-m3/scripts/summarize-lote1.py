import json, glob, os

root = os.path.join(os.path.dirname(__file__), "..", "artifacts", "lote1-reanalysis")
for d in sorted(glob.glob(os.path.join(root, "*"))):
    if not os.path.isdir(d):
        continue
    name = os.path.basename(d)
    j = json.load(open(os.path.join(d, "report.json"), encoding="utf-8"))
    s = j["summary"]
    eps = j.get("episodes", []) or []
    ep_txt = "; ".join(
        "%s %s/%s ratio=%s conf=%s" % (
            e.get("kind"), e.get("blockedWorkers"), e.get("requiredBlockedWorkers"),
            e.get("blockedRatio"), e.get("confirmed"))
        for e in eps) or "-"
    gate = open(os.path.join(d, "gate.exit")).read().strip()
    print("%-16s gate=%s L1=%s noCtx=%s int=%s idle=%s/%sms cont=%s/%sms unattr=%s conf=%s cand=%s | %s" % (
        name, gate, s.get("blockEvents"), s.get("noContextEvents"),
        s.get("agentInternalEvents"),
        s.get("agentInternalIdleEvents"), s.get("agentInternalIdleBlockedMs"),
        s.get("agentInternalContentionEvents"), s.get("agentInternalContentionBlockedMs"),
        s.get("unattributedEvents"), s.get("starvationConfirmed"), s.get("starvationCandidates"),
        ep_txt))
