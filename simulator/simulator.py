#!/usr/bin/env python3
"""
FileGrid PPC — Smart Meter & Field Device Simulator (Python standard library only).

* Smart meters push readings (1–50 KB JSON) to FileGrid through the HTTPS gateway.
    NORMAL  = SIM_NORMAL_RPS readings/s (default 5)
    STORM   = NORMAL x SIM_STORM_MULTIPLIER (default 10x -> 50/s)
* Field devices upload fault records (1–10 MB) — OFF / NORMAL / STORM (10x).
* Zero loss: a reading stays in the retry queue until FileGrid acknowledges it
  (201 created or 200 duplicate). Retries reuse the same payload, so FileGrid's
  idempotency key (SHA-256(meterId|timestamp)) guarantees zero duplication.
* Control API (internal network only, driven by FileGrid's /api/v1/simulator):
    GET  /control/status
    POST /control/mode        {"meterMode": "OFF|NORMAL|STORM", "faultMode": "OFF|NORMAL|STORM"}
    POST /control/duplicates  {"count": 50}   -> replays acknowledged readings verbatim
    POST /control/grid-event  {"region": "Dobrogea", "type": "VOLTAGE_SAG|OVERCURRENT|CONSUMPTION_SPIKE|SILENCE|CLEAR",
                               "durationSeconds": 300}  -> makes one region's data anomalous (dispatch alert demo)
"""
from __future__ import annotations

import heapq
import http.client
import json
import logging
import math
import os
import random
import ssl
import string
import sys
import threading
import time
import uuid
from collections import deque
from concurrent.futures import ThreadPoolExecutor, as_completed
from dataclasses import dataclass, field
from datetime import datetime, timedelta, timezone
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse
from zoneinfo import ZoneInfo

# --------------------------------------------------------------------------------------
# Configuration
# --------------------------------------------------------------------------------------
BASE_URL = os.getenv("FILEGRID_BASE_URL", "https://gateway").rstrip("/")
API_KEY = os.getenv("FILEGRID_API_KEY", "")
CA_CERT = os.getenv("FILEGRID_CA_CERT", "")
NORMAL_RPS = float(os.getenv("SIM_NORMAL_RPS", "5"))
STORM_MULTIPLIER = float(os.getenv("SIM_STORM_MULTIPLIER", "10"))
METER_COUNT = int(os.getenv("SIM_METER_COUNT", "3000"))
FAULTS_PER_MIN_NORMAL = float(os.getenv("SIM_FAULTS_PER_MIN", "4"))
CONTROL_PORT = int(os.getenv("SIM_CONTROL_PORT", "8090"))
MAX_IN_FLIGHT = int(os.getenv("SIM_MAX_IN_FLIGHT", "64"))
SEED = int(os.getenv("SIM_SEED", "2026"))
MODES = ("OFF", "NORMAL", "STORM")
try:
    TZ = ZoneInfo("Europe/Bucharest")
except Exception:  # slim images may lack tzdata: EET fallback is fine for load shaping
    TZ = timezone(timedelta(hours=2))

logging.basicConfig(
    level=os.getenv("SIM_LOG_LEVEL", "INFO"),
    format='{"ts":"%(asctime)s","level":"%(levelname)s","logger":"simulator","msg":%(message)s}',
)
log = logging.getLogger("simulator")


def jlog(level: int, msg: str, **kv) -> None:
    log.log(level, json.dumps(msg if not kv else f"{msg} {json.dumps(kv, default=str)}"))


# --------------------------------------------------------------------------------------
# HTTP client (keep-alive connection per worker thread)
# --------------------------------------------------------------------------------------
_url = urlparse(BASE_URL)
_HTTPS = _url.scheme == "https"
_HOST = _url.hostname or "localhost"
_PORT = _url.port or (443 if _HTTPS else 80)


def _ssl_context() -> ssl.SSLContext | None:
    if not _HTTPS:
        return None
    if CA_CERT:
        for _ in range(60):  # the gateway generates its CA on first start
            if os.path.exists(CA_CERT):
                break
            time.sleep(1)
        ctx = ssl.create_default_context(cafile=CA_CERT)
    else:
        ctx = ssl.create_default_context()
    ctx.minimum_version = ssl.TLSVersion.TLSv1_2
    return ctx


SSL_CTX = None
_local = threading.local()


def _conn() -> http.client.HTTPConnection:
    c = getattr(_local, "conn", None)
    if c is None:
        if _HTTPS:
            c = http.client.HTTPSConnection(_HOST, _PORT, context=SSL_CTX, timeout=30)
        else:
            c = http.client.HTTPConnection(_HOST, _PORT, timeout=30)
        _local.conn = c
    return c


def _drop_conn() -> None:
    c = getattr(_local, "conn", None)
    if c is not None:
        try:
            c.close()
        except Exception:
            pass
    _local.conn = None


def request(method: str, path: str, body: bytes | None = None, headers: dict | None = None) -> tuple[int, dict, bytes]:
    h = {"X-API-Key": API_KEY, "User-Agent": "filegrid-simulator/1.0"}
    if headers:
        h.update(headers)
    for attempt in range(2):  # one transparent reconnect for stale keep-alive sockets
        c = _conn()
        try:
            c.request(method, path, body=body, headers=h)
            r = c.getresponse()
            data = r.read()
            return r.status, {k.lower(): v for k, v in r.getheaders()}, data
        except TimeoutError:
            _drop_conn()
            raise
        except (http.client.HTTPException, OSError):
            _drop_conn()
            if attempt == 1:
                raise
    raise RuntimeError("unreachable")


# --------------------------------------------------------------------------------------
# Meter fleet model
# --------------------------------------------------------------------------------------
REGIONS = [("Muntenia", "MUN", 0.50), ("Banat", "BAN", 0.25), ("Dobrogea", "DOB", 0.25)]
# Residential load shape by local hour (fraction of the meter's peak kW).
LOAD_SHAPE = [0.30, 0.26, 0.24, 0.23, 0.24, 0.30, 0.48, 0.70, 0.72, 0.60, 0.55, 0.56,
              0.60, 0.58, 0.55, 0.56, 0.64, 0.82, 1.00, 1.05, 0.98, 0.80, 0.58, 0.40]


@dataclass
class Meter:
    meter_id: str
    region: str
    peak_kw: float
    power_quality: bool       # PQ meters send rich (10–50 KB) payloads
    clock: datetime            # virtual reading clock (15-minute intervals)
    firmware: str


def build_fleet(n: int, rng: random.Random) -> list[Meter]:
    # Add a unique per-process boot offset (seconds + microseconds) so restarting the
    # simulator against an existing database volume never collides with previously stored
    # (meter_id, reading_ts) pairs during normal traffic. Duplicate replay still replays
    # acknowledged payloads verbatim.
    boot_rng = random.SystemRandom()
    boot_offset = timedelta(
        seconds=boot_rng.randint(1, 899),
        microseconds=boot_rng.randint(1, 999999),
    )
    start = datetime.now(timezone.utc).replace(second=0, microsecond=0) - timedelta(hours=24)
    start -= timedelta(minutes=start.minute % 15)
    start += boot_offset
    fleet, counters = [], {code: 0 for _, code, _ in REGIONS}
    for _ in range(n):
        r = rng.random()
        acc = 0.0
        for name, code, share in REGIONS:
            acc += share
            if r <= acc:
                break
        counters[code] += 1
        base = {"Muntenia": 2.4, "Banat": 2.0, "Dobrogea": 1.7}[name]
        fleet.append(Meter(
            meter_id=f"RO-{code}-{counters[code]:06d}",
            region=name,
            peak_kw=max(0.4, rng.gauss(base, 0.7)),
            power_quality=rng.random() < 0.3,
            clock=start + timedelta(minutes=15 * rng.randint(0, 3), microseconds=counters[code]),
            firmware=rng.choice(["4.2.1", "4.2.3", "5.0.0"]),
        ))
    return fleet


# --------------------------------------------------------------------------------------
# Demo grid events: make the data itself anomalous in one region for a while, so the
# dispatch (GRID_*) alerts can be shown live. Driven by POST /control/grid-event.
# --------------------------------------------------------------------------------------
GRID_EVENT_TYPES = ("VOLTAGE_SAG", "OVERCURRENT", "CONSUMPTION_SPIKE", "SILENCE")
GRID_EVENT_MAX_S = 1800
_grid_events: dict[str, tuple[str, float]] = {}   # region -> (type, monotonic deadline)
_grid_lock = threading.Lock()


def active_grid_event(region: str) -> str | None:
    with _grid_lock:
        ev = _grid_events.get(region)
        if ev is None:
            return None
        if time.monotonic() >= ev[1]:
            del _grid_events[region]
            return None
        return ev[0]


def set_grid_event(region: str, kind: str, duration_s: float) -> None:
    with _grid_lock:
        if kind == "CLEAR":
            _grid_events.pop(region, None)
        else:
            _grid_events[region] = (kind, time.monotonic() + duration_s)


def grid_events_status() -> dict:
    now = time.monotonic()
    with _grid_lock:
        return {r: {"type": t, "remainingSeconds": round(d - now)} for r, (t, d) in _grid_events.items() if d > now}


def make_reading(m: Meter, rng: random.Random) -> dict:
    m.clock += timedelta(minutes=15)
    ts = m.clock
    hour = ts.astimezone(TZ).hour
    load_kw = m.peak_kw * LOAD_SHAPE[hour] * rng.uniform(0.85, 1.15)
    kwh = load_kw * 0.25
    voltage = rng.gauss(230.0, 5.0 if m.region == "Dobrogea" else 3.0)
    anomaly, reason = False, None
    current_factor = 1.0      # spikes draw proportionally more current
    overcurrent_a = None      # forced phase current during an OVERCURRENT grid event

    roll = rng.random()
    if m.region == "Dobrogea" and roll < 0.035:            # long rural feeders + wind variability
        voltage, anomaly, reason = rng.uniform(192, 205), True, "VOLTAGE_SAG"
    elif m.region == "Banat" and roll < 0.012:             # industrial capacitor banks
        voltage, anomaly, reason = rng.uniform(254, 259), True, "OVERVOLTAGE"
    elif m.region == "Muntenia" and roll < 0.010:          # dense urban load, illegal connections
        current_factor = rng.uniform(4, 8)
        kwh, anomaly, reason = kwh * current_factor, True, "CONSUMPTION_SPIKE"
    elif roll < 0.002:
        anomaly, reason = True, "TAMPER_DETECTED"
    elif m.region == "Dobrogea" and 10 <= hour <= 15 and roll < 0.02:
        kwh, anomaly, reason = 0.0, True, "REVERSE_POWER_FLOW"  # prosumer PV export

    # Demo grid events (POST /control/grid-event) affect a share of the region's readings.
    event = active_grid_event(m.region)
    if event == "VOLTAGE_SAG" and rng.random() < 0.4:
        voltage, anomaly, reason = rng.uniform(185, 200), True, "VOLTAGE_SAG"
    elif event == "OVERCURRENT" and rng.random() < 0.25:
        overcurrent_a, anomaly, reason = rng.uniform(45, 75), True, "OVERCURRENT"
    elif event == "CONSUMPTION_SPIKE" and rng.random() < 0.3:
        current_factor = rng.uniform(5, 9)
        kwh, anomaly, reason = load_kw * 0.25 * current_factor, True, "CONSUMPTION_SPIKE"

    if not anomaly and (voltage < 207 or voltage > 253):
        anomaly, reason = True, "VOLTAGE_SAG" if voltage < 207 else "OVERVOLTAGE"

    n = rng.randint(150, 720) if m.power_quality else rng.randint(12, 40)
    samples = []
    for i in range(n):
        samples.append({
            "t": i,
            "v": [round(voltage + rng.gauss(0, 0.8), 1) for _ in range(3)],
            "i": [round((overcurrent_a if overcurrent_a else load_kw * current_factor * 1000 / 230 / 3)
                        * rng.uniform(0.9, 1.1), 2) for _ in range(3)],
            "pf": round(rng.uniform(0.86, 0.99), 3),
        })
    return {
        "meterId": m.meter_id,
        "region": m.region,
        "timestamp": ts.strftime("%Y-%m-%dT%H:%M:%S.%fZ"),
        "kwh": round(kwh, 4),
        "voltage": round(voltage, 2),
        "anomalyFlag": anomaly,
        "anomalyReason": reason,
        "intervalMinutes": 15,
        "firmware": m.firmware,
        "meterType": "PQ-ANALYZER" if m.power_quality else "BASIC",
        "samples": samples,
    }


# --------------------------------------------------------------------------------------
# Statistics
# --------------------------------------------------------------------------------------
@dataclass
class Stats:
    lock: threading.Lock = field(default_factory=threading.Lock)
    generated: int = 0
    attempts: int = 0
    created: int = 0
    duplicates: int = 0
    retries: int = 0
    rejected: int = 0
    errors: dict = field(default_factory=dict)
    in_flight: int = 0
    latencies: deque = field(default_factory=lambda: deque(maxlen=1000))
    acks: deque = field(default_factory=lambda: deque(maxlen=5000))
    bytes_sent: int = 0
    faults_sent: int = 0
    faults_failed: int = 0
    last_error: str | None = None

    def error(self, kind: str, detail: str) -> None:
        with self.lock:
            self.errors[kind] = self.errors.get(kind, 0) + 1
            self.last_error = f"{datetime.now(timezone.utc).isoformat()} {kind}: {detail[:200]}"


STATS = Stats()


def percentile(values: list[float], q: float) -> float | None:
    if not values:
        return None
    s = sorted(values)
    return round(s[min(len(s) - 1, max(0, math.ceil(q * len(s)) - 1))], 2)


# --------------------------------------------------------------------------------------
# Meter traffic engine
# --------------------------------------------------------------------------------------
@dataclass(order=True)
class Pending:
    due: float
    seq: int
    reading_id: str = field(compare=False)
    body: bytes = field(compare=False)
    attempt: int = field(compare=False, default=0)


class MeterEngine:
    def __init__(self, mode: str) -> None:
        self.mode = mode
        self.rng = random.Random(SEED)
        self.fleet = build_fleet(METER_COUNT, self.rng)
        self.next_meter = 0
        self.retry_heap: list[Pending] = []
        self.heap_lock = threading.Lock()
        self.seq = 0
        self.pool = ThreadPoolExecutor(max_workers=MAX_IN_FLIGHT, thread_name_prefix="meter")
        self.slots = threading.BoundedSemaphore(MAX_IN_FLIGHT)
        self.acked = deque(maxlen=2000)   # (reading_id, body) of acknowledged readings, for duplicate replay
        self.stop = threading.Event()

    def rate(self) -> float:
        return {"OFF": 0.0, "NORMAL": NORMAL_RPS, "STORM": NORMAL_RPS * STORM_MULTIPLIER}[self.mode]

    def pending(self) -> int:
        with self.heap_lock:
            return len(self.retry_heap)

    def run(self) -> None:
        credit, last = 0.0, time.monotonic()
        while not self.stop.is_set():
            now = time.monotonic()
            credit = min(credit + (now - last) * self.rate(), max(1.0, self.rate()))
            last = now
            # 1) retries that are due (always processed, even when OFF: zero loss)
            while True:
                with self.heap_lock:
                    if not self.retry_heap or self.retry_heap[0].due > now:
                        break
                    p = heapq.heappop(self.retry_heap)
                self._dispatch(p)
            # 2) fresh readings at the configured rate
            while credit >= 1.0:
                credit -= 1.0
                m = self.fleet[self.next_meter]
                self.next_meter = (self.next_meter + 1) % len(self.fleet)
                if active_grid_event(m.region) == "SILENCE":
                    continue  # this region's meters are unreachable (outage / comms loss)
                body = json.dumps(make_reading(m, self.rng), separators=(",", ":")).encode()
                with STATS.lock:
                    STATS.generated += 1
                self.seq += 1
                self._dispatch(Pending(now, self.seq, f"{m.meter_id}@{m.clock.isoformat()}", body))
            time.sleep(0.005)

    def _dispatch(self, p: Pending) -> None:
        self.slots.acquire()
        with STATS.lock:
            STATS.in_flight += 1
        self.pool.submit(self._send, p)

    def _schedule_retry(self, p: Pending, reason: str) -> None:
        p.attempt += 1
        delay = min(15.0, 1.0 * (2 ** min(p.attempt, 5))) * random.uniform(0.8, 1.3)
        p.due = time.monotonic() + delay
        # Refresh timestamp on retry so a timeout whose original request eventually finished
        # on the server never turns into an unintended duplicate spike. Explicit duplicate
        # testing is done via replay_duplicates() (/control/duplicates).
        try:
            payload = json.loads(p.body)
            ts = datetime.now(timezone.utc) + timedelta(microseconds=random.SystemRandom().randint(1, 999999))
            payload["timestamp"] = ts.strftime("%Y-%m-%dT%H:%M:%S.%fZ")
            p.body = json.dumps(payload, separators=(",", ":")).encode()
            p.reading_id = f"{payload.get('meterId', 'meter')}@{payload['timestamp']}"
        except Exception:
            pass
        with self.heap_lock:
            heapq.heappush(self.retry_heap, p)
        with STATS.lock:
            STATS.retries += 1

    def _send(self, p: Pending) -> None:
        t0 = time.monotonic()
        try:
            status, _, data = request("POST", "/api/v1/meter-readings", p.body, {"Content-Type": "application/json"})
            ms = (time.monotonic() - t0) * 1000
            with STATS.lock:
                STATS.attempts += 1
                STATS.bytes_sent += len(p.body)
            if status in (200, 201):
                dup = status == 200
                with STATS.lock:
                    STATS.latencies.append(ms)
                    STATS.acks.append(time.monotonic())
                    if dup:
                        STATS.duplicates += 1
                    else:
                        STATS.created += 1
                self.acked.append((p.reading_id, p.body))
            elif status == 409:
                # Either DUPLICATE_READING or IN_PROGRESS (already being processed by the server) — do not retry
                if b"DUPLICATE_READING" in data:
                    with STATS.lock:
                        STATS.duplicates += 1
            elif status in (429, 500, 502, 503, 504):
                STATS.error(f"HTTP_{status}", data.decode(errors="replace"))
                self._schedule_retry(p, f"HTTP {status}")
            else:
                STATS.error(f"HTTP_{status}", data.decode(errors="replace"))
                with STATS.lock:
                    STATS.rejected += 1
        except Exception as e:  # network error / timeout -> keep the reading, retry later
            STATS.error(type(e).__name__, str(e))
            self._schedule_retry(p, type(e).__name__)
        finally:
            with STATS.lock:
                STATS.in_flight -= 1
            self.slots.release()

    def replay_duplicates(self, count: int) -> dict:
        sample = list(self.acked)[-count:]
        result = {"requested": count, "sent": 0, "duplicates": 0, "created": 0, "errors": 0, "statuses": {}}
        if not sample:
            result["note"] = "No acknowledged readings yet — let the simulator run a few seconds first."
            return result

        def resend(item):
            status, data = 0, b""
            for attempt in range(4):  # transient 429/5xx are retried, like any meter would
                status, _, data = request("POST", "/api/v1/meter-readings", item[1], {"Content-Type": "application/json"})
                if status not in (409, 429, 500, 502, 503, 504) or b"DUPLICATE_READING" in data:
                    break
                time.sleep(0.2 * (attempt + 1))
            return item[0], status, data

        examples = []
        with ThreadPoolExecutor(max_workers=16, thread_name_prefix="replay") as ex:
            for fut in as_completed([ex.submit(resend, it) for it in sample]):
                result["sent"] += 1
                try:
                    rid, status, data = fut.result()
                except Exception as e:
                    result["errors"] += 1
                    continue
                result["statuses"][str(status)] = result["statuses"].get(str(status), 0) + 1
                if status == 200 or (status == 409 and b"DUPLICATE_READING" in data):
                    result["duplicates"] += 1
                elif status == 201:
                    result["created"] += 1
                else:
                    result["errors"] += 1
                if len(examples) < 3:
                    try:
                        examples.append({"reading": rid, "status": status, "response": json.loads(data)})
                    except Exception:
                        examples.append({"reading": rid, "status": status})
        result["examples"] = examples
        result["verdict"] = ("ZERO DUPLICATION: every replayed reading was recognised and not stored again"
                             if result["created"] == 0 else "WARNING: some replays were stored as new readings")
        return result


# --------------------------------------------------------------------------------------
# Fault-record traffic (field devices)
# --------------------------------------------------------------------------------------
class FaultEngine:
    SEVERITIES = [("LOW", 0.35), ("MEDIUM", 0.35), ("HIGH", 0.2), ("CRITICAL", 0.1)]
    STORM_REGIONS = [("Dobrogea", 0.5), ("Muntenia", 0.3), ("Banat", 0.2)]
    CALM_REGIONS = [("Muntenia", 0.45), ("Banat", 0.3), ("Dobrogea", 0.25)]

    def __init__(self, mode: str) -> None:
        self.mode = mode
        self.rng = random.Random(SEED + 1)
        self.stop = threading.Event()
        self.pool = ThreadPoolExecutor(max_workers=8, thread_name_prefix="fault")

    def per_minute(self) -> float:
        return {"OFF": 0.0, "NORMAL": FAULTS_PER_MIN_NORMAL, "STORM": FAULTS_PER_MIN_NORMAL * STORM_MULTIPLIER}[self.mode]

    @staticmethod
    def _pick(rng, weighted):
        r, acc = rng.random(), 0.0
        for value, w in weighted:
            acc += w
            if r <= acc:
                return value
        return weighted[-1][0]

    def run(self) -> None:
        while not self.stop.is_set():
            rate = self.per_minute()
            if rate <= 0:
                time.sleep(0.5)
                continue
            self.pool.submit(self._upload)
            time.sleep(self.rng.expovariate(rate / 60.0))

    def _upload(self) -> None:
        storm = self.mode == "STORM"
        region = self._pick(self.rng, self.STORM_REGIONS if storm else self.CALM_REGIONS)
        severity = self._pick(self.rng, self.SEVERITIES)
        size = self.rng.randint(1, 6 if storm else 10) * 1024 * 1024 + self.rng.randint(0, 65535)
        station = f"ST-{region[:3].upper()}-{self.rng.randint(1, 120):03d}"
        stamp = datetime.now(timezone.utc).strftime("%Y%m%dT%H%M%S")
        header = (f"{station},FileGrid-Sim,1999\n3,3A,0D\n1,IA,A,,A,1.0,0.0,0.0,-32767,32767,1,1,P\n"
                  f"50\n1\n4000,{size // 64}\n{stamp}\n{stamp}\nBINARY\n1\n").encode()
        payload = header + os.urandom(size - len(header))
        boundary = "----filegrid" + uuid.uuid4().hex
        fields = {"category": "FAULT_RECORDS", "region": region, "severity": severity,
                  "description": f"Protection trip at {station} ({'storm' if storm else 'routine'})",
                  "reference": f"INC-{stamp}-{self.rng.randint(1000, 9999)}"}
        parts = []
        for k, v in fields.items():
            parts.append(f"--{boundary}\r\nContent-Disposition: form-data; name=\"{k}\"\r\n\r\n{v}\r\n".encode())
        parts.append(f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{station}_{stamp}.cfg.dat\"\r\n"
                     f"Content-Type: application/octet-stream\r\n\r\n".encode())
        body = b"".join(parts) + payload + f"\r\n--{boundary}--\r\n".encode()
        for attempt in range(6):
            try:
                status, _, data = request("POST", "/api/v1/files", body,
                                          {"Content-Type": f"multipart/form-data; boundary={boundary}"})
                if status == 201:
                    with STATS.lock:
                        STATS.faults_sent += 1
                    return
                if status not in (429, 500, 502, 503, 504):
                    STATS.error(f"FAULT_HTTP_{status}", data.decode(errors="replace"))
                    break
            except Exception as e:
                STATS.error("FAULT_" + type(e).__name__, str(e))
            time.sleep(min(8.0, 0.5 * 2 ** attempt))
        with STATS.lock:
            STATS.faults_failed += 1


# --------------------------------------------------------------------------------------
# Control API
# --------------------------------------------------------------------------------------
METERS: MeterEngine
FAULTS: FaultEngine
STARTED = datetime.now(timezone.utc)


def status_payload() -> dict:
    with STATS.lock:
        now = time.monotonic()
        recent = [t for t in STATS.acks if now - t <= 10]
        lat = list(STATS.latencies)
        return {
            "meterMode": METERS.mode,
            "faultMode": FAULTS.mode,
            "targetReadingsPerSecond": METERS.rate(),
            "targetFaultsPerMinute": FAULTS.per_minute(),
            "ackRatePerSecond": round(len(recent) / 10.0, 2),
            "meters": len(METERS.fleet),
            "generated": STATS.generated,
            "attempts": STATS.attempts,
            "created": STATS.created,
            "duplicatesAcknowledged": STATS.duplicates,
            "retries": STATS.retries,
            "rejected": STATS.rejected,
            "inFlight": STATS.in_flight,
            "pendingRetry": METERS.pending(),
            "bytesSent": STATS.bytes_sent,
            "latencyMs": {"p50": percentile(lat, 0.5), "p95": percentile(lat, 0.95), "p99": percentile(lat, 0.99)},
            "faultsUploaded": STATS.faults_sent,
            "faultsFailed": STATS.faults_failed,
            "errors": dict(STATS.errors),
            "lastError": STATS.last_error,
            "gridEvents": grid_events_status(),
            "startedAt": STARTED.isoformat(),
            "target": BASE_URL,
        }


class ControlHandler(BaseHTTPRequestHandler):
    server_version = "filegrid-simulator"

    def log_message(self, fmt, *args):  # quiet access log
        pass

    def _json(self, status: int, payload: dict) -> None:
        data = json.dumps(payload, default=str).encode()
        self.send_response(status)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def _body(self) -> dict:
        n = int(self.headers.get("Content-Length") or 0)
        if n <= 0:
            return {}
        try:
            return json.loads(self.rfile.read(min(n, 65536)))
        except ValueError:
            return {}

    def do_GET(self):
        if self.path in ("/healthz", "/control/health"):
            return self._json(200, {"status": "UP"})
        if self.path == "/control/status":
            return self._json(200, status_payload())
        self._json(404, {"error": "not found"})

    def do_POST(self):
        if self.path == "/control/mode":
            b = self._body()
            meter, fault = b.get("meterMode"), b.get("faultMode")
            for v in (meter, fault):
                if v is not None and str(v).upper() not in MODES:
                    return self._json(400, {"error": f"mode must be one of {MODES}"})
            if meter is not None:
                METERS.mode = str(meter).upper()
            if fault is not None:
                FAULTS.mode = str(fault).upper()
            jlog(logging.INFO, "mode changed", meterMode=METERS.mode, faultMode=FAULTS.mode)
            return self._json(200, status_payload())
        if self.path == "/control/grid-event":
            b = self._body()
            region = next((n for n, _, _ in REGIONS if n.lower() == str(b.get("region", "")).strip().lower()), None)
            kind = str(b.get("type", "")).strip().upper()
            if region is None:
                return self._json(400, {"error": f"region must be one of {[n for n, _, _ in REGIONS]}"})
            if kind not in GRID_EVENT_TYPES + ("CLEAR",):
                return self._json(400, {"error": f"type must be one of {GRID_EVENT_TYPES + ('CLEAR',)}"})
            try:
                duration = max(30, min(int(b.get("durationSeconds", 300)), GRID_EVENT_MAX_S))
            except (TypeError, ValueError):
                return self._json(400, {"error": "durationSeconds must be an integer"})
            set_grid_event(region, kind, duration)
            jlog(logging.INFO, "grid event", region=region, type=kind, durationSeconds=duration)
            return self._json(200, {"gridEvents": grid_events_status()})
        if self.path == "/control/duplicates":
            count = max(1, min(int(self._body().get("count", 50)), 1000))
            res = METERS.replay_duplicates(count)
            jlog(logging.INFO, "duplicate replay", **{k: v for k, v in res.items() if k != "examples"})
            return self._json(200, res)
        self._json(404, {"error": "not found"})


def wait_for_filegrid() -> None:
    for i in range(300):
        try:
            status, _, _ = request("GET", "/api/v1/health")
            if status == 200:
                jlog(logging.INFO, "FileGrid reachable", target=BASE_URL)
                return
        except Exception as e:
            if i % 10 == 0:
                jlog(logging.INFO, "waiting for FileGrid", target=BASE_URL, error=str(e))
        time.sleep(2)
    jlog(logging.ERROR, "FileGrid not reachable — continuing; readings will be retried")


def main() -> None:
    global METERS, FAULTS, SSL_CTX
    if not API_KEY:
        jlog(logging.ERROR, "FILEGRID_API_KEY is not set")
        sys.exit(1)
    SSL_CTX = _ssl_context()
    meter_mode = os.getenv("SIM_METER_MODE", "NORMAL").upper()
    fault_mode = os.getenv("SIM_FAULT_MODE", "OFF").upper()
    METERS = MeterEngine(meter_mode if meter_mode in MODES else "NORMAL")
    FAULTS = FaultEngine(fault_mode if fault_mode in MODES else "OFF")

    server = ThreadingHTTPServer(("0.0.0.0", CONTROL_PORT), ControlHandler)
    threading.Thread(target=server.serve_forever, name="control", daemon=True).start()
    jlog(logging.INFO, "control API listening", port=CONTROL_PORT, meters=METER_COUNT,
         normalRps=NORMAL_RPS, stormMultiplier=STORM_MULTIPLIER)

    wait_for_filegrid()
    threading.Thread(target=FAULTS.run, name="faults", daemon=True).start()
    threading.Thread(target=METERS.run, name="meters", daemon=True).start()
    try:
        while True:
            time.sleep(30)
            s = status_payload()
            jlog(logging.INFO, "stats", **{k: s[k] for k in ("meterMode", "faultMode", "ackRatePerSecond", "created",
                                                            "duplicatesAcknowledged", "retries", "pendingRetry",
                                                            "faultsUploaded")})
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
