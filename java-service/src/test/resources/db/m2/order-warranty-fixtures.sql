-- DATETIME values in this fixture are UTC.
START TRANSACTION;

INSERT INTO customer (id, customer_no, display_name, status, created_at, updated_at) VALUES
    (7001, 'DEMO-C001', '模拟客户一', 'ACTIVE', '2025-12-01 00:00:00', '2025-12-01 00:00:00'),
    (7002, 'DEMO-C002', '模拟客户二', 'ACTIVE', '2025-12-01 00:00:00', '2025-12-01 00:00:00');

INSERT INTO product (id, sku, name, model, status, created_at, updated_at) VALUES
    (81, 'DEMO-14', 'ServicePilot 模拟笔记本', 'DEMO-14', 'ACTIVE', '2025-01-01 00:00:00', '2025-01-01 00:00:00'),
    (82, 'DEMO-MOUSE', 'ServicePilot 模拟鼠标', 'DEMO-MOUSE', 'ACTIVE', '2025-01-01 00:00:00', '2025-01-01 00:00:00');

INSERT INTO warranty_policy (id, product_id, policy_code, version, term_months,
                             effective_from, effective_to, source_ref, created_at) VALUES
    (8101, 81, 'W-DEMO14', 1, 12, '2025-01-01', '2026-01-01', 'mock-policy/w-demo14/v1', '2025-01-01 00:00:00'),
    (8102, 81, 'W-DEMO14', 2, 24, '2026-01-01', NULL, 'mock-policy/w-demo14/v2', '2026-01-01 00:00:00');

INSERT INTO orders (id, order_no, customer_id, status, placed_at, updated_at) VALUES
    (4101, 'SP2025120901', 7001, 'SIGNED', '2025-12-08 03:00:00.123456', '2025-12-09 02:00:00'),
    (4102, 'SP2025121001', 7001, 'SIGNED', '2025-12-08 03:00:00.123456', '2025-12-10 02:00:00');

INSERT INTO order_item (id, order_id, line_no, product_id, product_name_snapshot, model_snapshot,
                        quantity, status, delivered_at, warranty_policy_id, updated_at) VALUES
    (4201, 4101, 1, 81, 'ServicePilot 模拟笔记本', 'DEMO-14', 2, 'SIGNED', '2025-12-09 02:00:00', 8101, '2025-12-09 02:00:00'),
    (4202, 4101, 2, 82, 'ServicePilot 模拟鼠标', 'DEMO-MOUSE', 1, 'SIGNED', '2025-12-09 02:00:00', NULL, '2025-12-09 02:00:00'),
    (4203, 4102, 1, 81, 'ServicePilot 旧款模拟笔记本', 'DEMO-14', 1, 'SIGNED', '2025-12-09 16:30:00', 8101, '2025-12-10 02:00:00');

COMMIT;
