"""
Pure routing + formatting logic for the FileGrid Discord notifier.

No Discord / network imports here, so it can be unit-tested anywhere
(`python -m unittest discover -s discord-notifier`).

Routing (agreed with the team):
  #dispatch-alerts : MANUAL_DISPATCH, FAULT_LATENCY (+ future FAULT_* rules),
                     and STORAGE_DOWN when the failed backend is used by FAULT_RECORDS
  #admin-alerts    : everything else (STORAGE_DOWN always, INTEGRITY_FAILURE, FAILOVER,
                     METER_*, security/audit rules, ...)

Ping policy (proof of concept):
  The channel's role is mentioned when a RAISED alert is CRITICAL, or when it is a
  MANUAL_DISPATCH (a human explicitly asked dispatch to look). WARNING/INFO alerts
  and every RESOLVED message are posted silently.
"""
from __future__ import annotations

import json
from dataclasses import dataclass

ADMIN = "admin"
DISPATCH = "dispatch"

DEFAULT_DISPATCH_RULES = frozenset({"MANUAL_DISPATCH", "FAULT_LATENCY", "FAULT_ERRORS", "FAULT_UNREADABLE"})
DISPATCH_CATEGORY = "FAULT_RECORDS"
PING_RULES = frozenset({"MANUAL_DISPATCH"})

COLORS = {"CRITICAL": 0xD32F2F, "WARNING": 0xF57C00, "INFO": 0x1976D2, "RESOLVED": 0x2E7D32}
ICONS = {"CRITICAL": "\U0001F534", "WARNING": "\U0001F7E0", "INFO": "\U0001F535", "RESOLVED": "✅"}

# Discord limits: title 256, description 4096, field name 256 / value 1024, 25 fields, 6000 total.
# Kept well below so the total can never exceed 6000.
MAX_TITLE = 240
MAX_DESCRIPTION = 1500
MAX_FIELD_VALUE = 400
MAX_DETAIL_FIELDS = 8


@dataclass(frozen=True)
class Delivery:
    channel: str  # ADMIN | DISPATCH
    ping: bool


def parse_rules(raw: str | None) -> frozenset[str]:
    """Optional override, e.g. DISCORD_DISPATCH_RULES="MANUAL_DISPATCH,FAULT_LATENCY"."""
    if raw is None or not raw.strip():
        return DEFAULT_DISPATCH_RULES
    return frozenset(r.strip().upper() for r in raw.split(",") if r.strip())


def _upper(v) -> str:
    return str(v or "").strip().upper()


def _details(alert: dict) -> dict:
    d = alert.get("details")
    return d if isinstance(d, dict) else {}


def should_ping(rule: str, severity: str, event: str) -> bool:
    return event == "RAISED" and (severity == "CRITICAL" or rule in PING_RULES)


def route(alert: dict, dispatch_rules: frozenset[str] = DEFAULT_DISPATCH_RULES) -> list[Delivery]:
    rule = _upper(alert.get("rule"))
    severity = _upper(alert.get("severity"))
    event = _upper(alert.get("event")) or "RAISED"

    if rule in dispatch_rules:
        channels = [DISPATCH]
    elif rule == "STORAGE_DOWN":
        affected = _details(alert).get("affectedCategories") or []
        affected = {_upper(c) for c in affected} if isinstance(affected, list) else set()
        channels = [ADMIN, DISPATCH] if DISPATCH_CATEGORY in affected else [ADMIN]
    else:
        channels = [ADMIN]

    ping = should_ping(rule, severity, event)
    return [Delivery(c, ping) for c in channels]


def _truncate(s: str, n: int) -> str:
    return s if len(s) <= n else s[: n - 1] + "…"


def _value(v) -> str:
    if isinstance(v, (dict, list)):
        s = json.dumps(v, ensure_ascii=False, default=str)
    else:
        s = str(v)
    return _truncate(s, MAX_FIELD_VALUE) or "—"


def render(alert: dict, delivery: Delivery, role_id: int | None) -> dict:
    """Returns {"content": str|None, "embed": <Discord embed dict>, "ping_role": bool}."""
    rule = _upper(alert.get("rule")) or "UNKNOWN"
    severity = _upper(alert.get("severity")) or "INFO"
    event = _upper(alert.get("event")) or "RAISED"
    resolved = event == "RESOLVED"
    look = "RESOLVED" if resolved else severity

    title = str(alert.get("title") or rule)
    prefix = "RESOLVED — " if resolved else ""
    title = f"{ICONS.get(look, '')} {prefix}{title}".strip()

    fields = [
        {"name": "Rule", "value": rule, "inline": True},
        {"name": "Severity", "value": severity, "inline": True},
    ]
    if alert.get("alertId") is not None:
        fields.append({"name": "Alert ID", "value": str(alert.get("alertId")), "inline": True})
    for key, val in list(_details(alert).items())[:MAX_DETAIL_FIELDS]:
        if val is None or val == "" or val == [] or val == {}:
            continue
        v = _value(val)
        fields.append({"name": _truncate(str(key), 100), "value": v, "inline": len(v) <= 40})

    embed = {
        "title": _truncate(title, MAX_TITLE),
        "description": _truncate(str(alert.get("message") or ""), MAX_DESCRIPTION),
        "color": COLORS.get(look, COLORS["INFO"]),
        "fields": fields,
        "footer": {"text": _truncate(f"FileGrid PPC · {alert.get('instance') or 'unknown instance'}", 200)},
    }
    ts = alert.get("timestamp")
    if isinstance(ts, str) and ts:
        embed["timestamp"] = ts

    ping = bool(delivery.ping and role_id)
    content = f"<@&{role_id}> **{severity}** alert" if ping else None
    return {"content": content, "embed": embed, "ping_role": ping}
