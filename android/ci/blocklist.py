#!/usr/bin/env python3
"""Elenco dei domini pubblicitari per "Tor da solo" (stesso elenco dell'estensione: extension/src/rules/ads.json)."""
import json, re, sys
rules = json.load(open(sys.argv[1]))
doms = set()
for r in rules:
    if r.get("action", {}).get("type") != "block":
        continue
    c = r.get("condition", {})
    for d in c.get("requestDomains") or []:
        doms.add(d.lower())
    m = re.fullmatch(r"\|\|([a-z0-9.-]+)\^?", c.get("urlFilter") or "")
    if m:
        doms.add(m.group(1))
with open(sys.argv[2], "w") as f:
    f.write("\n".join(sorted(doms)) + "\n")
print(len(doms), "domini")
