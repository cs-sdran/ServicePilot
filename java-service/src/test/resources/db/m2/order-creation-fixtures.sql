-- Integration-test data for unavailable references and a rollback after the first item is written.
INSERT INTO customer (id, customer_no, display_name, status, created_at, updated_at) VALUES
    (7003, 'DEMO-C003', '已停用的模拟客户', 'INACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6));

INSERT INTO product (id, sku, name, model, status, created_at, updated_at) VALUES
    (83, 'DEMO-RETIRED', '已停用的模拟商品', 'DEMO-RETIRED', 'INACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6)),
    (84, 'DEMO-OVERLAP', '保修版本重叠的模拟商品', 'DEMO-OVERLAP', 'ACTIVE', UTC_TIMESTAMP(6), UTC_TIMESTAMP(6));

INSERT INTO warranty_policy (id, product_id, policy_code, version, term_months,
                             effective_from, effective_to, source_ref, created_at) VALUES
    (8401, 84, 'W-OVERLAP', 1, 12, '2025-01-01', NULL, 'mock-policy/w-overlap/v1', UTC_TIMESTAMP(6)),
    (8402, 84, 'W-OVERLAP', 2, 24, '2026-01-01', NULL, 'mock-policy/w-overlap/v2', UTC_TIMESTAMP(6));

DELIMITER $$
CREATE TRIGGER reject_fixture_second_order_item BEFORE INSERT ON order_item
FOR EACH ROW
BEGIN
    IF NEW.line_no = 2 AND NEW.quantity = 43210 THEN
        SIGNAL SQLSTATE '45000' SET MESSAGE_TEXT = 'Fixture rejects the second order item';
    END IF;
END$$
DELIMITER ;
