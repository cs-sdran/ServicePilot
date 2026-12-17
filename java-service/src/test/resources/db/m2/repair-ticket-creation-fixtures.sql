-- Use only in the disposable integration database. These users cannot password-authenticate.
START TRANSACTION;

INSERT INTO sys_user (id, username, password_hash, role_code, customer_id, status, created_at, updated_at) VALUES
    (7201, 'support-fixture', '!fixture-login-disabled', 'SUPPORT', NULL, 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)),
    (7202, 'support-audit-failure-fixture', '!fixture-login-disabled', 'SUPPORT', NULL, 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)),
    (7203, 'customer-fixture', '!fixture-login-disabled', 'CUSTOMER', 7001, 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)),
    (7204, 'inactive-support-fixture', '!fixture-login-disabled', 'SUPPORT', NULL, 'INACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)),
    (7205, 'second-support-fixture', '!fixture-login-disabled', 'SUPPORT', NULL, 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6));

INSERT INTO orders (id, order_no, customer_id, status, placed_at, updated_at) VALUES
    (4103, 'SP2025121101', 7001, 'CANCELLED', '2025-12-11 00:00:00', '2025-12-11 01:00:00'),
    (4104, 'SP2025121102', 7002, 'SIGNED', '2025-12-11 00:00:00', '2025-12-11 02:00:00');

INSERT INTO order_item (id, order_id, line_no, product_id, product_name_snapshot, model_snapshot,
                        quantity, status, delivered_at, warranty_policy_id, updated_at) VALUES
    (4204, 4103, 1, 81, 'ServicePilot 模拟笔记本', 'DEMO-14', 1, 'CANCELLED', NULL, NULL, '2025-12-11 01:00:00'),
    (4205, 4104, 1, 81, 'ServicePilot 模拟笔记本', 'DEMO-14', 1, 'SIGNED', '2025-12-11 02:00:00', 8101, '2025-12-11 02:00:00');

INSERT INTO device_instance (device_instance_id, order_item_id, serial_number, created_at) VALUES
    (6104, 4204, 'SP-DEMO-014-D', '2025-12-11 00:00:00'),
    (6105, 4205, 'SP-DEMO-014-E', '2025-12-11 02:00:00');

COMMIT;

DELIMITER $$
CREATE TRIGGER reject_fixture_ticket_action BEFORE INSERT ON ticket_action
FOR EACH ROW
BEGIN
    IF NEW.actor_user_id = 7202 AND EXISTS (SELECT 1 FROM after_sales_ticket WHERE id = NEW.ticket_id) THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Fixture rejects the audit write after the ticket insert';
    END IF;
END$$
DELIMITER ;
