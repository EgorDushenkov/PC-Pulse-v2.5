import json
import os
import tempfile
import unittest

import updater


class TestWindowsUpdater(unittest.TestCase):
    def test_online_up_to_date(self):
        resp = {
            "latest_version": "2.6.0",
            "latest_code": 260,
            "min_supported_version": "2.6.0",
            "min_supported_code": 260,
            "force_update": False,
            "update_available": False,
            "flags": {"kill_switch": False},
        }
        decision, _ = updater.evaluate_online(260, resp)
        self.assertEqual(decision, "ok")

    def test_online_soft_update(self):
        resp = {
            "latest_version": "2.7.0",
            "latest_code": 270,
            "min_supported_version": "2.6.0",
            "min_supported_code": 260,
            "force_update": False,
            "update_available": True,
            "download_url": "https://example.com/PC_Pulse.exe",
            "changelog": "New features",
        }
        decision, info = updater.evaluate_online(260, resp)
        self.assertEqual(decision, "soft_update")
        self.assertEqual(info["latest_version"], "2.7.0")

    def test_online_force_update(self):
        resp = {
            "latest_version": "2.7.0",
            "latest_code": 270,
            "min_supported_version": "2.6.5",
            "min_supported_code": 265,
            "force_update": False,
            "download_url": "https://example.com/PC_Pulse.exe",
        }
        decision, _ = updater.evaluate_online(260, resp)
        self.assertEqual(decision, "force_update")

    def test_online_kill_switch(self):
        resp = {
            "latest_code": 270,
            "min_supported_code": 265,
            "force_update": True,
            "flags": {"kill_switch": True, "kill_message": "Maintenance"},
        }
        decision, info = updater.evaluate_online(260, resp)
        self.assertEqual(decision, "kill_switch")
        self.assertEqual(info["message"], "Maintenance")

    def test_offline_within_grace(self):
        now = 1_800_000_000
        state = {
            "first_run_at": now - 5 * 86400,
            "last_verified_at": now - 2 * 86400,
            "grace_days": 7,
            "min_supported_code": 260,
        }
        decision, _ = updater.evaluate_offline(260, now, state)
        self.assertEqual(decision, "ok")

    def test_offline_grace_expired(self):
        now = 1_800_000_000
        state = {
            "first_run_at": now - 10 * 86400,
            "last_verified_at": now - 8 * 86400,
            "grace_days": 7,
            "min_supported_code": 260,
        }
        decision, info = updater.evaluate_offline(260, now, state)
        self.assertEqual(decision, "offline_expired")
        self.assertEqual(info["grace_days"], 7)

    def test_offline_cached_min_supported_blocks(self):
        now = 1_800_000_000
        state = {
            "first_run_at": now - 60,
            "last_verified_at": now - 60,
            "grace_days": 7,
            "min_supported_code": 265,
            "latest_version": "2.6.5",
        }
        decision, _ = updater.evaluate_offline(260, now, state)
        self.assertEqual(decision, "force_update")

    def test_state_persistence_and_fallback_parser(self):
        with tempfile.TemporaryDirectory() as tmp:
            state_path = os.path.join(tmp, "update_state.json")
            st1 = updater.load_state(state_path=state_path, now_sec=1_700_000_000)
            self.assertTrue(st1["device_id"])
            self.assertEqual(st1["first_run_at"], 1_700_000_000)

            st2 = updater.load_state(state_path=state_path, now_sec=1_700_000_500)
            self.assertEqual(st1["device_id"], st2["device_id"])
            self.assertEqual(st2["first_run_at"], 1_700_000_000)

        fallback_raw = json.dumps({
            "android": {"latest_code": 260},
            "windows": {"latest_version": "2.6.0", "latest_code": 260, "grace_days": 7},
        })
        parsed = updater.parse_fallback_json(fallback_raw, "windows")
        self.assertIsNotNull(parsed) if hasattr(self, "assertIsNotNull") else self.assertIsNotNone(parsed)
        self.assertEqual(parsed["latest_code"], 260)

    def test_self_update_bat_generation(self):
        bat = updater.build_self_update_bat(12345, r"C:\Apps\PC_Pulse_new.exe", r"C:\Apps\PC_Pulse.exe")
        self.assertIn("12345", bat)
        self.assertIn("PC_Pulse_new.exe", bat)
        self.assertIn("PC_Pulse.exe", bat)
        self.assertIn('del "%~f0"', bat)


if __name__ == "__main__":
    unittest.main()
