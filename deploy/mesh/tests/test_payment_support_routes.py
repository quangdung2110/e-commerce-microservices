"""Checks the authenticated gateway and mesh path for payment support tickets."""
from pathlib import Path
import unittest

import yaml

import test_mesh


ROOT = Path(__file__).resolve().parents[3]


class PaymentSupportRoutesTest(unittest.TestCase):
    def test_ticket_routes_use_authenticated_order_service_in_compose_and_kubernetes(self):
        compose = yaml.safe_load((ROOT / "docker-compose.yml").read_text(encoding="utf-8"))
        labels = dict(label.split("=", 1) for label in compose["services"]["order-service"]["labels"])
        routes = yaml.safe_load((ROOT / "deploy/k8s/services/routes.yml").read_text(encoding="utf-8"))
        for name, prefix in (("order", "/api/v1/payment-support-tickets"),
                             ("order-admin", "/api/v1/admin/payment-support-tickets")):
            router = routes["http"]["routers"][name]
            expected = f"Path(`{prefix}`) || PathPrefix(`{prefix}/`)"
            self.assertIn(expected, labels[f"traefik.http.routers.{name}.rule"])
            self.assertEqual(labels[f"traefik.http.routers.{name}.rule"], router["rule"])
            self.assertEqual("order-service", router["service"])
            self.assertIn("authenticated@file", router["middlewares"])

    def test_only_the_gateway_may_reach_buyer_and_admin_ticket_endpoints(self):
        policies = test_mesh.Policies()
        paths = (
            "/api/v1/payment-support-tickets",
            "/api/v1/payment-support-tickets/ticket-1",
            "/api/v1/payment-support-tickets/ticket-1/messages",
            "/api/v1/admin/payment-support-tickets",
            "/api/v1/admin/payment-support-tickets/ticket-1",
            "/api/v1/admin/payment-support-tickets/ticket-1/updates",
        )
        for path in paths:
            for method in ("GET", "POST"):
                self.assertTrue(policies.allows("order-service", test_mesh.principal("edge/traefik"), method, path))
                for caller in ("ecommerce/search-service", "ecommerce/checkout-service", "ecommerce/stranger-service"):
                    self.assertFalse(policies.allows("order-service", test_mesh.principal(caller), method, path))
