#!/usr/bin/env python3
"""Checks the marketplace's invariants after a load test.

Usage: verify.py <k6-log-file> [order-service-url]

1. Never oversold: ledger available >= 0 and available + reserved + committed == total.
2. Nothing stuck: once the reconciler has run, no units are left reserved and no order is pending.
3. Database and Raft ledger agree: confirmed quantity in MySQL == units committed on the ledger.
4. No confirmed order lost: every order k6 saw confirmed (HTTP 201) is CONFIRMED in the database.

Exits non-zero if any check fails. Stdlib only.
"""
import json
import re
import sys
import time
import urllib.request

log_file = sys.argv[1]
base = sys.argv[2] if len(sys.argv) > 2 else "http://localhost:8082"
text = open(log_file, encoding="utf-8", errors="replace").read()

sku = re.search(r"SKU (itm-[\w-]+)", text).group(1)
k6_confirmed = set(re.findall(r"CONFIRMED ([0-9a-f-]{36})", text))


def audit():
    with urllib.request.urlopen(f"{base}/admin/audit/{sku}?ids=true", timeout=30) as r:
        return json.load(r)


# Give the reconciler time to settle anything a crash left half done (stuck-order timeout is 60 s).
deadline = time.time() + 150
while True:
    a = audit()
    pending = a["ordersByStatus"]["PENDING"] + a["ordersByStatus"]["PAID_PENDING_COMMIT"]
    if (pending == 0 and a["ledger"]["reserved"] == 0) or time.time() > deadline:
        break
    print(f"waiting for reconciler: {pending} pending orders, {a['ledger']['reserved']} units reserved")
    time.sleep(5)

led = a["ledger"]
db_confirmed = set(a["confirmedIds"])
checks = {
    "never oversold (available >= 0)": led["available"] >= 0,
    "units conserved (available + reserved + committed == total)":
        led["available"] + led["reserved"] + led["committed"] == led["total"],
    "no units left reserved": led["reserved"] == 0,
    "no orders left pending": pending == 0,
    "MySQL confirmed qty == ledger committed": a["confirmedQty"] == led["committed"],
    "every k6-confirmed order is CONFIRMED in MySQL": k6_confirmed <= db_confirmed,
}

print(json.dumps({k: v for k, v in a.items() if k != "confirmedIds"}, indent=2))
print(f"k6 saw {len(k6_confirmed)} confirmed; database has {len(db_confirmed)} confirmed "
      f"({len(db_confirmed - k6_confirmed)} settled later by the reconciler or lost replies)")
ok = True
for name, passed in checks.items():
    print(f"[{'PASS' if passed else 'FAIL'}] {name}")
    ok &= passed
missing = k6_confirmed - db_confirmed
if missing:
    print("missing confirmed orders:", sorted(missing)[:10])
sys.exit(0 if ok else 1)
