package com.ecommerce.inventory.integration;

import com.ecommerce.inventory.verification.OutboxVerifier;
import com.ecommerce.inventory.verification.VerificationStore;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.common.TopicPartition;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import java.nio.charset.StandardCharsets;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

class OutboxVerificationIT extends AbstractIntegrationTest {
    @Autowired VerificationStore verifier;
    private final TopicPartition partition = new TopicPartition("t.inventory.stock.events.v1", 0);

    private ConsumerRecord<String,String> event(long sequence, long offset) {
        String id = UUID.randomUUID().toString();
        String payload = "{\"id\":\""+id+"\",\"type\":\"fixture.v1\",\"sequence\":"+sequence+",\"data\":{\"value\":1}}";
        jdbc.update("INSERT INTO published_event(sequence,event_id,topic,message_key,event_type,payload,created_at) VALUES (?,?::uuid,?,'key','fixture.v1',?::jsonb,now())", sequence,id,partition.topic(),payload);
        var record = new ConsumerRecord<>(partition.topic(), 0, offset, "key", payload);
        record.headers().add("id", id.getBytes(StandardCharsets.UTF_8));
        record.headers().add("ce_type", "fixture.v1".getBytes(StandardCharsets.UTF_8));
        record.headers().add("ce_sequence", Long.toString(sequence).getBytes(StandardCharsets.UTF_8));
        return record;
    }

    private long initialize() {
        long token = verifier.acquire("owner");
        verifier.initialize("owner", token, Map.of(partition,"cluster/topic-id"), Map.of(partition,0L));
        return token;
    }

    private long watermark() { return jdbc.queryForObject("SELECT kafka_verified_sequence FROM export_retention", Long.class); }

    @Test void remembersOutOfOrderEvidenceAndAdvancesOnlyAcrossExistingCompletePrefix() {
        var first = event(1,0); var middle = event(3,1); var last = event(5,2);
        long token = initialize();
        verifier.accept("owner",token,List.of(last),Map.of(partition,3L));
        assertThat(watermark()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_verification_evidence",Integer.class)).isEqualTo(1);
        verifier.accept("owner",token,List.of(first),Map.of(partition,3L));
        assertThat(watermark()).isEqualTo(1);
        verifier.accept("owner",token,List.of(middle),Map.of(partition,3L));
        assertThat(watermark()).isEqualTo(5);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_verification_evidence",Integer.class)).isZero();
    }

    @Test void conflictRollsBackEarlierEvidenceCheckpointAndWatermarkInSameBatch() {
        var first = event(1,0); var bad = event(2,1);
        bad.headers().remove("ce_sequence");
        long token = initialize();
        assertThatThrownBy(() -> verifier.accept("owner",token,List.of(first,bad),Map.of(partition,2L))).hasMessageContaining("conflicts");
        assertThat(watermark()).isZero();
        assertThat(verifier.checkpoints().get(partition).nextOffset()).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM outbox_verification_evidence",Integer.class)).isZero();
        bad.headers().add("ce_sequence","2".getBytes(StandardCharsets.UTF_8));
        verifier.accept("owner",token,List.of(first,bad),Map.of(partition,2L));
        assertThat(watermark()).isEqualTo(2);
    }

    @Test void databaseFailureAfterValidationRollsBackAllProgressAndRetryIsSafe() {
        var first = event(1,0); long token = initialize();
        var missingPartition = new TopicPartition(partition.topic(),99);
        assertThatThrownBy(() -> verifier.accept("owner",token,List.of(first),Map.of(missingPartition,1L))).hasMessageContaining("checkpoint");
        assertThat(watermark()).isZero();
        assertThat(verifier.checkpoints().get(partition).nextOffset()).isZero();
        verifier.accept("owner",token,List.of(first),Map.of(partition,1L));
        verifier.accept("owner",token,List.of(first),Map.of(partition,1L));
        assertThat(watermark()).isEqualTo(1);
        assertThat(verifier.checkpoints().get(partition).nextOffset()).isEqualTo(1);
    }

    @Test void expiredOwnerCannotWriteAfterTakeover() {
        var first = event(1,0); long old = initialize();
        assertThat(verifier.acquire("standby")).isNull();
        jdbc.update("UPDATE worker_lease SET expires_at='epoch' WHERE lease_name='outbox-verifier'");
        long next = verifier.acquire("standby");
        assertThat(next).isGreaterThan(old);
        assertThatThrownBy(() -> verifier.accept("owner",old,List.of(first),Map.of(partition,1L))).hasMessageContaining("lease lost");
        verifier.accept("standby",next,List.of(first),Map.of(partition,1L));
        assertThat(watermark()).isEqualTo(1);
    }

    @Test void checkpointRegressionAndUnknownSourcesFailClosed() {
        var first=event(1,0); long token=initialize();
        verifier.accept("owner",token,List.of(first),Map.of(partition,1L));
        assertThatThrownBy(() -> verifier.accept("owner",token,List.of(),Map.of(partition,0L))).hasMessageContaining("checkpoint");
        var unknown=new ConsumerRecord<>(partition.topic(),0,1,"key","{\"sequence\":2}");
        assertThatThrownBy(() -> verifier.accept("owner",token,List.of(unknown),Map.of(partition,2L))).hasMessageContaining("no retained source");
        assertThat(verifier.checkpoints().get(partition).nextOffset()).isEqualTo(1);
    }

    @Test void rejectsRetentionOvertakeAndLogTruncationWithoutResettingOffset() {
        assertThatThrownBy(() -> OutboxVerifier.requireAvailable(10,11,20)).hasMessageContaining("outside retained log");
        assertThatThrownBy(() -> OutboxVerifier.requireAvailable(21,11,20)).hasMessageContaining("outside retained log");
        assertThatCode(() -> OutboxVerifier.requireAvailable(20,11,20)).doesNotThrowAnyException();
    }

    @Test void compactsLargeAlreadyProvenPrefixInBoundedTransactions() {
        jdbc.update("""
            INSERT INTO published_event(sequence,event_id,topic,message_key,event_type,payload,created_at)
            SELECT n,md5(n::text)::uuid,?,'key','fixture.v1','{}'::jsonb,now() FROM generate_series(1,10001) n
            """,partition.topic());
        jdbc.update("INSERT INTO outbox_verification_evidence(sequence,event_id) SELECT sequence,event_id FROM published_event");
        long token=initialize();
        assertThat(verifier.accept("owner",token,List.of(),Map.of(partition,0L))).isTrue();
        assertThat(watermark()).isEqualTo(10000);
        assertThat(verifier.accept("owner",token,List.of(),Map.of(partition,0L))).isFalse();
        assertThat(watermark()).isEqualTo(10001);
    }

    @Test void enforcesRecordBudgetAndFencesReacquisitionBySameOwner() {
        var record=event(1,0); long old=initialize();
        assertThatThrownBy(() -> verifier.accept("owner",old,Collections.nCopies(501,record),Map.of(partition,1L)))
            .isInstanceOf(IllegalArgumentException.class);
        jdbc.update("UPDATE worker_lease SET expires_at='epoch' WHERE lease_name='outbox-verifier'");
        long next=verifier.acquire("owner");
        assertThat(next).isGreaterThan(old);
        assertThatThrownBy(() -> verifier.accept("owner",old,List.of(record),Map.of(partition,1L))).hasMessageContaining("lease lost");
        assertThat(watermark()).isZero();
    }

    @Test void resolvedBootstrapHistoryDoesNotAlertAgainForNewTraffic() throws Exception {
        var first=event(1,5);
        long token=verifier.acquire("owner");
        verifier.initialize("owner",token,Map.of(partition,"cluster/topic-id"),Map.of(partition,5L));
        var meters=new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        new OutboxVerifier(verifier,jdbc,meters,new org.springframework.core.env.StandardEnvironment(),false);
        assertThat(meters.get("inventory_outbox_verifier_bootstrap_gaps").gauge().value()).isEqualTo(1);
        verifier.accept("owner",token,List.of(first),Map.of(partition,6L));
        event(2,6);
        verifier.initialize("owner",token,Map.of(partition,"cluster/topic-id"),Map.of(partition,5L));
        assertThat(meters.get("inventory_outbox_verifier_bootstrap_gaps").gauge().value()).isZero();
    }
}
