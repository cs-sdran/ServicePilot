ALTER TABLE agent_task DROP CHECK chk_agent_task_status,
    ADD CONSTRAINT chk_agent_task_status CHECK (status IN ('QUEUED','RUNNING','WAITING_CUSTOMER','SUCCEEDED','FAILED'));

ALTER TABLE agent_outbox DROP INDEX uq_agent_start,
    ADD COLUMN dispatch_key VARCHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL DEFAULT 'START',
    ADD UNIQUE KEY uq_agent_dispatch (task_id, dispatch_key);

CREATE TABLE agent_input (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    wait_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    wait_seq BIGINT UNSIGNED NOT NULL,
    submitted_by BIGINT UNSIGNED NOT NULL,
    input_kind VARCHAR(32) NOT NULL,
    input_json JSON NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_agent_input_wait (task_id, wait_id),
    UNIQUE KEY uq_agent_input_wait_sequence (task_id, wait_seq),
    FOREIGN KEY (task_id) REFERENCES agent_task(id),
    FOREIGN KEY (submitted_by) REFERENCES sys_user(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE repair_confirmation (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    order_no VARCHAR(32) NOT NULL,
    order_item_id BIGINT UNSIGNED NOT NULL,
    device_instance_id BIGINT UNSIGNED NOT NULL,
    draft_version INT UNSIGNED NOT NULL,
    product_snapshot JSON NOT NULL,
    serial_number_snapshot VARCHAR(64) NOT NULL,
    fault_summary VARCHAR(1000) NOT NULL,
    recommendation VARCHAR(2000) NOT NULL,
    content_digest BINARY(32) NOT NULL,
    status VARCHAR(16) NOT NULL,
    decided_by BIGINT UNSIGNED NULL,
    decided_at DATETIME(6) NULL,
    expires_at DATETIME(6) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_repair_draft_version (task_id, draft_version),
    UNIQUE KEY uq_confirmation_device (id, order_item_id, device_instance_id),
    KEY ix_repair_draft_expiration (status, expires_at),
    FOREIGN KEY (task_id) REFERENCES agent_task(id),
    FOREIGN KEY (order_item_id) REFERENCES order_item(id),
    FOREIGN KEY (device_instance_id, order_item_id) REFERENCES device_instance(device_instance_id, order_item_id),
    FOREIGN KEY (decided_by) REFERENCES sys_user(id),
    CHECK (status IN ('PENDING','CONFIRMED','DECLINED','SUPERSEDED','EXPIRED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE after_sales_ticket ADD COLUMN confirmation_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD UNIQUE KEY uq_ticket_confirmation (confirmation_id),
    ADD CONSTRAINT fk_ticket_confirmation FOREIGN KEY (confirmation_id, order_item_id, device_instance_id)
        REFERENCES repair_confirmation(id, order_item_id, device_instance_id);

ALTER TABLE ticket_action ADD COLUMN task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD CONSTRAINT fk_ticket_action_agent_task FOREIGN KEY (task_id) REFERENCES agent_task(id);

CREATE TABLE agent_bad_case (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    category VARCHAR(32) NOT NULL,
    input_summary JSON NOT NULL,
    expected_summary JSON NOT NULL,
    actual_summary JSON NOT NULL,
    review_required BOOLEAN NOT NULL,
    root_cause VARCHAR(1000) NULL,
    improvement VARCHAR(1000) NULL,
    regression_result VARCHAR(1000) NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_bad_case_event (event_id),
    FOREIGN KEY (event_id) REFERENCES agent_event(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE agent_warranty_assessment (
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    order_no VARCHAR(32) NOT NULL,
    order_item_id BIGINT UNSIGNED NOT NULL,
    assessment_json JSON NOT NULL,
    created_at DATETIME(6) NOT NULL,
    FOREIGN KEY (task_id) REFERENCES agent_task(id),
    FOREIGN KEY (order_item_id) REFERENCES order_item(id)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
