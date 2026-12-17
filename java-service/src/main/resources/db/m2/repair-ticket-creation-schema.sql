CREATE TABLE ticket_action (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    ticket_id BIGINT UNSIGNED NOT NULL,
    actor_user_id BIGINT UNSIGNED NOT NULL,
    action_code VARCHAR(24) NOT NULL,
    from_status VARCHAR(24) NULL,
    to_status VARCHAR(24) NOT NULL,
    note VARCHAR(1000) NULL,
    acted_at DATETIME(6) NOT NULL,
    KEY ix_ticket_action_history (ticket_id, acted_at, id),
    KEY ix_ticket_action_actor (actor_user_id),
    CONSTRAINT fk_ticket_action_ticket FOREIGN KEY (ticket_id) REFERENCES after_sales_ticket (id),
    CONSTRAINT fk_ticket_action_actor FOREIGN KEY (actor_user_id) REFERENCES sys_user (id),
    CONSTRAINT chk_ticket_action_to_status CHECK (to_status IN ('OPEN', 'IN_PROGRESS', 'RESOLVED', 'CLOSED')),
    CONSTRAINT chk_ticket_action_transition CHECK (
        (action_code = 'CREATED' AND from_status IS NULL AND to_status = 'OPEN')
        OR (action_code = 'STATUS_CHANGED' AND from_status IS NOT NULL
            AND from_status IN ('OPEN', 'IN_PROGRESS', 'RESOLVED', 'CLOSED') AND from_status <> to_status)
    )
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE idempotency_record (
    scope_key VARCHAR(100) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    operation VARCHAR(48) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    idempotency_key VARCHAR(80) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    request_digest BINARY(32) NOT NULL,
    response_status SMALLINT UNSIGNED NOT NULL,
    response_json JSON NOT NULL,
    created_at DATETIME(6) NOT NULL,
    PRIMARY KEY (scope_key, operation, idempotency_key)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
