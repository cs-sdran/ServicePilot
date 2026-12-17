CREATE TABLE ticket_archive (
    ticket_id BIGINT UNSIGNED PRIMARY KEY,
    actor_user_id BIGINT UNSIGNED NOT NULL,
    archived_at DATETIME(6) NOT NULL,
    CONSTRAINT fk_ticket_archive_ticket FOREIGN KEY (ticket_id) REFERENCES after_sales_ticket (id),
    CONSTRAINT fk_ticket_archive_actor FOREIGN KEY (actor_user_id) REFERENCES sys_user (id)
) ENGINE = InnoDB DEFAULT CHARSET = utf8mb4;
