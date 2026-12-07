import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.ListOffsetsResult;
import org.apache.kafka.clients.admin.ListTopicsOptions;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.Node;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.TopicPartitionInfo;
import org.apache.kafka.common.config.ConfigResource;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.stream.Collectors;

/** Read-only metadata and offset snapshot. Uses the Kafka 3.5 Admin API. */
public class KafkaBaselineSnapshot {
    private static final List<String> TOPIC_SETTINGS = List.of(
            "cleanup.policy", "retention.ms", "retention.bytes", "segment.ms",
            "segment.bytes", "min.insync.replicas", "message.timestamp.type", "max.message.bytes");
    private static final List<String> BROKER_SETTINGS = List.of(
            "auto.create.topics.enable", "default.replication.factor",
            "offsets.topic.replication.factor", "min.insync.replicas",
            "log.retention.ms", "log.retention.minutes", "log.retention.hours", "log.retention.bytes");

    public static void main(String[] args) throws Exception {
        if (args.length != 2) {
            throw new IllegalArgumentException("Usage: KafkaBaselineSnapshot.java <environment> <client.properties>");
        }
        var properties = new Properties();
        try (InputStream input = Files.newInputStream(Path.of(args[1]))) {
            properties.load(input);
        }
        properties.putIfAbsent("client.id", "kafka-baseline-snapshot");

        try (Admin admin = Admin.create(properties)) {
            new ObjectMapper().writerWithDefaultPrettyPrinter().writeValue(System.out, snapshot(admin, args[0]));
        }
    }

    private static Map<String, Object> snapshot(Admin admin, String environment) throws Exception {
        var started = Instant.now();
        var cluster = admin.describeCluster();
        var clusterId = cluster.clusterId().get();
        var brokerIds = ids(cluster.nodes().get());
        var names = new TreeSet<>(admin.listTopics(new ListTopicsOptions().listInternal(true)).names().get());
        var descriptions = admin.describeTopics(names).allTopicNames().get();
        var partitions = new LinkedHashMap<TopicPartition, OffsetSpec>();
        for (TopicDescription topic : descriptions.values()) {
            for (TopicPartitionInfo partition : topic.partitions()) {
                partitions.put(new TopicPartition(topic.name(), partition.partition()), OffsetSpec.earliest());
            }
        }

        var startOffsets = admin.listOffsets(partitions).all().get();
        partitions.replaceAll((partition, spec) -> OffsetSpec.latest());
        var endOffsets = admin.listOffsets(partitions).all().get();
        var offsetsObservedAt = Instant.now();

        var topicResources = names.stream().map(name -> new ConfigResource(ConfigResource.Type.TOPIC, name))
                .collect(Collectors.toList());
        var brokerResources = brokerIds.stream()
                .map(id -> new ConfigResource(ConfigResource.Type.BROKER, String.valueOf(id)))
                .collect(Collectors.toList());
        var topicConfigs = admin.describeConfigs(topicResources).all().get();
        var brokerConfigs = admin.describeConfigs(brokerResources).all().get();
        var topics = new TreeMap<String, Object>();
        for (ConfigResource resource : topicResources) {
            var topic = descriptions.get(resource.name());
            var state = new ArrayList<Map<String, Object>>();
            for (TopicPartitionInfo partition : topic.partitions()) {
                var key = new TopicPartition(topic.name(), partition.partition());
                state.add(row("id", key.partition(), "leader", partition.leader() == null ? null : partition.leader().id(),
                        "replicas", ids(partition.replicas()), "isr", ids(partition.isr()),
                        "logStartOffset", startOffsets.get(key).offset(),
                        "logEndOffset", endOffsets.get(key).offset()));
            }
            topics.put(topic.name(), row("internal", topic.isInternal(),
                    "config", settings(topicConfigs.get(resource), TOPIC_SETTINGS), "partitions", state));
        }

        var brokers = new TreeMap<String, Object>();
        for (ConfigResource resource : brokerResources) {
            brokers.put(resource.name(), settings(brokerConfigs.get(resource), BROKER_SETTINGS));
        }
        return row("environment", environment, "startedAt", started.toString(),
                "offsetsObservedAt", offsetsObservedAt.toString(), "clusterId", clusterId,
                "brokers", brokers, "topics", topics,
                "consumerGroups", groups(admin, startOffsets, endOffsets),
                "finishedAt", Instant.now().toString());
    }

    private static Map<String, Object> groups(Admin admin,
            Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> startOffsets,
            Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> endOffsets) throws Exception {
        var groupIds = admin.listConsumerGroups().all().get().stream().map(group -> group.groupId())
                .sorted().collect(Collectors.toList());
        var groups = new TreeMap<String, Object>();
        if (groupIds.isEmpty()) {
            return groups;
        }
        var descriptions = admin.describeConsumerGroups(groupIds).all().get();
        for (String group : groupIds) {
            var description = descriptions.get(group);
            var committed = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata().get();
            var assignments = new LinkedHashMap<TopicPartition, Integer>();
            description.members().forEach(member -> member.assignment().topicPartitions()
                    .forEach(partition -> assignments.merge(partition, 1, Integer::sum)));
            var partitions = new TreeSet<TopicPartition>(java.util.Comparator
                    .comparing(TopicPartition::topic).thenComparingInt(TopicPartition::partition));
            partitions.addAll(committed.keySet());
            partitions.addAll(assignments.keySet());
            var offsets = new ArrayList<Map<String, Object>>();
            for (TopicPartition partition : partitions) {
                var start = startOffsets.get(partition);
                var end = endOffsets.get(partition);
                OffsetAndMetadata offset = committed.get(partition);
                Long position = offset == null ? null : offset.offset();
                String status = offsetStatus(position, start, end);
                offsets.add(row("topic", partition.topic(), "partition", partition.partition(),
                        "assignedMemberCount", assignments.getOrDefault(partition, 0),
                        "committedOffset", position, "status", status,
                        "lagRecords", status.equals("OK") ? end.offset() - position : null));
            }
            groups.put(group, row("state", description.state().toString(),
                    "assignor", description.partitionAssignor(), "members", description.members().size(),
                    "assignedPartitionCount", assignments.size(), "offsets", offsets));
        }
        return groups;
    }

    private static String offsetStatus(Long position,
            ListOffsetsResult.ListOffsetsResultInfo start, ListOffsetsResult.ListOffsetsResultInfo end) {
        if (position == null) return "NO_COMMIT";
        if (start == null || end == null) return "PARTITION_NOT_SAMPLED";
        if (position < start.offset()) return "BEFORE_LOG_START";
        if (position > end.offset()) return "AHEAD_OF_SAMPLED_END";
        return "OK";
    }

    private static List<Integer> ids(Collection<Node> nodes) {
        return nodes.stream().map(Node::id).sorted().collect(Collectors.toList());
    }

    private static Map<String, Object> settings(Config config, List<String> names) {
        var selected = new LinkedHashMap<String, Object>();
        for (String name : names) {
            ConfigEntry entry = config.get(name);
            if (entry != null && !entry.isSensitive()) {
                selected.put(name, row("value", entry.value(), "source", entry.source().name()));
            }
        }
        return selected;
    }

    private static Map<String, Object> row(Object... fields) {
        var row = new LinkedHashMap<String, Object>();
        for (int i = 0; i < fields.length; i += 2) {
            row.put((String) fields[i], fields[i + 1]);
        }
        return row;
    }
}
