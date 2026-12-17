CREATE TABLE sys_user (
    id BIGINT UNSIGNED AUTO_INCREMENT PRIMARY KEY,
    username VARCHAR(64) NOT NULL,
    password_hash VARCHAR(255) NOT NULL,
    role_code VARCHAR(24) NOT NULL,
    customer_id BIGINT UNSIGNED NULL,
    status VARCHAR(16) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    updated_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_sys_user_username (username),
    KEY ix_sys_user_customer_status (customer_id, status),
    CONSTRAINT fk_sys_user_customer FOREIGN KEY (customer_id) REFERENCES customer (id),
    CONSTRAINT chk_sys_user_status CHECK (status IN ('ACTIVE', 'INACTIVE')),
    CONSTRAINT chk_sys_user_role_customer CHECK (
        (role_code = 'CUSTOMER' AND customer_id IS NOT NULL)
        OR (role_code IN ('SUPPORT', 'SUPERVISOR') AND customer_id IS NULL)
    )
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
