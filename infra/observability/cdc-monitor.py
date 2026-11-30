#!/usr/bin/env python3
"""Expose read-only Connect status and actual PostgreSQL filesystem capacity."""
import argparse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
from urllib.request import urlopen

CONNECTORS = {
    "inventory": ("inventory-outbox-connector", "inventory_published_slot", "inventory_service"),
    "order": ("order-outbox-connector", "order_outbox_slot", "order_service"),
    "payment": ("payment-outbox-connector", "payment_outbox_slot", "payment_service"),
    "product": ("product-outbox-connector", "product_outbox_slot", "product_service"),
    "promotion": ("promotion-outbox-connector", "promotion_outbox_slot", "promotion_service"),
    "review": ("review-outbox-connector", "review_outbox_slot", "review_service"),
}


def connect_metrics(url, expected):
    lines = []
    try:
        with urlopen(url.rstrip("/") + "/connectors?expand=status", timeout=3) as response:
            statuses = json.loads(response.read(1_048_577))
        if not isinstance(statuses, dict):
            raise ValueError("Invalid Connect status response")
        success = 1
    except (OSError, ValueError):
        statuses, success = {}, 0
    lines.append(f"cdc_monitor_connect_success {success}")
    for service in expected:
        name, slot, database = CONNECTORS[service]
        labels = f'connector="{name}",slot_name="{slot}",database="{database}"'
        status = statuses.get(name, {}).get("status", {})
        state = status.get("connector", {}).get("state", "MISSING")
        tasks = status.get("tasks", [])
        running = state == "RUNNING" and bool(tasks) and all(task.get("state") == "RUNNING" for task in tasks)
        lines.append(f"cdc_expected_slot{{{labels}}} 1")
        lines.append(f"cdc_connector_running{{{labels}}} {int(running)}")
    return lines


def filesystem_metrics(path):
    try:
        stats = os.statvfs(path)
        return ["cdc_monitor_filesystem_success 1",
                f"cdc_filesystem_size_bytes {stats.f_blocks * stats.f_frsize}",
                f"cdc_filesystem_available_bytes {stats.f_bavail * stats.f_frsize}"]
    except (OSError, AttributeError):
        return ["cdc_monitor_filesystem_success 0"]


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--port", type=int, default=9405)
    parser.add_argument("--connect-url", default=os.environ.get("CDC_CONNECT_URL"))
    parser.add_argument("--pgdata", type=Path, default=os.environ.get("CDC_PGDATA"))
    parser.add_argument("--expected", default=os.environ.get("CDC_EXPECTED_CONNECTORS", ",".join(CONNECTORS)))
    args = parser.parse_args()
    expected = args.expected.split(",")
    if any(service not in CONNECTORS for service in expected):
        parser.error("Unknown expected connector")
    if not args.connect_url and not args.pgdata:
        parser.error("Provide --connect-url and/or --pgdata")

    class Handler(BaseHTTPRequestHandler):
        def do_GET(self):
            if self.path != "/metrics":
                self.send_error(404)
                return
            lines = []
            if args.connect_url:
                lines.extend(connect_metrics(args.connect_url, expected))
            if args.pgdata:
                lines.extend(filesystem_metrics(args.pgdata))
            payload = ("\n".join(lines) + "\n").encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/plain; version=0.0.4")
            self.send_header("Content-Length", str(len(payload)))
            self.end_headers()
            self.wfile.write(payload)

        def log_message(self, *_):
            pass

    ThreadingHTTPServer(("0.0.0.0", args.port), Handler).serve_forever()


if __name__ == "__main__":
    main()
