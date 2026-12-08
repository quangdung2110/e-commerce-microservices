import copy
from pathlib import Path
import sys
import unittest

OPS_DIR = Path(__file__).resolve().parents[1]
if str(OPS_DIR) not in sys.path:
    sys.path.insert(0, str(OPS_DIR))

import validate_kafka_governance as gov


class KafkaGovernancePolicyTests(unittest.TestCase):
    def test_repository_governance_passes_with_zero_errors(self):
        errors = gov.validate_repository()
        self.assertEqual(errors, [], f"Repository Kafka governance failed: {errors}")

    def test_rejects_partition_shrink_in_production(self):
        dev = {"t.order.events": gov.TopicSpec("t.order.events", 1, {})}
        stg = {
            "t.order.events": gov.TopicSpec("t.order.events", 6, {"retention.ms": "1209600000"}),
            **{t: gov.TopicSpec(t, 1, {"cleanup.policy": "compact"}) for t in gov.CONNECT_INTERNAL_TOPICS},
        }
        prd = copy.deepcopy(stg)
        prd["t.order.events"] = gov.TopicSpec(
            "t.order.events", 3, {"retention.ms": "1209600000", "retention.bytes": "21474836480"}
        )
        errors = gov.validate_topics_and_acls(dev, stg, prd, {"t.order.events"})
        self.assertTrue(any("Partition shrink detected for t.order.events" in e for e in errors), errors)

    def test_rejects_missing_retention_bytes_on_production_topic(self):
        dev = {"t.user.events": gov.TopicSpec("t.user.events", 1, {})}
        stg = {
            "t.user.events": gov.TopicSpec("t.user.events", 3, {"retention.ms": "604800000"}),
            **{t: gov.TopicSpec(t, 1, {"cleanup.policy": "compact"}) for t in gov.CONNECT_INTERNAL_TOPICS},
        }
        prd = copy.deepcopy(stg)
        errors = gov.validate_topics_and_acls(dev, stg, prd, {"t.user.events"})
        self.assertTrue(any("must declare retention.bytes" in e for e in errors), errors)

    def test_rejects_weak_dlq_retention_or_max_message_bytes(self):
        dev = {"t.auth.events.dlq": gov.TopicSpec("t.auth.events.dlq", 1, {"retention.ms": "604800000", "max.message.bytes": "1048576"})}
        stg = {
            "t.auth.events.dlq": gov.TopicSpec("t.auth.events.dlq", 3, {"retention.ms": "604800000", "max.message.bytes": "1048576"}),
            **{t: gov.TopicSpec(t, 1, {"cleanup.policy": "compact"}) for t in gov.CONNECT_INTERNAL_TOPICS},
        }
        prd = copy.deepcopy(stg)
        prd["t.auth.events.dlq"] = gov.TopicSpec(
            "t.auth.events.dlq", 3, {"retention.ms": "604800000", "retention.bytes": "5368709120", "max.message.bytes": "1048576"}
        )
        errors = gov.validate_topics_and_acls(dev, stg, prd, {"t.auth.events.dlq"})
        self.assertTrue(any("DLQ retention.ms" in e for e in errors), errors)
        self.assertTrue(any("DLQ max.message.bytes" in e for e in errors), errors)

    def test_rejects_unsafe_drift_cronjob_with_full_credentials(self):
        unsafe = """
apiVersion: batch/v1
kind: CronJob
spec:
  jobTemplate:
    spec:
      template:
        spec:
          containers:
            - name: kafka-drift-check
              env:
                - name: MODE
                  value: apply
                - name: ALLOW_PARTITION_EXPANSION
                  value: "true"
              envFrom:
                - secretRef:
                    name: kafka-credentials
"""
        errors = gov.validate_drift_cronjob(unsafe)
        self.assertTrue(any("MODE=drift-check" in e for e in errors), errors)
        self.assertTrue(any("ALLOW_PARTITION_EXPANSION=false" in e for e in errors), errors)
        self.assertTrue(any("must NOT mount full kafka-credentials" in e for e in errors), errors)

    def test_rejects_connect_ha_patch_with_default_5min_rebalance_delay(self):
        bad_patch = """
spec:
  replicas: 1
  template:
    spec:
      containers:
        - name: kafka-connect
          env:
            - name: CONNECT_SCHEDULED_REBALANCE_MAX_DELAY_MS
              value: "300000"
"""
        errors = gov.validate_connect_ha_patch(bad_patch)
        self.assertTrue(any("replicas >= 2" in e for e in errors), errors)
        self.assertTrue(any("exceeds 60000ms" in e for e in errors), errors)


if __name__ == "__main__":
    unittest.main()
