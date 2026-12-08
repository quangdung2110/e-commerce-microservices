#!/usr/bin/env python3
"""Static Kafka governance & GitOps expand-contract validator (Step 10 CI gate).

Validates repository SSoT files without requiring a live Kafka broker:
  1. infra/kafka/topics.txt, topics.staging.txt, topics.production.txt consistency & monotonic partitions
  2. Retention, DLQ max.message.bytes (>= 2 MiB) & 30d retention, Inventory 30d retention, Connect compacted topics
  3. Production retention.bytes disk guardrails on all non-compact topics
  4. infra/kafka/acls.txt literal topics exist in topic manifests
  5. infra/kafka/KafkaInit.java keeps ALLOW_PARTITION_EXPANSION defaulting to false & rejects shrink
  6. deploy/k8s/infra/kafka-connect-ha.patch.yaml enforces HA replicas >= 2, RF=3, rebalance delay <= 60s
  7. deploy/k8s/infra/kafka-drift-check-cronjob.yaml enforces MODE=drift-check, no expansion, least-privilege admin secret
  8. Every Step 8 alert in infra/observability/rules.yml maps to a valid section anchor in docs/operations/kafka-runbooks.md
"""

from __future__ import annotations

import argparse
from dataclasses import dataclass
import json
from pathlib import Path
import re
import sys

REPO_ROOT = Path(__file__).resolve().parents[2]

THIRTY_DAYS_MS = 2_592_000_000
TWO_MIB = 2_097_152
CONNECT_INTERNAL_TOPICS = {
    "product-service-connect-configs",
    "product-service-connect-offsets",
    "product-service-connect-status",
}
INVENTORY_30D_TOPICS = {
    "t.inventory.order.events.v1",
    "t.inventory.stock.events.v1",
}


@dataclass(frozen=True)
class TopicSpec:
    name: str
    partitions: int
    configs: dict[str, str]


def parse_topics_file(text: str, source: str) -> tuple[dict[str, TopicSpec], list[str]]:
    topics: dict[str, TopicSpec] = {}
    errors: list[str] = []
    for lineno, raw in enumerate(text.splitlines(), start=1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split()
        if len(parts) < 2 or len(parts) > 3:
            errors.append(f"{source}:{lineno}: invalid topic line format: {line!r}")
            continue
        name = parts[0]
        try:
            partitions = int(parts[1])
        except ValueError:
            errors.append(f"{source}:{lineno}: partition count is not an integer: {parts[1]!r}")
            continue
        if partitions < 1:
            errors.append(f"{source}:{lineno}: partition count must be >= 1 for {name}")
            continue
        configs: dict[str, str] = {}
        if len(parts) == 3:
            for item in parts[2].split(","):
                if "=" not in item:
                    errors.append(f"{source}:{lineno}: invalid config entry {item!r} on {name}")
                    continue
                k, v = item.split("=", 1)
                configs[k.strip()] = v.strip()
        if name in topics:
            errors.append(f"{source}:{lineno}: duplicate topic definition {name}")
            continue
        topics[name] = TopicSpec(name=name, partitions=partitions, configs=configs)
    return topics, errors


def parse_acl_topics(text: str, source: str) -> tuple[set[str], list[str]]:
    literal_topics: set[str] = set()
    errors: list[str] = []
    for lineno, raw in enumerate(text.splitlines(), start=1):
        line = raw.strip()
        if not line or line.startswith("#"):
            continue
        parts = line.split()
        if len(parts) < 4:
            errors.append(f"{source}:{lineno}: invalid ACL line: {line!r}")
            continue
        resource_type = parts[1]
        if resource_type == "topic":
            for target in parts[3:]:
                if target != "*":
                    literal_topics.add(target)
    return literal_topics, errors


def validate_topics_and_acls(
    dev_topics: dict[str, TopicSpec],
    staging_topics: dict[str, TopicSpec],
    prod_topics: dict[str, TopicSpec],
    acl_topics: set[str],
) -> list[str]:
    errors: list[str] = []

    # 1. Coverage: every dev topic must be in staging & prod; staging & prod must have exact same set
    for name in sorted(dev_topics):
        if name not in staging_topics:
            errors.append(f"topics.staging.txt is missing topic {name} present in topics.txt")
        if name not in prod_topics:
            errors.append(f"topics.production.txt is missing topic {name} present in topics.txt")

    for name in sorted(CONNECT_INTERNAL_TOPICS):
        for label, mapping in (("staging", staging_topics), ("production", prod_topics)):
            if name not in mapping:
                errors.append(f"topics.{label}.txt is missing Kafka Connect HA internal topic {name}")
            elif mapping[name].configs.get("cleanup.policy") != "compact":
                errors.append(f"topics.{label}.txt: {name} must set cleanup.policy=compact")

    if set(staging_topics) != set(prod_topics):
        only_stg = sorted(set(staging_topics) - set(prod_topics))
        only_prod = sorted(set(prod_topics) - set(staging_topics))
        if only_stg:
            errors.append(f"Topics in staging but missing in production: {only_stg}")
        if only_prod:
            errors.append(f"Topics in production but missing in staging: {only_prod}")

    # 2. Monotonic partitions (prevent accidental shrink across environments)
    for name, stg in sorted(staging_topics.items()):
        if name in dev_topics and stg.partitions < dev_topics[name].partitions:
            errors.append(
                f"Partition shrink detected for {name}: staging={stg.partitions} < dev={dev_topics[name].partitions}"
            )
        if name in prod_topics and prod_topics[name].partitions < stg.partitions:
            errors.append(
                f"Partition shrink detected for {name}: production={prod_topics[name].partitions} < staging={stg.partitions}"
            )

    # 3. Retention, DLQ sizing & production retention.bytes disk guardrails
    for label, mapping in (("dev", dev_topics), ("staging", staging_topics), ("production", prod_topics)):
        for name, spec in sorted(mapping.items()):
            is_compact = spec.configs.get("cleanup.policy") == "compact"
            if name.endswith(".dlq"):
                ret_ms = int(spec.configs.get("retention.ms", "0"))
                max_bytes = int(spec.configs.get("max.message.bytes", "0"))
                if ret_ms < THIRTY_DAYS_MS:
                    errors.append(f"{label}:{name} DLQ retention.ms={ret_ms} < {THIRTY_DAYS_MS} (30d)")
                if max_bytes < TWO_MIB:
                    errors.append(f"{label}:{name} DLQ max.message.bytes={max_bytes} < {TWO_MIB} (2 MiB)")
            if name in INVENTORY_30D_TOPICS:
                ret_ms = int(spec.configs.get("retention.ms", "0"))
                if ret_ms < THIRTY_DAYS_MS:
                    errors.append(f"{label}:{name} Inventory retention.ms={ret_ms} < {THIRTY_DAYS_MS} (30d)")
            if label == "production" and not is_compact:
                if "retention.bytes" not in spec.configs:
                    errors.append(f"production:{name} must declare retention.bytes disk guardrail")
                else:
                    rb = int(spec.configs["retention.bytes"])
                    if rb <= 0:
                        errors.append(f"production:{name} retention.bytes must be > 0, got {rb}")
            if label in ("staging", "production") and not is_compact:
                if "retention.ms" not in spec.configs or int(spec.configs["retention.ms"]) <= 0:
                    errors.append(f"{label}:{name} must declare positive retention.ms")

    # 4. Every literal ACL topic must exist in staging & production manifests
    for topic in sorted(acl_topics):
        if topic not in staging_topics:
            errors.append(f"acls.txt references topic {topic} missing from topics.staging.txt")
        if topic not in prod_topics:
            errors.append(f"acls.txt references topic {topic} missing from topics.production.txt")
        if topic not in dev_topics and topic not in CONNECT_INTERNAL_TOPICS:
            errors.append(f"acls.txt references topic {topic} missing from topics.txt")

    return errors


def validate_kafka_init_source(text: str) -> list[str]:
    errors: list[str] = []
    if not re.search(r'env\(\s*"ALLOW_PARTITION_EXPANSION"\s*,\s*"false"\s*\)', text):
        errors.append('KafkaInit.java must default ALLOW_PARTITION_EXPANSION to "false"')
    if '"drift-check"' not in text:
        errors.append("KafkaInit.java must implement read-only MODE=drift-check")
    if '"unclean.leader.election.enable"' not in text or '"min.insync.replicas"' not in text:
        errors.append("KafkaInit.java must support min.insync.replicas and unclean.leader.election.enable governance")
    return errors


def validate_connect_ha_patch(text: str) -> list[str]:
    errors: list[str] = []
    m_rep = re.search(r"^\s*replicas:\s*(\d+)\s*$", text, re.MULTILINE)
    if not m_rep or int(m_rep.group(1)) < 2:
        errors.append("kafka-connect-ha.patch.yaml must set replicas >= 2")
    for env_name in (
        "CONFIG_STORAGE_REPLICATION_FACTOR",
        "OFFSET_STORAGE_REPLICATION_FACTOR",
        "STATUS_STORAGE_REPLICATION_FACTOR",
    ):
        if not re.search(rf"name:\s*{env_name}\s*\n\s*value:\s*\"?3\"?", text):
            errors.append(f"kafka-connect-ha.patch.yaml must set {env_name}=3")
    m_delay = re.search(
        r"name:\s*CONNECT_SCHEDULED_REBALANCE_MAX_DELAY_MS\s*\n\s*value:\s*\"?(\d+)\"?", text
    )
    if not m_delay:
        errors.append("kafka-connect-ha.patch.yaml must set CONNECT_SCHEDULED_REBALANCE_MAX_DELAY_MS")
    elif int(m_delay.group(1)) > 60000:
        errors.append(
            f"kafka-connect-ha.patch.yaml CONNECT_SCHEDULED_REBALANCE_MAX_DELAY_MS={m_delay.group(1)} exceeds 60000ms"
        )
    return errors


def validate_drift_cronjob(text: str) -> list[str]:
    errors: list[str] = []
    if "kind: CronJob" not in text:
        errors.append("kafka-drift-check-cronjob.yaml must be a Kubernetes CronJob")
    if not re.search(r"name:\s*MODE\s*\n\s*value:\s*\"?drift-check\"?", text):
        errors.append("kafka-drift-check-cronjob.yaml must set MODE=drift-check")
    if not re.search(r"name:\s*ALLOW_PARTITION_EXPANSION\s*\n\s*value:\s*\"?false\"?", text):
        errors.append("kafka-drift-check-cronjob.yaml must set ALLOW_PARTITION_EXPANSION=false")
    if not re.search(r"name:\s*REPLICATION_FACTOR\s*\n\s*value:\s*\"?3\"?", text):
        errors.append("kafka-drift-check-cronjob.yaml must set REPLICATION_FACTOR=3")
    if not re.search(r"name:\s*DEFAULT_MIN_INSYNC_REPLICAS\s*\n\s*value:\s*\"?2\"?", text):
        errors.append("kafka-drift-check-cronjob.yaml must set DEFAULT_MIN_INSYNC_REPLICAS=2")
    if not re.search(r"name:\s*DEFAULT_UNCLEAN_LEADER_ELECTION\s*\n\s*value:\s*\"?false\"?", text):
        errors.append("kafka-drift-check-cronjob.yaml must set DEFAULT_UNCLEAN_LEADER_ELECTION=false")
    if re.search(r"secretRef:\s*\n\s*name:\s*kafka-credentials\b", text):
        errors.append("kafka-drift-check-cronjob.yaml must NOT mount full kafka-credentials secret; use admin-only secret")
    if not re.search(r"name:\s*kafka-admin-credentials\b", text):
        errors.append("kafka-drift-check-cronjob.yaml must reference least-privilege kafka-admin-credentials secret")
    return errors


def validate_alert_runbook_links(rules_text: str, runbooks_text: str) -> list[str]:
    errors: list[str] = []
    idx = rules_text.find("name: kafka-event-pipeline-alerts")
    if idx < 0:
        return ["infra/observability/rules.yml missing group kafka-event-pipeline-alerts"]
    section = rules_text[idx:]
    alerts = re.findall(r"^\s*-\s*alert:\s*(\S+)", section, re.MULTILINE)
    if len(alerts) < 8:
        errors.append(f"Expected >= 8 alerts in kafka-event-pipeline-alerts, found {len(alerts)}")

    # Extract GitHub-style slug anchors from headings in kafka-runbooks.md
    anchors: set[str] = set()
    for heading in re.findall(r"^#{1,6}\s+(.+)$", runbooks_text, re.MULTILINE):
        slug = heading.strip().lower()
        slug = re.sub(r"[^\w\s-]", "", slug, flags=re.UNICODE)
        slug = re.sub(r"\s", "-", slug)
        anchors.add(slug)

    for alert in alerts:
        # Check alert is referenced by name in runbooks
        if alert not in runbooks_text:
            errors.append(f"Alert {alert} from kafka-event-pipeline-alerts is not documented in docs/operations/kafka-runbooks.md")

    # Check every explicit docs/operations/kafka-runbooks.md#<anchor> citation resolves
    for anchor in re.findall(r"docs/operations/kafka-runbooks\.md#([a-z0-9-]+)", section):
        if anchor not in anchors:
            errors.append(f"Alert description links to missing anchor #{anchor} in docs/operations/kafka-runbooks.md (known: {sorted(anchors)})")
    if len(re.findall(r"docs/operations/kafka-runbooks\.md#[a-z0-9-]+", section)) < len(alerts):
        errors.append("Every alert in kafka-event-pipeline-alerts must cite its runbook anchor in docs/operations/kafka-runbooks.md")

    return errors


def validate_repository(root: Path = REPO_ROOT) -> list[str]:
    errors: list[str] = []
    required_files = [
        "infra/kafka/topics.txt",
        "infra/kafka/topics.staging.txt",
        "infra/kafka/topics.production.txt",
        "infra/kafka/acls.txt",
        "infra/kafka/KafkaInit.java",
        "deploy/k8s/infra/kafka-connect-ha.patch.yaml",
        "deploy/k8s/infra/kafka-drift-check-cronjob.yaml",
        "infra/observability/rules.yml",
        "docs/operations/kafka-rollout-plan.md",
        "docs/operations/kafka-gitops-policy.md",
        "docs/operations/kafka-runbooks.md",
        "docs/operations/kafka-roadmap-signoff.md",
    ]
    for rel in required_files:
        if not (root / rel).is_file():
            errors.append(f"Missing required governance artifact: {rel}")
    if errors:
        return errors

    dev_topics, e1 = parse_topics_file((root / "infra/kafka/topics.txt").read_text(encoding="utf-8"), "topics.txt")
    stg_topics, e2 = parse_topics_file((root / "infra/kafka/topics.staging.txt").read_text(encoding="utf-8"), "topics.staging.txt")
    prd_topics, e3 = parse_topics_file((root / "infra/kafka/topics.production.txt").read_text(encoding="utf-8"), "topics.production.txt")
    acl_topics, e4 = parse_acl_topics((root / "infra/kafka/acls.txt").read_text(encoding="utf-8"), "acls.txt")
    errors.extend(e1 + e2 + e3 + e4)

    errors.extend(validate_topics_and_acls(dev_topics, stg_topics, prd_topics, acl_topics))
    errors.extend(validate_kafka_init_source((root / "infra/kafka/KafkaInit.java").read_text(encoding="utf-8")))
    errors.extend(validate_connect_ha_patch((root / "deploy/k8s/infra/kafka-connect-ha.patch.yaml").read_text(encoding="utf-8")))
    errors.extend(validate_drift_cronjob((root / "deploy/k8s/infra/kafka-drift-check-cronjob.yaml").read_text(encoding="utf-8")))
    errors.extend(
        validate_alert_runbook_links(
            (root / "infra/observability/rules.yml").read_text(encoding="utf-8"),
            (root / "docs/operations/kafka-runbooks.md").read_text(encoding="utf-8"),
        )
    )
    return errors


def main() -> int:
    parser = argparse.ArgumentParser(description="Validate Kafka GitOps & governance policies statically.")
    parser.add_argument("--root", type=Path, default=REPO_ROOT, help="Repository root path")
    parser.add_argument("--json", action="store_true", help="Emit JSON summary")
    args = parser.parse_args()

    errors = validate_repository(args.root)
    if args.json:
        print(json.dumps({"passed": len(errors) == 0, "errorCount": len(errors), "errors": errors}, indent=2))
    elif errors:
        print(f"Kafka governance validation FAILED ({len(errors)} error(s)):", file=sys.stderr)
        for err in errors:
            print(f"  - {err}", file=sys.stderr)
    else:
        print("Kafka governance validation PASSED (0 errors).")
    return 1 if errors else 0


if __name__ == "__main__":
    raise SystemExit(main())
