ALTER TABLE readiness_publication_task
    ADD COLUMN claimed_at TIMESTAMPTZ,
    ADD COLUMN claim_token UUID;
