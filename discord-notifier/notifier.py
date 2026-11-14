#!/usr/bin/env python3
"""
FileGrid PPC — Discord alert notifier (send-only).

FileGrid's API POSTs every alert lifecycle event (RAISED / RESOLVED) to
    POST /alerts      header X-FileGrid-Notifier-Token: <ALERT_NOTIFIER_TOKEN>
on the internal app-net. This service routes it (see routing.py) to
#admin-alerts and/or #dispatch-alerts, mentioning the channel's role when the
alert warrants a ping. It keeps one outbound gateway connection to Discord
(required before a bot may post) and never reads messages.

    GET /healthz      liveness + Discord connection state (no secrets)

If the Discord settings are missing, it runs in "disabled" mode: alerts are
accepted (202) and discarded, so the rest of the stack works without Discord.
"""
from __future__ import annotations

import asyncio
import hmac
import logging
import os
import sys

import aiohttp
import discord
from aiohttp import web

from routing import ADMIN, DISPATCH, parse_rules, render, route
from watchdog import Watchdog, parse_probes, service_alert

logging.basicConfig(level=os.getenv("NOTIFIER_LOG_LEVEL", "INFO"),
                    format='{"ts":"%(asctime)s","level":"%(levelname)s","logger":"%(name)s","msg":"%(message)s"}')
log = logging.getLogger("discord-notifier")
logging.getLogger("discord").setLevel(logging.WARNING)


def _int(name: str) -> int | None:
    raw = os.getenv(name, "").strip()
    if not raw:
        return None
    try:
        return int(raw)
    except ValueError:
        log.error("%s is not a numeric Discord ID", name)
        return None


BOT_TOKEN = os.getenv("DISCORD_BOT_TOKEN", "").strip()
GUILD_ID = _int("DISCORD_GUILD_ID")
CHANNELS = {ADMIN: _int("DISCORD_ADMIN_CHANNEL_ID"), DISPATCH: _int("DISCORD_DISPATCH_CHANNEL_ID")}
ROLES = {ADMIN: _int("DISCORD_ADMIN_ROLE_ID"), DISPATCH: _int("DISCORD_DISPATCH_ROLE_ID")}
NOTIFIER_TOKEN = os.getenv("ALERT_NOTIFIER_TOKEN", "")
PORT = int(os.getenv("NOTIFIER_PORT", "8095"))
DISPATCH_RULES = parse_rules(os.getenv("DISCORD_DISPATCH_RULES"))
QUEUE_MAX = int(os.getenv("NOTIFIER_QUEUE_MAX", "1000"))
MAX_ATTEMPTS = 5
PROBES = parse_probes(os.getenv("NOTIFIER_PROBES"))
PROBE_INTERVAL_S = float(os.getenv("NOTIFIER_PROBE_INTERVAL_SECONDS", "15"))

ENABLED = bool(BOT_TOKEN and GUILD_ID and CHANNELS[ADMIN] and CHANNELS[DISPATCH])


class Notifier:
    def __init__(self) -> None:
        self.queue: asyncio.Queue[dict] = asyncio.Queue(maxsize=QUEUE_MAX)
        self.ready = asyncio.Event()
        self.state = "disabled" if not ENABLED else "connecting"
        self.stats = {"received": 0, "sent": 0, "failed": 0, "discarded": 0, "rejected": 0}
        self.client: discord.Client | None = None
        self.watchdog = Watchdog(started_at=asyncio.get_running_loop().time())
        if ENABLED:
            intents = discord.Intents.none()
            intents.guilds = True  # non-privileged: needed to resolve channels/roles and check permissions
            self.client = discord.Client(intents=intents)
            self.client.event(self.on_ready)

    # ---------------------------------------------------------------- HTTP side
    async def handle_alert(self, request: web.Request) -> web.Response:
        if not NOTIFIER_TOKEN:
            self.stats["rejected"] += 1
            return web.json_response({"error": "ALERT_NOTIFIER_TOKEN not configured"}, status=503)
        provided = request.headers.get("X-FileGrid-Notifier-Token", "")
        if not hmac.compare_digest(provided.encode(), NOTIFIER_TOKEN.encode()):
            self.stats["rejected"] += 1
            return web.json_response({"error": "invalid token"}, status=401)
        try:
            alert = await request.json()
        except (ValueError, aiohttp.ContentTypeError):
            return web.json_response({"error": "body must be JSON"}, status=400)
        if not isinstance(alert, dict):
            return web.json_response({"error": "body must be a JSON object"}, status=400)
        self.stats["received"] += 1
        if not ENABLED or self.state == "login_failed":
            self.stats["discarded"] += 1
            return web.json_response({"status": "discarded", "reason": f"discord {self.state}"}, status=202)
        try:
            self.queue.put_nowait(alert)
        except asyncio.QueueFull:
            self.stats["discarded"] += 1
            log.error("Queue full (%d) — dropping alert %s", QUEUE_MAX, alert.get("rule"))
            return web.json_response({"error": "queue full"}, status=503)
        return web.json_response({"status": "queued", "deliveries": [d.channel for d in route(alert, DISPATCH_RULES)]},
                                 status=202)

    async def handle_health(self, _request: web.Request) -> web.Response:
        return web.json_response({"status": "UP", "discord": self.state, "queued": self.queue.qsize(), **self.stats,
                                  "watchdog": self.watchdog.status()})

    # ---------------------------------------------------------------- watchdog
    async def probe_loop(self) -> None:
        """Probes every service on app-net; SERVICE_DOWN / recovery go to #admin-alerts."""
        if not PROBES:
            return
        log.info("Watchdog probing %s every %.0f s", ", ".join(PROBES), PROBE_INTERVAL_S)
        timeout = aiohttp.ClientTimeout(total=5)
        async with aiohttp.ClientSession(timeout=timeout) as session:
            while True:
                names = list(PROBES)
                results = await asyncio.gather(*(self._probe(session, PROBES[n]) for n in names))
                for name, (ok, error) in zip(names, results):
                    url = PROBES[name]
                    event = self.watchdog.record(name, ok, asyncio.get_running_loop().time(), error)
                    if event:
                        log.warning("Watchdog: %s %s (%s)", name, "DOWN" if event == "RAISED" else "recovered", error)
                        if ENABLED and self.state != "login_failed":
                            alert = service_alert(event, name, url, error, self.watchdog.failures(name))
                            try:
                                self.queue.put_nowait(alert)
                            except asyncio.QueueFull:
                                log.error("Queue full — dropping watchdog alert for %s", name)
                await asyncio.sleep(PROBE_INTERVAL_S)

    @staticmethod
    async def _probe(session: aiohttp.ClientSession, url: str) -> tuple[bool, str]:
        try:
            async with session.get(url, allow_redirects=False) as r:
                if r.status < 400:
                    return True, ""
                return False, f"HTTP {r.status}"
        except (aiohttp.ClientError, asyncio.TimeoutError, OSError) as e:
            return False, type(e).__name__ + (f": {e}" if str(e) else "")

    # ------------------------------------------------------------- Discord side
    async def on_ready(self) -> None:
        assert self.client is not None
        log.info("Connected to Discord as %s", self.client.user)
        guild = self.client.get_guild(GUILD_ID)
        if guild is None:
            log.error("Bot is not a member of guild %s — invite it with the OAuth2 URL", GUILD_ID)
        for key in (ADMIN, DISPATCH):
            self._check_channel(guild, key)
        self.state = "connected"
        self.ready.set()

    def _check_channel(self, guild: discord.Guild | None, key: str) -> None:
        assert self.client is not None
        channel = self.client.get_channel(CHANNELS[key])
        if channel is None:
            log.error("%s channel %s not visible to the bot (wrong ID or missing View Channel)", key, CHANNELS[key])
            return
        if guild is not None and getattr(channel, "guild", None) != guild:
            log.error("%s channel %s is not in guild %s", key, CHANNELS[key], GUILD_ID)
        g = channel.guild
        me = channel.permissions_for(g.me)
        if not (me.view_channel and me.send_messages and me.embed_links):
            log.error("Bot lacks View Channel / Send Messages / Embed Links in #%s", channel.name)
        if channel.permissions_for(g.default_role).view_channel:
            log.warning("#%s is visible to @everyone — it is NOT private; restrict it to the %s role",
                        channel.name, key.capitalize())
        role = g.get_role(ROLES[key]) if ROLES[key] else None
        if ROLES[key] and role is None:
            log.error("%s role %s not found in guild", key, ROLES[key])
        elif role is not None and not channel.permissions_for(role).view_channel:
            log.warning("Role @%s cannot view #%s — its members won't see the alerts", role.name, channel.name)
        log.info("Routing %s alerts to #%s (role %s)", key, channel.name, role.name if role else "none")

    async def worker(self) -> None:
        await self.ready.wait()
        while True:
            alert = await self.queue.get()
            try:
                for delivery in route(alert, DISPATCH_RULES):
                    await self.deliver(alert, delivery)
            except Exception:  # never let one bad alert kill the worker
                log.exception("Unexpected error delivering alert %s", alert.get("rule"))
            finally:
                self.queue.task_done()

    async def deliver(self, alert: dict, delivery) -> None:
        assert self.client is not None
        channel_id, role_id = CHANNELS[delivery.channel], ROLES[delivery.channel]
        msg = render(alert, delivery, role_id)
        mentions = discord.AllowedMentions(everyone=False, users=False, replied_user=False,
                                           roles=[discord.Object(id=role_id)] if msg["ping_role"] else False)
        embed = discord.Embed.from_dict(msg["embed"])
        for attempt in range(1, MAX_ATTEMPTS + 1):
            try:
                channel = self.client.get_channel(channel_id) or await self.client.fetch_channel(channel_id)
                await channel.send(content=msg["content"], embed=embed, allowed_mentions=mentions)
                self.stats["sent"] += 1
                log.info("Sent %s %s to %s%s", alert.get("event", "RAISED"), alert.get("rule"), delivery.channel,
                         " (role pinged)" if msg["ping_role"] else "")
                return
            except discord.Forbidden:
                log.error("Forbidden posting to %s channel %s — check the bot's channel permissions",
                          delivery.channel, channel_id)
                break
            except discord.HTTPException as e:
                if 400 <= e.status < 500 and e.status != 429:
                    log.error("Discord rejected %s alert (HTTP %s): %s", delivery.channel, e.status, e.text)
                    break
                log.warning("Discord HTTP %s on attempt %d/%d", e.status, attempt, MAX_ATTEMPTS)
            except (aiohttp.ClientError, asyncio.TimeoutError, OSError) as e:
                log.warning("Network error on attempt %d/%d: %s", attempt, MAX_ATTEMPTS, e)
            await asyncio.sleep(min(30, 2 ** attempt))
        self.stats["failed"] += 1


async def main() -> None:
    n = Notifier()
    app = web.Application(client_max_size=256 * 1024)
    app.router.add_post("/alerts", n.handle_alert)
    app.router.add_get("/healthz", n.handle_health)
    runner = web.AppRunner(app, access_log=None)
    await runner.setup()
    await web.TCPSite(runner, "0.0.0.0", PORT).start()
    log.info("Listening on :%d (discord %s)", PORT, "enabled" if ENABLED else "DISABLED — set DISCORD_* in .env")
    if not NOTIFIER_TOKEN:
        log.error("ALERT_NOTIFIER_TOKEN is empty — every alert will be rejected")
    probes = asyncio.create_task(n.probe_loop())  # noqa: F841 — keeps a reference so it isn't garbage-collected

    if n.client is None:
        await asyncio.Event().wait()
        return

    worker = asyncio.create_task(n.worker())
    try:
        await n.client.start(BOT_TOKEN, reconnect=True)
    except discord.LoginFailure:
        n.state = "login_failed"
        log.error("Discord rejected DISCORD_BOT_TOKEN (login failed) — alerts will be discarded")
        worker.cancel()
        await asyncio.Event().wait()
    except discord.PrivilegedIntentsRequired:
        n.state = "login_failed"
        log.error("Discord requires privileged intents — should not happen (only 'guilds' is requested)")
        await asyncio.Event().wait()


if __name__ == "__main__":
    try:
        asyncio.run(main())
    except KeyboardInterrupt:
        sys.exit(0)
