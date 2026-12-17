ALTER TABLE agent_task DROP CHECK chk_agent_task_status,
    ADD CONSTRAINT chk_agent_task_status
        CHECK (status IN ('QUEUED','RUNNING','WAITING_CUSTOMER','WAITING_APPROVAL','SUCCEEDED','FAILED'));

CREATE TABLE refund_policy (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    product_id BIGINT UNSIGNED NOT NULL,
    policy_code VARCHAR(48) NOT NULL,
    version INT UNSIGNED NOT NULL,
    window_days SMALLINT UNSIGNED NOT NULL,
    effective_from DATE NOT NULL,
    effective_to DATE NULL,
    source_ref VARCHAR(160) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_refund_policy_version (policy_code, version),
    KEY ix_refund_policy_effective (product_id, effective_from),
    FOREIGN KEY (product_id) REFERENCES product(id),
    CHECK (version > 0),
    CHECK (effective_to IS NULL OR effective_from < effective_to)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE refund_application (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    application_no VARCHAR(32) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    order_item_id BIGINT UNSIGNED NOT NULL,
    requested_quantity SMALLINT UNSIGNED NOT NULL,
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    wait_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    refund_policy_id BIGINT UNSIGNED NOT NULL,
    eligibility_snapshot JSON NOT NULL,
    reason VARCHAR(1000) NOT NULL,
    status VARCHAR(24) NOT NULL,
    blocking_order_item_id BIGINT UNSIGNED GENERATED ALWAYS AS (
        CASE WHEN status IN ('PENDING_APPROVAL','APPROVED') THEN order_item_id ELSE NULL END
    ) STORED,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_refund_application_no (application_no),
    UNIQUE KEY uq_refund_task (task_id),
    UNIQUE KEY uq_refund_wait (wait_id),
    UNIQUE KEY uq_refund_blocking_item (blocking_order_item_id),
    KEY ix_refund_item_history (order_item_id, created_at, id),
    KEY ix_refund_pending (status, created_at, id),
    FOREIGN KEY (order_item_id) REFERENCES order_item(id),
    FOREIGN KEY (task_id) REFERENCES agent_task(id),
    FOREIGN KEY (refund_policy_id) REFERENCES refund_policy(id),
    CHECK (status IN ('PENDING_APPROVAL','APPROVED','REJECTED')),
    CHECK (requested_quantity > 0)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

CREATE TABLE approval_record (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    application_id BIGINT UNSIGNED NOT NULL,
    approver_user_id BIGINT UNSIGNED NOT NULL,
    decision VARCHAR(16) NOT NULL,
    reason VARCHAR(1000) NOT NULL,
    decided_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_refund_approval (application_id),
    KEY ix_refund_approver (approver_user_id, decided_at, id),
    FOREIGN KEY (application_id) REFERENCES refund_application(id),
    FOREIGN KEY (approver_user_id) REFERENCES sys_user(id),
    CHECK (decision IN ('APPROVED','REJECTED'))
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;
