CREATE TABLE device_instance (
    device_instance_id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    order_item_id BIGINT UNSIGNED NOT NULL,
    serial_number VARCHAR(64) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_device_instance_serial_number (serial_number),
    UNIQUE KEY uq_device_instance_order_item (device_instance_id, order_item_id),
    KEY ix_device_instance_order_item_device (order_item_id, device_instance_id),
    CONSTRAINT fk_device_instance_order_item FOREIGN KEY (order_item_id) REFERENCES order_item (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
