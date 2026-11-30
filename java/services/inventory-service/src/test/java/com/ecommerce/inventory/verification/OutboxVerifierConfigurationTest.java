package com.ecommerce.inventory.verification;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.env.SystemEnvironmentPropertySource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class OutboxVerifierConfigurationTest {
    @TempDir Path directory;

    @Test void usesComposeSaslEnvironmentAndResolvesCredentialPlaceholders() throws Exception {
        var env=new StandardEnvironment();
        env.getPropertySources().addFirst(new SystemEnvironmentPropertySource("fixture",Map.of(
            "SPRING_KAFKA_SECURITY_PROTOCOL","SASL_PLAINTEXT",
            "SPRING_KAFKA_PROPERTIES_SASL_MECHANISM","SCRAM-SHA-512",
            "KAFKA_SASL_USERNAME","fixture-reader",
            "SPRING_KAFKA_PROPERTIES_SASL_JAAS_CONFIG","module required username=\"${KAFKA_SASL_USERNAME}\";")));
        var p=OutboxVerifier.connectionProperties(env);
        assertThat(p.getProperty("security.protocol")).isEqualTo("SASL_PLAINTEXT");
        assertThat(p.getProperty("sasl.mechanism")).isEqualTo("SCRAM-SHA-512");
        assertThat(p.getProperty("sasl.jaas.config")).contains("fixture-reader").doesNotContain("${");
    }

    @Test void mountedTlsPropertiesOverrideEnvironmentButCannotEnableAutoCommit() throws Exception {
        Path file=directory.resolve("kafka.properties");
        Files.writeString(file,"security.protocol=SASL_SSL\nssl.truststore.location=/run/trust.p12\nenable.auto.commit=true\n");
        var env=new StandardEnvironment();
        env.getPropertySources().addFirst(new SystemEnvironmentPropertySource("fixture",Map.of(
            "INVENTORY_OUTBOX_VERIFIER_KAFKA_PROPERTIES",file.toString(),
            "SPRING_KAFKA_SECURITY_PROTOCOL","PLAINTEXT")));
        var p=OutboxVerifier.connectionProperties(env);
        assertThat(p.getProperty("security.protocol")).isEqualTo("SASL_SSL");
        assertThat(p.getProperty("ssl.truststore.location")).isEqualTo("/run/trust.p12");
        assertThat(p.getProperty("enable.auto.commit")).isEqualTo("false");
    }
}
