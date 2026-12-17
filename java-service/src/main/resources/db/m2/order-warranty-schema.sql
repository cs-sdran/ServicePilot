CREATE TABLE customer (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    customer_no VARCHAR(32) NOT NULL,
    display_name VARCHAR(100) NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_customer_no (customer_no),
    CONSTRAINT chk_customer_status CHECK (status IN ('ACTIVE', 'INACTIVE'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE product (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    sku VARCHAR(64) NOT NULL,
    name VARCHAR(150) NOT NULL,
    model VARCHAR(64) NOT NULL,
    status VARCHAR(16) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_product_sku (sku),
    CONSTRAINT chk_product_status CHECK (status IN ('ACTIVE', 'INACTIVE'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE orders (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    order_no VARCHAR(32) NOT NULL,
    customer_id BIGINT UNSIGNED NOT NULL,
    status VARCHAR(24) NOT NULL,
    placed_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_orders_order_no (order_no),
    KEY ix_orders_customer_status (customer_id, status),
    CONSTRAINT fk_orders_customer FOREIGN KEY (customer_id) REFERENCES customer (id),
    CONSTRAINT chk_orders_status CHECK (status IN ('PLACED', 'PARTIALLY_SIGNED', 'SIGNED', 'CANCELLED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE warranty_policy (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    product_id BIGINT UNSIGNED NOT NULL,
    policy_code VARCHAR(48) NOT NULL,
    version INT UNSIGNED NOT NULL,
    term_months SMALLINT UNSIGNED NOT NULL,
    effective_from DATE NOT NULL,
    effective_to DATE NULL,
    source_ref VARCHAR(160) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_warranty_policy_version (policy_code, version),
    UNIQUE KEY uq_warranty_policy_product (id, product_id),
    KEY ix_warranty_policy_product_effective_from (product_id, effective_from),
    CONSTRAINT fk_warranty_policy_product FOREIGN KEY (product_id) REFERENCES product (id),
    CONSTRAINT chk_warranty_policy_effective_range CHECK (effective_to IS NULL OR effective_to > effective_from)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;

CREATE TABLE order_item (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    order_id BIGINT UNSIGNED NOT NULL,
    line_no SMALLINT UNSIGNED NOT NULL,
    product_id BIGINT UNSIGNED NOT NULL,
    product_name_snapshot VARCHAR(150) NOT NULL,
    model_snapshot VARCHAR(64) NOT NULL,
    quantity SMALLINT UNSIGNED NOT NULL,
    status VARCHAR(24) NOT NULL,
    delivered_at DATETIME(6) NULL,
    warranty_policy_id BIGINT UNSIGNED NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_order_item_line (order_id, line_no),
    KEY ix_order_item_product_status (product_id, status),
    KEY ix_order_item_warranty_policy_product (warranty_policy_id, product_id),
    CONSTRAINT fk_order_item_order FOREIGN KEY (order_id) REFERENCES orders (id),
    CONSTRAINT fk_order_item_product FOREIGN KEY (product_id) REFERENCES product (id),
    CONSTRAINT fk_order_item_warranty_policy FOREIGN KEY (warranty_policy_id, product_id)
        REFERENCES warranty_policy (id, product_id),
    CONSTRAINT chk_order_item_line_no CHECK (line_no > 0),
    CONSTRAINT chk_order_item_quantity CHECK (quantity > 0),
    CONSTRAINT chk_order_item_status CHECK (status IN ('PENDING_SIGNATURE', 'SIGNED', 'CANCELLED'))
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
