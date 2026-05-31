ALTER TABLE stored_attachment ADD COLUMN elapsed_ms      BIGINT;
ALTER TABLE stored_attachment ADD COLUMN response_status VARCHAR(20);
ALTER TABLE stored_attachment ADD COLUMN response_body   VARCHAR(2000);
