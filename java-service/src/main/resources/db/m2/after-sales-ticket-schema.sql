CREATE TABLE after_sales_ticket (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    ticket_no VARCHAR(32) NOT NULL,
    order_item_id BIGINT UNSIGNED NOT NULL,
    device_instance_id BIGINT UNSIGNED NOT NULL,
    fault_summary VARCHAR(1000) NOT NULL,
    recommendation VARCHAR(2000) NULL,
    status VARCHAR(24) NOT NULL DEFAULT 'OPEN',
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_after_sales_ticket_no (ticket_no),
    KEY ix_after_sales_ticket_order_item_created (order_item_id, created_at),
    KEY ix_after_sales_ticket_status_updated (status, updated_at, id),
    KEY ix_after_sales_ticket_device_item (device_instance_id, order_item_id),
    CONSTRAINT fk_after_sales_ticket_order_item FOREIGN KEY (order_item_id) REFERENCES order_item (id),
    CONSTRAINT fk_after_sales_ticket_device_item FOREIGN KEY (device_instance_id, order_item_id)
        REFERENCES device_instance (device_instance_id, order_item_id),
    CONSTRAINT chk_after_sales_ticket_status CHECK (status IN ('OPEN', 'IN_PROGRESS', 'RESOLVED', 'CLOSED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
