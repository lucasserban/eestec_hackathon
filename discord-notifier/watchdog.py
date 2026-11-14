"""
Service watchdog logic (pure, unit-tested).

The notifier probes the other containers over app-net itself, so admins are
alerted even when filegrid-api (which raises every other alert) is the thing
that is down. A service alerts after FAILURE_THRESHOLD consecutive failed
probes, and only once it has been seen healthy, or once the startup grace
period has passed (so a booting stack doesn't page anyone).
"""
from __future__ import annotations

from dataclasses import dataclass, field
from datetime import datetime, timezone

FAILURE_THRESHOLD = 3
STARTUP_GRACE_S = 180

DEFAULT_PROBES = {
    "filegrid-api": "http://filegrid-api:8080/actuator/health/liveness",
    "gateway": "http://gateway/healthz",
    "filegrid-ui": "http://filegrid-ui/",
    "simulator": "http://simulator:8090/healthz",
    "prometheus": "http://prometheus:9090/-/healthy",
    "grafana": "http://grafana:3000/api/health",
}


def parse_probes(raw: str | None) -> dict[str, str]:
    """NOTIFIER_PROBES="name=url,name=url" overrides the defaults; "none" disables the watchdog."""
    if raw is None or not raw.strip():
        return dict(DEFAULT_PROBES)
    if raw.strip().lower() == "none":
        return {}
    out = {}
    for part in raw.split(","):
        name, sep, url = part.partition("=")
        if sep and name.strip() and url.strip():
            out[name.strip()] = url.strip()
    return out


@dataclass
class _State:
    failures: int = 0
    alerted: bool = False
    ever_up: bool = False
    last_error: str = ""


@dataclass
class Watchdog:
    started_at: float
    threshold: int = FAILURE_THRESHOLD
    grace_s: float = STARTUP_GRACE_S
    states: dict[str, _State] = field(default_factory=dict)

    def record(self, service: str, ok: bool, now: float, error: str = "") -> str | None:
        """Returns "RAISED", "RESOLVED" or None."""
        s = self.states.setdefault(service, _State())
        if ok:
            s.failures = 0
            s.ever_up = True
            if s.alerted:
                s.alerted = False
                return "RESOLVED"
            return None
        s.failures += 1
        s.last_error = error
        armed = s.ever_up or (now - self.started_at) >= self.grace_s
        if not s.alerted and armed and s.failures >= self.threshold:
            s.alerted = True
            return "RAISED"
        return None

    def failures(self, service: str) -> int:
        return self.states.get(service, _State()).failures

    def status(self) -> dict:
        return {name: {"up": s.failures == 0 and s.ever_up, "failures": s.failures, "alerted": s.alerted}
                for name, s in self.states.items()}


def service_alert(event: str, service: str, url: str, error: str, failures: int) -> dict:
    """An alert payload in the same shape FileGrid sends, routed to #admin-alerts."""
    if event == "RAISED":
        message = (f"{service} has not answered its health check for {failures} consecutive probes ({url}). "
                   f"Last error: {error or 'unhealthy response'}. Check `docker compose ps` and the container logs.")
        details = {"service": service, "healthCheck": url, "consecutiveFailures": failures, "lastError": error or None}
    else:
        message = f"{service} is answering its health check again."
        details = {"service": service, "healthCheck": url}
    return {
        "event": event,
        "alertId": None,
        "rule": "SERVICE_DOWN",
        "severity": "CRITICAL",
        "title": f"Service {service} is not responding",
        "message": message,
        "details": details,
        "instance": "discord-notifier watchdog",
        "timestamp": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
    }
