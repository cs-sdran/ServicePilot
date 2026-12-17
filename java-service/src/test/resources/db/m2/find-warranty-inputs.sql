-- Set @order_no, @order_item_id and @authorized_customer_id in this session.
-- In Java, the authorized customer ID comes from authenticated context.
SELECT item.id AS order_item_id,
       item.delivered_at AS delivered_at_utc,
       policy.policy_code,
       policy.version AS policy_version,
       policy.term_months,
       policy.source_ref
FROM orders AS o
JOIN order_item AS item ON item.order_id = o.id
LEFT JOIN warranty_policy AS policy
    ON policy.id = item.warranty_policy_id AND policy.product_id = item.product_id
WHERE o.order_no = @order_no
  AND item.id = @order_item_id
  AND o.customer_id = @authorized_customer_id;
