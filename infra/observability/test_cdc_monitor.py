import importlib.util
from pathlib import Path
from types import SimpleNamespace
import unittest
from unittest.mock import patch, MagicMock

spec = importlib.util.spec_from_file_location("cdc_monitor", Path(__file__).with_name("cdc-monitor.py"))
monitor = importlib.util.module_from_spec(spec)
spec.loader.exec_module(monitor)


class CdcMonitorTests(unittest.TestCase):
    def status(self, payload):
        response = MagicMock()
        response.__enter__.return_value.read.return_value = payload
        with patch.object(monitor, "urlopen", return_value=response):
            return "\n".join(monitor.connect_metrics("http://connect:8083", ["inventory", "order"]))

    def test_pause_is_unhealthy_even_when_postgres_keeps_its_connection(self):
        metrics = self.status(b'{"inventory-outbox-connector":{"status":{"connector":{"state":"PAUSED"},"tasks":[{"state":"PAUSED"}]}}}')
        self.assertIn('cdc_connector_running{connector="inventory-outbox-connector",slot_name="inventory_published_slot",database="inventory_service"} 0', metrics)
        self.assertIn('cdc_expected_slot{connector="order-outbox-connector"', metrics)

    def test_missing_tasks_is_not_running(self):
        metrics = self.status(b'{"inventory-outbox-connector":{"status":{"connector":{"state":"RUNNING"},"tasks":[]}}}')
        self.assertIn('database="inventory_service"} 0', metrics)

    def test_unreachable_connect_reports_monitor_failure_and_expected_slots(self):
        with patch.object(monitor, "urlopen", side_effect=OSError("unavailable")):
            metrics = monitor.connect_metrics("http://connect:8083", ["inventory"])
        self.assertIn("cdc_monitor_connect_success 0", metrics)
        self.assertTrue(any(line.startswith("cdc_expected_slot{") for line in metrics))

    def test_filesystem_uses_available_space_including_non_wal_data(self):
        stats = SimpleNamespace(f_blocks=1000, f_bavail=50, f_frsize=4096)
        with patch.object(monitor.os, "statvfs", return_value=stats, create=True):
            metrics = monitor.filesystem_metrics("/pgdata")
        self.assertIn("cdc_filesystem_available_bytes 204800", metrics)
        self.assertIn("cdc_filesystem_size_bytes 4096000", metrics)


if __name__ == "__main__":
    unittest.main()
