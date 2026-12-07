import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.AlterConfigOp;
import org.apache.kafka.clients.admin.Config;
import org.apache.kafka.clients.admin.ConfigEntry;
import org.apache.kafka.clients.admin.NewPartitions;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.admin.ScramCredentialInfo;
import org.apache.kafka.clients.admin.ScramMechanism;
import org.apache.kafka.clients.admin.TopicDescription;
import org.apache.kafka.clients.admin.UserScramCredentialAlteration;
import org.apache.kafka.clients.admin.UserScramCredentialUpsertion;
import org.apache.kafka.clients.admin.UserScramCredentialsDescription;
import org.apache.kafka.common.TopicPartitionInfo;
import org.apache.kafka.common.acl.AccessControlEntry;
import org.apache.kafka.common.acl.AclBinding;
import org.apache.kafka.common.acl.AclBindingFilter;
import org.apache.kafka.common.acl.AclOperation;
import org.apache.kafka.common.acl.AclPermissionType;
import org.apache.kafka.common.config.ConfigResource;
import org.apache.kafka.common.config.SaslConfigs;
import org.apache.kafka.common.errors.TopicExistsException;
import org.apache.kafka.common.resource.PatternType;
import org.apache.kafka.common.resource.ResourcePattern;
import org.apache.kafka.common.resource.ResourceType;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

/**
 * kafka-init (docker-compose), Job kafka-topics-init (deploy/k8s) và drift-check CI/CD:
 * đưa broker về trạng thái mong muốn của {@code topics*.txt} và {@code acls.txt}
 * (mesh ADR-002, ADR-003; Step 8 topic governance). Chạy bằng source launcher của JDK trong
 * image cp-kafka ({@code infra/kafka/init.sh}), một JVM cho mọi thao tác.
 *
 * <ul>
 *   <li>{@code MODE=apply} (mặc định):
 *     <ul>
 *       <li>Tạo topic còn thiếu với {@code REPLICATION_FACTOR} (mặc định 1) và cấu hình động.</li>
 *       <li>Đồng bộ cấu hình động cho topic đã có bằng {@code incrementalAlterConfigs} (ví dụ
 *           {@code retention.ms}, {@code min.insync.replicas}, {@code max.message.bytes}).</li>
 *       <li>Bảo vệ số partition: từ chối giảm partition; chỉ mở rộng partition khi đặt tường minh
 *           {@code ALLOW_PARTITION_EXPANSION=true} để tránh đổi hash key ngầm.</li>
 *       <li>Phát hiện sai lệch replication factor (yêu cầu reassignment riêng).</li>
 *       <li>Đồng bộ user SCRAM-SHA-512 và ACL ALLOW host {@code *} (trừ khi {@code SKIP_ACLS=true}).</li>
 *     </ul>
 *   </li>
 *   <li>{@code MODE=drift-check} (chỉ đọc, không sửa broker): kiểm tra topic thiếu, lệch số
 *       partition, lệch replication factor, partition under-replicated, lệch cấu hình động và
 *       lệch ACL. Exit 0 khi không có sai lệch, exit 2 khi phát hiện drift.</li>
 * </ul>
 */
public class KafkaInit {

    private static final long CALL_TIMEOUT_SECONDS = 60;
    private static final int EXIT_DRIFT = 2;

    public static void main(String[] args) throws Exception {
        String mode = env("MODE", "apply").toLowerCase(Locale.ROOT);
        if (!"apply".equals(mode) && !"drift-check".equals(mode)) {
            fail("MODE không hợp lệ: '" + mode + "' (chỉ hỗ trợ 'apply' hoặc 'drift-check')");
        }
        boolean driftOnly = "drift-check".equals(mode);

        String bootstrap = env("BOOTSTRAP_SERVER", "kafka:9092");
        Path topicsFile = Path.of(env("TOPICS_FILE", "/scripts/topics.txt"));
        Path aclsFile = Path.of(env("ACLS_FILE", "/scripts/acls.txt"));
        long deadline = System.currentTimeMillis() + Long.parseLong(env("TIMEOUT_SECONDS", "300")) * 1000;
        short replicationFactor = Short.parseShort(env("REPLICATION_FACTOR", "1"));
        if (replicationFactor < 1) {
            fail("REPLICATION_FACTOR phải >= 1, nhận được " + replicationFactor);
        }
        boolean allowPartitionExpansion = "true".equalsIgnoreCase(env("ALLOW_PARTITION_EXPANSION", "false"));
        boolean skipAcls = "true".equalsIgnoreCase(env("SKIP_ACLS", "false"));

        Map<String, String> defaultTopicConfigs = new LinkedHashMap<>();
        String defaultMinIsr = System.getenv("DEFAULT_MIN_INSYNC_REPLICAS");
        if (defaultMinIsr != null && !defaultMinIsr.isBlank()) {
            defaultTopicConfigs.put("min.insync.replicas", defaultMinIsr.trim());
        }
        String defaultUnclean = System.getenv("DEFAULT_UNCLEAN_LEADER_ELECTION");
        if (defaultUnclean != null && !defaultUnclean.isBlank()) {
            defaultTopicConfigs.put("unclean.leader.election.enable", defaultUnclean.trim());
        }

        Properties props = new Properties();
        props.put(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        props.put(AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, "15000");
        props.put(AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, "30000");
        String adminUser = System.getenv("SCRAM_ADMIN_USERNAME");
        if (adminUser != null && !adminUser.isBlank()) {
            props.put(AdminClientConfig.SECURITY_PROTOCOL_CONFIG, env("SECURITY_PROTOCOL", "SASL_PLAINTEXT"));
            props.put(SaslConfigs.SASL_MECHANISM, "SCRAM-SHA-512");
            props.put(SaslConfigs.SASL_JAAS_CONFIG, jaas(adminUser, required("SCRAM_ADMIN_PASSWORD")));
        }

        try (Admin admin = Admin.create(props)) {
            Set<String> existingTopics = waitForBroker(admin, bootstrap, deadline);
            int brokerCount = admin.describeCluster().nodes().get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS).size();
            if (replicationFactor > brokerCount) {
                fail("REPLICATION_FACTOR=" + replicationFactor + " vượt quá số broker đang chạy (" + brokerCount + ")");
            }
            log("chế độ=" + mode + ", broker=" + brokerCount + ", RF=" + replicationFactor
                    + ", allowPartitionExpansion=" + allowPartitionExpansion);

            List<String> drifts = new ArrayList<>();
            Map<String, TopicSpec> desiredTopics = loadTopicSpecs(topicsFile, replicationFactor, defaultTopicConfigs);
            reconcileTopics(admin, desiredTopics, existingTopics, driftOnly, allowPartitionExpansion, drifts);

            if (!skipAcls && Files.exists(aclsFile)) {
                List<AclBinding> desiredAcls = desiredAcls(aclsFile);
                if (!driftOnly) {
                    syncUsers(admin, desiredAcls);
                }
                reconcileAcls(admin, desiredAcls, driftOnly, drifts);
            }

            if (!drifts.isEmpty()) {
                log("PHÁT HIỆN " + drifts.size() + " SAI LỆCH / CHẶN AN TOÀN:");
                for (String d : drifts) {
                    System.err.println("[kafka-init] DRIFT: " + d);
                }
                System.exit(EXIT_DRIFT);
            }
            if (driftOnly) {
                log("drift-check PASS: 0 sai lệch trên " + desiredTopics.size() + " topic");
            }
        }
    }

    private static final class TopicSpec {
        final String name;
        final int partitions;
        final short replicationFactor;
        final Map<String, String> configs;

        TopicSpec(String name, int partitions, short replicationFactor, Map<String, String> configs) {
            this.name = name;
            this.partitions = partitions;
            this.replicationFactor = replicationFactor;
            this.configs = configs;
        }
    }

    /** Dòng: tên  số-partition  [cấu hình a=b,c=d]. */
    private static Map<String, TopicSpec> loadTopicSpecs(
            Path file, short defaultRf, Map<String, String> defaultConfigs) throws Exception {
        Map<String, TopicSpec> specs = new LinkedHashMap<>();
        for (String[] cols : rows(file)) {
            String name = cols[0];
            int partitions = cols.length > 1 ? Integer.parseInt(cols[1]) : 1;
            if (partitions < 1) {
                fail("topic " + name + " có số partition không hợp lệ: " + partitions);
            }
            Map<String, String> configs = new LinkedHashMap<>(defaultConfigs);
            if (cols.length > 2) {
                for (String pair : cols[2].split(",")) {
                    String trimmed = pair.trim();
                    if (trimmed.isEmpty()) {
                        continue;
                    }
                    String[] kv = trimmed.split("=", 2);
                    if (kv.length != 2 || kv[0].trim().isEmpty()) {
                        fail("cấu hình topic không hợp lệ cho " + name + ": '" + pair + "'");
                    }
                    configs.put(kv[0].trim(), kv[1].trim());
                }
            }
            if (specs.containsKey(name)) {
                fail("topic bị khai báo trùng trong " + file + ": " + name);
            }
            specs.put(name, new TopicSpec(name, partitions, defaultRf, configs));
        }
        return specs;
    }

    private static Set<String> waitForBroker(Admin admin, String bootstrap, long deadline) throws InterruptedException {
        while (true) {
            try {
                return admin.listTopics().names().get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            } catch (ExecutionException | java.util.concurrent.TimeoutException e) {
                Throwable cause = e.getCause() == null ? e : e.getCause();
                if (System.currentTimeMillis() >= deadline) {
                    fail("broker " + bootstrap + " không sẵn sàng: " + cause);
                }
                log("chờ broker " + bootstrap + ": " + cause.getClass().getSimpleName());
                Thread.sleep(3000);
            }
        }
    }

    private static void reconcileTopics(
            Admin admin,
            Map<String, TopicSpec> desired,
            Set<String> existingNames,
            boolean driftOnly,
            boolean allowPartitionExpansion,
            List<String> drifts) throws Exception {

        List<NewTopic> missing = new ArrayList<>();
        List<String> presentNames = new ArrayList<>();
        for (TopicSpec spec : desired.values()) {
            if (!existingNames.contains(spec.name)) {
                if (driftOnly) {
                    drifts.add("topic thiếu: " + spec.name + " (mong muốn partitions=" + spec.partitions
                            + ", RF=" + spec.replicationFactor + ")");
                } else {
                    NewTopic nt = new NewTopic(spec.name, spec.partitions, spec.replicationFactor);
                    if (!spec.configs.isEmpty()) {
                        nt.configs(spec.configs);
                    }
                    missing.add(nt);
                }
            } else {
                presentNames.add(spec.name);
            }
        }

        if (!missing.isEmpty()) {
            for (Map.Entry<String, org.apache.kafka.common.KafkaFuture<Void>> result
                    : admin.createTopics(missing).values().entrySet()) {
                try {
                    result.getValue().get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                    log("đã tạo topic " + result.getKey());
                } catch (ExecutionException e) {
                    if (!(e.getCause() instanceof TopicExistsException)) {
                        throw e;
                    }
                    presentNames.add(result.getKey());
                }
            }
        }

        int expanded = 0;
        int configsUpdated = 0;
        if (!presentNames.isEmpty()) {
            Map<String, TopicDescription> descriptions = admin.describeTopics(presentNames)
                    .allTopicNames().get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            List<ConfigResource> resources = presentNames.stream()
                    .map(n -> new ConfigResource(ConfigResource.Type.TOPIC, n))
                    .collect(Collectors.toList());
            Map<ConfigResource, Config> liveConfigs = admin.describeConfigs(resources)
                    .all().get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);

            Map<String, NewPartitions> expansions = new LinkedHashMap<>();
            Map<ConfigResource, Collection<AlterConfigOp>> configAlters = new LinkedHashMap<>();

            for (String name : presentNames) {
                TopicSpec spec = desired.get(name);
                TopicDescription desc = descriptions.get(name);
                int actualPartitions = desc.partitions().size();

                // 1. Kiểm tra số partition
                if (actualPartitions > spec.partitions) {
                    drifts.add("topic " + name + " có actual partitions=" + actualPartitions
                            + " > desired=" + spec.partitions + " (Kafka không hỗ trợ giảm partition)");
                } else if (actualPartitions < spec.partitions) {
                    if (driftOnly) {
                        drifts.add("topic " + name + " lệch partition: actual=" + actualPartitions
                                + ", desired=" + spec.partitions);
                    } else if (!allowPartitionExpansion) {
                        drifts.add("topic " + name + " cần mở rộng partition " + actualPartitions
                                + " -> " + spec.partitions
                                + " nhưng ALLOW_PARTITION_EXPANSION=false (cần xác nhận partition key & kế hoạch migration)");
                    } else {
                        expansions.put(name, NewPartitions.increaseTo(spec.partitions));
                    }
                }

                // 2. Kiểm tra replication factor và ISR health
                int minIsrExpected = spec.configs.containsKey("min.insync.replicas")
                        ? Integer.parseInt(spec.configs.get("min.insync.replicas"))
                        : 1;
                Set<Integer> observedRfs = new TreeSet<>();
                int underReplicated = 0;
                for (TopicPartitionInfo p : desc.partitions()) {
                    observedRfs.add(p.replicas().size());
                    if (p.isr().size() < Math.min(spec.replicationFactor, p.replicas().size())
                            || p.isr().size() < minIsrExpected) {
                        underReplicated++;
                    }
                }
                if (observedRfs.size() != 1 || !observedRfs.contains((int) spec.replicationFactor)) {
                    drifts.add("topic " + name + " lệch replication factor: actual=" + observedRfs
                            + ", desired=" + spec.replicationFactor + " (cần partition reassignment)");
                }
                if (driftOnly && underReplicated > 0) {
                    drifts.add("topic " + name + " có " + underReplicated + " partition under-replicated (ISR < RF/min.ISR)");
                }

                // 3. Kiểm tra và đồng bộ cấu hình động
                ConfigResource resource = new ConfigResource(ConfigResource.Type.TOPIC, name);
                Config liveConfig = liveConfigs.get(resource);
                List<AlterConfigOp> ops = new ArrayList<>();
                for (Map.Entry<String, String> entry : spec.configs.entrySet()) {
                    String key = entry.getKey();
                    String want = entry.getValue();
                    ConfigEntry current = liveConfig.get(key);
                    String actual = current == null ? null : current.value();
                    if (!want.equals(actual)) {
                        if (driftOnly) {
                            drifts.add("topic " + name + " lệch config " + key
                                    + ": actual=" + actual + ", desired=" + want);
                        } else {
                            ops.add(new AlterConfigOp(new ConfigEntry(key, want), AlterConfigOp.OpType.SET));
                            log("cập nhật config " + name + ": " + key + " " + actual + " -> " + want);
                        }
                    }
                }
                if (!ops.isEmpty()) {
                    configAlters.put(resource, ops);
                }
            }

            if (!expansions.isEmpty()) {
                admin.createPartitions(expansions).all().get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                expanded = expansions.size();
                for (Map.Entry<String, NewPartitions> e : expansions.entrySet()) {
                    log("đã mở rộng partition topic " + e.getKey() + " -> " + e.getValue().totalCount());
                }
            }

            if (!configAlters.isEmpty()) {
                admin.incrementalAlterConfigs(configAlters).all().get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
                configsUpdated = configAlters.size();
            }
        }

        log("topic: tạo=" + missing.size() + ", đã có=" + presentNames.size()
                + ", mở rộng partition=" + expanded + ", cập nhật config=" + configsUpdated);
    }

    /** Dòng: principal  tài-nguyên  thao-tác[,thao-tác]  tên... */
    private static List<AclBinding> desiredAcls(Path file) throws Exception {
        Set<AclBinding> bindings = new LinkedHashSet<>();
        for (String[] cols : rows(file)) {
            if (cols.length < 3) {
                fail("dòng ACL thiếu cột: " + String.join(" ", cols));
            }
            String principal = "User:" + cols[0];
            ResourceType type;
            PatternType pattern = PatternType.LITERAL;
            switch (cols[1]) {
                case "topic": type = ResourceType.TOPIC; break;
                case "topic-prefixed": type = ResourceType.TOPIC; pattern = PatternType.PREFIXED; break;
                case "group": type = ResourceType.GROUP; break;
                case "group-prefixed": type = ResourceType.GROUP; pattern = PatternType.PREFIXED; break;
                case "cluster": type = ResourceType.CLUSTER; break;
                default: fail("tài nguyên lạ '" + cols[1] + "' của " + cols[0]); return null;
            }
            List<String> names = type == ResourceType.CLUSTER
                    ? Collections.singletonList("kafka-cluster") : Arrays.asList(cols).subList(3, cols.length);
            if (names.isEmpty()) {
                fail("dòng ACL không có tên tài nguyên: " + String.join(" ", cols));
            }
            for (String op : cols[2].split(",")) {
                AclOperation operation = operation(op);
                for (String name : names) {
                    bindings.add(new AclBinding(new ResourcePattern(type, name, pattern),
                            new AccessControlEntry(principal, "*", operation, AclPermissionType.ALLOW)));
                }
            }
        }
        return new ArrayList<>(bindings);
    }

    private static void syncUsers(Admin admin, List<AclBinding> desired) throws Exception {
        boolean reset = "true".equalsIgnoreCase(env("SCRAM_RESET", "false"));
        int iterations = Integer.parseInt(env("SCRAM_ITERATIONS", "8192"));
        Map<String, UserScramCredentialsDescription> users =
                admin.describeUserScramCredentials().all().get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        Set<String> principals = desired.stream()
                .map(b -> b.entry().principal().substring("User:".length()))
                .collect(Collectors.toCollection(TreeSet::new));
        List<UserScramCredentialAlteration> upserts = new ArrayList<>();
        for (String principal : principals) {
            String variable = "SCRAM_PASSWORD_" + principal.toUpperCase(Locale.ROOT).replace('-', '_');
            String password = System.getenv(variable);
            if (password == null || password.isEmpty()) {
                fail("thiếu " + variable + " cho principal " + principal);
            }
            UserScramCredentialsDescription current = users.get(principal);
            boolean present = current != null && current.credentialInfos().stream()
                    .anyMatch(info -> info.mechanism() == ScramMechanism.SCRAM_SHA_512);
            if (reset || !present) {
                upserts.add(new UserScramCredentialUpsertion(principal,
                        new ScramCredentialInfo(ScramMechanism.SCRAM_SHA_512, iterations), password));
                log("đặt credential SCRAM-SHA-512 cho " + principal);
            }
        }
        if (!upserts.isEmpty()) {
            admin.alterUserScramCredentials(upserts).all().get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
        }
        log("user: " + principals.size() + " principal, đặt " + upserts.size() + " credential");
    }

    private static void reconcileAcls(Admin admin, List<AclBinding> desired, boolean driftOnly, List<String> drifts)
            throws Exception {
        Set<AclBinding> existing = admin.describeAcls(AclBindingFilter.ANY).values()
                .get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS).stream()
                .filter(b -> b.entry().permissionType() == AclPermissionType.ALLOW && "*".equals(b.entry().host()))
                .collect(Collectors.toSet());
        Set<AclBinding> wanted = new LinkedHashSet<>(desired);
        List<AclBinding> missing = desired.stream().filter(b -> !existing.contains(b)).collect(Collectors.toList());
        List<AclBinding> stale = existing.stream().filter(b -> !wanted.contains(b))
                .sorted(Comparator.comparing(AclBinding::toString)).collect(Collectors.toList());
        if (driftOnly) {
            for (AclBinding b : missing) {
                drifts.add("ACL thiếu: " + describe(b));
            }
            for (AclBinding b : stale) {
                drifts.add("ACL dư thừa: " + describe(b));
            }
            log("acl (drift-check): mong muốn=" + desired.size() + ", thiếu=" + missing.size() + ", dư=" + stale.size());
            return;
        }
        if (!missing.isEmpty()) {
            admin.createAcls(missing).all().get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            missing.forEach(b -> log("thêm " + describe(b)));
        }
        if (!stale.isEmpty()) {
            admin.deleteAcls(stale.stream().map(AclBinding::toFilter).collect(Collectors.toList()))
                    .all().get(CALL_TIMEOUT_SECONDS, TimeUnit.SECONDS);
            stale.forEach(b -> log("xoá " + describe(b)));
        }
        log("acl: " + desired.size() + " mong muốn, thêm " + missing.size() + ", xoá " + stale.size());
    }

    /** {@code DescribeConfigs} → {@link AclOperation#DESCRIBE_CONFIGS}. */
    private static AclOperation operation(String name) {
        String constant = name.replaceAll("([a-z])([A-Z])", "$1_$2").toUpperCase(Locale.ROOT);
        try {
            AclOperation operation = AclOperation.valueOf(constant);
            if (operation != AclOperation.UNKNOWN && operation != AclOperation.ANY) {
                return operation;
            }
        } catch (IllegalArgumentException ignored) {
            // báo lỗi bên dưới
        }
        fail("thao tác ACL lạ: " + name);
        return null;
    }

    private static String describe(AclBinding b) {
        return b.entry().principal() + " " + b.entry().operation() + " "
                + b.pattern().resourceType() + "(" + b.pattern().patternType() + "):" + b.pattern().name();
    }

    /** Dòng không trống sau khi bỏ comment, tách theo khoảng trắng. */
    private static List<String[]> rows(Path file) throws Exception {
        List<String[]> rows = new ArrayList<>();
        for (String line : Files.readAllLines(file)) {
            int hash = line.indexOf('#');
            String content = (hash >= 0 ? line.substring(0, hash) : line).trim();
            if (!content.isEmpty()) {
                rows.add(content.split("\\s+"));
            }
        }
        return rows;
    }

    private static String jaas(String user, String password) {
        return "org.apache.kafka.common.security.scram.ScramLoginModule required username=\"" + user
                + "\" password=\"" + password + "\";";
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isEmpty()) {
            fail("thiếu biến " + name);
        }
        return value;
    }

    private static void log(String message) {
        System.out.println("[kafka-init] " + message);
    }

    private static void fail(String message) {
        System.err.println("[kafka-init] " + message);
        System.exit(1);
    }
}
