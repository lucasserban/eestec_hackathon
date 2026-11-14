"""Unit tests for routing.py. Run: python -m unittest discover -s discord-notifier -v"""
import unittest

from routing import ADMIN, DISPATCH, Delivery, parse_rules, render, route


def alert(rule, severity="WARNING", event="RAISED", **details):
    return {"event": event, "rule": rule, "severity": severity, "title": f"{rule} title",
            "message": "something happened", "details": details, "alertId": 42,
            "instance": "api-1", "timestamp": "2026-11-14T16:00:00Z"}


class RouteTest(unittest.TestCase):
    def test_dispatch_rules_go_to_dispatch_only(self):
        self.assertEqual(route(alert("MANUAL_DISPATCH")), [Delivery(DISPATCH, True)])
        self.assertEqual(route(alert("FAULT_LATENCY")), [Delivery(DISPATCH, False)])

    def test_everything_else_goes_to_admin(self):
        for rule in ("INTEGRITY_FAILURE", "FAILOVER", "METER_ERRORS", "METER_DUPLICATES", "SOMETHING_NEW"):
            self.assertEqual([d.channel for d in route(alert(rule))], [ADMIN], rule)

    def test_storage_down_reaches_dispatch_only_when_faults_affected(self):
        a = alert("STORAGE_DOWN", "CRITICAL", affectedCategories=["CONNECTION_DOCS", "FAULT_RECORDS"])
        self.assertEqual([d.channel for d in route(a)], [ADMIN, DISPATCH])
        b = alert("STORAGE_DOWN", "CRITICAL", affectedCategories=["DRONE_VIDEOS"])
        self.assertEqual([d.channel for d in route(b)], [ADMIN])
        c = alert("STORAGE_DOWN", "CRITICAL")  # older API without the field
        self.assertEqual([d.channel for d in route(c)], [ADMIN])

    def test_ping_policy(self):
        self.assertTrue(route(alert("INTEGRITY_FAILURE", "CRITICAL"))[0].ping)
        self.assertFalse(route(alert("FAILOVER", "WARNING"))[0].ping)
        self.assertTrue(route(alert("MANUAL_DISPATCH", "INFO"))[0].ping)
        self.assertFalse(route(alert("INTEGRITY_FAILURE", "CRITICAL", event="RESOLVED"))[0].ping)

    def test_case_insensitive_and_missing_fields(self):
        self.assertEqual(route({"rule": "manual_dispatch"}), [Delivery(DISPATCH, True)])
        self.assertEqual(route({}), [Delivery(ADMIN, False)])

    def test_rule_override(self):
        rules = parse_rules("FAILOVER, meter_errors")
        self.assertEqual(route(alert("FAILOVER"), rules)[0].channel, DISPATCH)
        self.assertEqual(route(alert("MANUAL_DISPATCH"), rules)[0].channel, ADMIN)
        self.assertEqual(parse_rules("  "), parse_rules(None))


class RenderTest(unittest.TestCase):
    def test_ping_mentions_only_the_channel_role(self):
        m = render(alert("STORAGE_DOWN", "CRITICAL"), Delivery(ADMIN, True), 111)
        self.assertEqual(m["content"], "<@&111> **CRITICAL** alert")
        self.assertTrue(m["ping_role"])

    def test_silent_and_resolved(self):
        m = render(alert("FAILOVER"), Delivery(ADMIN, False), 111)
        self.assertIsNone(m["content"])
        r = render(alert("FAILOVER", event="RESOLVED"), Delivery(ADMIN, False), 111)
        self.assertIn("RESOLVED", r["embed"]["title"])
        self.assertEqual(r["embed"]["color"], 0x2E7D32)

    def test_no_role_configured_means_no_ping(self):
        m = render(alert("X", "CRITICAL"), Delivery(ADMIN, True), None)
        self.assertIsNone(m["content"])
        self.assertFalse(m["ping_role"])

    def test_limits_are_respected(self):
        big = {f"k{i}": "x" * 5000 for i in range(30)}
        a = alert("X", "CRITICAL", **big)
        a["title"] = "t" * 1000
        a["message"] = "m" * 10000
        e = render(a, Delivery(ADMIN, True), 1)["embed"]
        total = len(e["title"]) + len(e["description"]) + len(e["footer"]["text"]) + sum(
            len(f["name"]) + len(f["value"]) for f in e["fields"])
        self.assertLessEqual(len(e["title"]), 256)
        self.assertLessEqual(len(e["fields"]), 25)
        self.assertTrue(all(len(f["value"]) <= 1024 for f in e["fields"]))
        self.assertLess(total, 6000)

    def test_detail_values_are_rendered(self):
        e = render(alert("STORAGE_DOWN", "CRITICAL", storage="S3", affectedCategories=["FAULT_RECORDS"]),
                   Delivery(ADMIN, True), 1)["embed"]
        names = {f["name"]: f["value"] for f in e["fields"]}
        self.assertEqual(names["storage"], "S3")
        self.assertEqual(names["affectedCategories"], '["FAULT_RECORDS"]')
        self.assertEqual(e["timestamp"], "2026-11-14T16:00:00Z")


if __name__ == "__main__":
    unittest.main()
