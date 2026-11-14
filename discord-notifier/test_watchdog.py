"""Unit tests for watchdog.py. Run: python -m unittest discover -s discord-notifier -v"""
import unittest

from routing import ADMIN, route
from watchdog import DEFAULT_PROBES, Watchdog, parse_probes, service_alert


class WatchdogTest(unittest.TestCase):
    def test_alerts_after_threshold_once_seen_up_then_recovers_once(self):
        w = Watchdog(started_at=0, threshold=3, grace_s=180)
        self.assertIsNone(w.record("api", True, 1))
        self.assertIsNone(w.record("api", False, 2, "refused"))
        self.assertIsNone(w.record("api", False, 3, "refused"))
        self.assertEqual(w.record("api", False, 4, "refused"), "RAISED")
        self.assertIsNone(w.record("api", False, 5, "refused"))  # no repeat while still down
        self.assertEqual(w.record("api", True, 6), "RESOLVED")
        self.assertIsNone(w.record("api", True, 7))

    def test_startup_grace_suppresses_never_seen_services(self):
        w = Watchdog(started_at=0, threshold=3, grace_s=180)
        for t in range(1, 10):
            self.assertIsNone(w.record("grafana", False, t, "booting"))
        self.assertEqual(w.record("grafana", False, 200, "still down"), "RAISED")

    def test_intermittent_failures_below_threshold_do_not_alert(self):
        w = Watchdog(started_at=0, threshold=3, grace_s=0)
        for t in range(20):
            self.assertIsNone(w.record("ui", t % 3 != 0, t))

    def test_parse_probes(self):
        self.assertEqual(parse_probes(None), DEFAULT_PROBES)
        self.assertEqual(parse_probes("none"), {})
        self.assertEqual(parse_probes("a=http://a/h, b=http://b/h,broken"), {"a": "http://a/h", "b": "http://b/h"})

    def test_service_alert_routes_to_admin_and_pings_when_raised(self):
        raised = service_alert("RAISED", "filegrid-api", "http://x/h", "ConnectError", 3)
        self.assertEqual(raised["rule"], "SERVICE_DOWN")
        self.assertEqual(route(raised)[0].channel, ADMIN)
        self.assertTrue(route(raised)[0].ping)
        resolved = service_alert("RESOLVED", "filegrid-api", "http://x/h", "", 0)
        self.assertFalse(route(resolved)[0].ping)
        self.assertNotIn("consecutiveFailures", resolved["details"])


if __name__ == "__main__":
    unittest.main()
