CREATE TABLE agent_feedback (
    id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin PRIMARY KEY,
    task_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
    user_id BIGINT UNSIGNED NOT NULL,
    rating TINYINT UNSIGNED NOT NULL,
    category VARCHAR(24) NOT NULL,
    created_at DATETIME(6) NOT NULL,
    UNIQUE KEY uq_agent_feedback_task_user (task_id, user_id),
    FOREIGN KEY (task_id) REFERENCES agent_task(id),
    FOREIGN KEY (user_id) REFERENCES sys_user(id),
    CHECK (rating BETWEEN 1 AND 5)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4;

ALTER TABLE agent_bad_case DROP FOREIGN KEY agent_bad_case_ibfk_1;
ALTER TABLE agent_bad_case
    MODIFY event_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD COLUMN feedback_id CHAR(36) CHARACTER SET ascii COLLATE ascii_bin NULL,
    ADD UNIQUE KEY uq_bad_case_feedback (feedback_id),
    ADD CONSTRAINT fk_bad_case_event FOREIGN KEY (event_id) REFERENCES agent_event(id),
    ADD CONSTRAINT fk_bad_case_feedback FOREIGN KEY (feedback_id) REFERENCES agent_feedback(id),
    ADD CONSTRAINT chk_bad_case_source CHECK ((event_id IS NULL) <> (feedback_id IS NULL));
