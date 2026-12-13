package ztbd.benchmark;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static ztbd.benchmark.ScenarioEngine.setting;

final class SqlScenarios implements ScenarioEngine {
    private final Connection connection;
    private final boolean postgres;

    SqlScenarios(Database database, Map<String, String> settings) throws Exception {
        postgres = database == Database.postgres;
        String port = postgres ? setting(settings, "POSTGRES_PORT", "5432")
                : setting(settings, "MARIADB_PORT", "3306");
        String scheme = postgres ? "postgresql" : "mariadb";
        String name = setting(settings, "DB_NAME", "ecommerce");
        String batchOption = postgres ? "reWriteBatchedInserts=true" : "useBulkStmts=false";
        connection = DriverManager.getConnection("jdbc:" + scheme + "://127.0.0.1:" + port + "/" + name + "?" + batchOption,
                setting(settings, "DB_USER", "bench"), setting(settings, "DB_PASSWORD", "bench_pass"));
    }

    @Override
    public List<List<Object>> execute(Scenario scenario, Scenario.Parameters p, int timeoutSeconds) throws Exception {
        return switch (scenario) {
            case R1 -> query(timeoutSeconds, """
                    SELECT id, email, first_name, last_name, created_at
                    FROM users WHERE email = ?
                    """, p.email());
            case R2 -> query(timeoutSeconds, """
                    SELECT o.id, o.user_id, o.address_id, o.status, o.total, o.created_at,
                           i.id, i.product_id, i.quantity, i.unit_price, p.name, pay.status, s.carrier
                    FROM orders o JOIN order_items i ON i.order_id = o.id JOIN products p ON p.id = i.product_id
                    LEFT JOIN payments pay ON pay.order_id = o.id LEFT JOIN shipments s ON s.order_id = o.id
                    WHERE o.id = ? ORDER BY i.id, pay.id, s.id
                    """, p.order());
            case R3 -> query(timeoutSeconds, """
                    SELECT o.id, o.created_at, o.total, COUNT(i.id)
                    FROM orders o JOIN order_items i ON i.order_id = o.id WHERE o.user_id = ?
                    GROUP BY o.id, o.created_at, o.total ORDER BY o.created_at DESC, o.id LIMIT 10
                    """, p.user());
            case R4 -> query(timeoutSeconds, """
                    SELECT c.parent_id, SUM(i.quantity * i.unit_price), SUM(i.quantity)
                    FROM orders o JOIN order_items i ON i.order_id = o.id
                    JOIN product_categories pc ON pc.product_id = i.product_id
                    JOIN categories c ON c.id = pc.category_id
                    WHERE o.status = 'DELIVERED' AND o.created_at >= ? AND o.created_at < ?
                      AND c.parent_id IS NOT NULL
                    GROUP BY c.parent_id ORDER BY c.parent_id
                    """, Timestamp.valueOf(p.day().atStartOfDay()), Timestamp.valueOf(p.day().plusDays(7).atStartOfDay()));
            case R5 -> query(timeoutSeconds, """
                    SELECT id, name, price FROM products
                    WHERE %s = ? AND price BETWEEN ? AND ? ORDER BY price, id LIMIT 50
                    """.formatted(postgres ? "attributes->>'color'" : "JSON_VALUE(attributes, '$.color')"),
                    p.color(), p.lowPrice(), p.lowPrice() + 50);
            case R6 -> query(timeoutSeconds, """
                    SELECT i.product_id, COUNT(*) n FROM order_items i
                    JOIN (SELECT DISTINCT order_id FROM order_items WHERE product_id = ?) o ON o.order_id = i.order_id
                    WHERE i.product_id <> ? GROUP BY i.product_id ORDER BY n DESC, i.product_id LIMIT 10
                    """, p.product(), p.product());
            default -> {
                write(scenario, p, timeoutSeconds);
                yield List.of();
            }
        };
    }

    private void write(Scenario scenario, Scenario.Parameters p, int t) throws Exception {
        switch (scenario) {
            case C1 -> createCustomer(p, false, t);
            case C2, C3 -> orders(p.fixtures(), t);
            case C4 -> products(p, 1, p.color(), false, t);
            case C5 -> transaction(() -> attachments(p.fixture(), p.order(), p.warehouse(), p.amountCents(), t));
            case C6 -> expect(update(t, """
                    INSERT INTO reviews (id,user_id,product_id,rating,comment,created_at)
                    SELECT ?,?,?,?,'Benchmark',?
                    WHERE EXISTS (SELECT 1 FROM orders o JOIN order_items i ON i.order_id=o.id
                                  WHERE o.user_id=? AND i.product_id=?)
                    """, p.fixture(), p.user(), p.product(), p.rating(), Scenario.FIXTURE_DATE,
                    p.user(), p.product()), 1);
            case U1 -> setOrderStatus(p.order(), "PENDING", "PAID", true, t);
            case U2 -> transaction(() -> {
                expect(update(t, "UPDATE order_items SET quantity=? WHERE id=?", p.item().quantity() + 1, p.item().id()), 1);
                total(p.order(), t);
            });
            case U3 -> expect(update(t, postgres ? """
                    UPDATE products SET attributes=jsonb_set(jsonb_set(attributes,'{color}',
                        to_jsonb(CAST(? AS text))),'{weight_g}',to_jsonb(CAST(? AS integer))) WHERE id=?
                    """ : """
                    UPDATE products SET attributes=JSON_SET(attributes,'$.color',?,'$.weight_g',?) WHERE id=?
                    """, p.color(), p.weight(), p.product()), 1);
            case U4 -> update(t, """
                    UPDATE orders SET status='CANCELLED' WHERE status='PENDING' AND created_at>=? AND created_at<?
                    """, p.day().atStartOfDay(), p.day().plusDays(1).atStartOfDay());
            case U5 -> update(t, postgres ? """
                    UPDATE inventory i SET quantity=i.quantity+x.qty, updated_at=?
                    FROM (SELECT product_id,SUM(quantity) qty FROM order_items WHERE order_id=? GROUP BY product_id) x
                    WHERE i.product_id=x.product_id
                    """ : """
                    UPDATE inventory i
                    JOIN (SELECT product_id,SUM(quantity) qty FROM order_items WHERE order_id=? GROUP BY product_id) x
                    ON i.product_id=x.product_id SET i.quantity=i.quantity+x.qty,i.updated_at=?
                    """, postgres ? new Object[]{Scenario.FIXTURE_DATE, p.order()} : new Object[]{p.order(), Scenario.FIXTURE_DATE});
            case U6 -> update(t, """
                    UPDATE products SET price=price+1.00 WHERE supplier_id=?
                    AND id IN (SELECT product_id FROM product_categories WHERE category_id=?)
                    """, p.supplier(), p.category());
            case D1 -> deleteItem(p, t, true);
            case D2 -> expect(update(t, "DELETE FROM orders WHERE id=?", p.fixture()), 1);
            case D3 -> deleteCustomer(p.fixture(), true, t);
            case D4 -> expect(update(t, postgres ? """
                    DELETE FROM orders WHERE id IN (SELECT id FROM orders WHERE status='CANCELLED'
                         AND created_at<? ORDER BY id LIMIT 100)
                    """ : """
                    DELETE FROM orders WHERE status='CANCELLED' AND created_at<? ORDER BY id LIMIT 100
                    """, Scenario.RETENTION_DATE), 100);
            case D5 -> expect(update(t, "DELETE FROM products WHERE id=?", p.fixture()), 1);
            case D6 -> expect(update(t, "DELETE FROM products WHERE " + colorExpression() + "=?", p.retiredColor()), 20);
            default -> throw new IllegalArgumentException("Expected write scenario");
        }
    }

    @Override
    public Cleanup capture(Scenario scenario, Scenario.Parameters p, int t) throws Exception {
        return switch (scenario) {
            case C1, D3 -> () -> deleteCustomer(p.fixture(), false, t);
            case C2, C3, D2, D4 -> () -> deleteOrders(p.fixtures(), t);
            case C4, D5, D6 -> () -> update(t, "DELETE FROM products WHERE id>=? AND id<?",
                    p.fixture(), p.fixture() + scenario.batchSize);
            case C5 -> () -> transaction(() -> {
                update(t, "DELETE FROM payments WHERE id=?", p.fixture() + 6);
                update(t, "DELETE FROM shipments WHERE id=?", p.fixture() + 7);
            });
            case C6 -> () -> update(t, "DELETE FROM reviews WHERE id=?", p.fixture());
            case U1 -> () -> setOrderStatus(p.order(), "PAID", "PENDING", false, t);
            case U2 -> () -> transaction(() -> {
                update(t, "UPDATE order_items SET quantity=? WHERE id=?", p.item().quantity(), p.item().id());
                total(p.order(), t);
            });
            case U3 -> {
                Object original = query(t, "SELECT attributes FROM products WHERE id=?", p.product()).get(0).get(0);
                yield () -> update(t, "UPDATE products SET attributes=" + jsonParameter() + " WHERE id=?",
                        original.toString(), p.product());
            }
            case U4 -> {
                var ids = query(t, "SELECT id FROM orders WHERE status='PENDING' AND created_at>=? AND created_at<?",
                        p.day().atStartOfDay(), p.day().plusDays(1).atStartOfDay());
                yield () -> batch(t, "UPDATE orders SET status='PENDING' WHERE id=? AND status='CANCELLED'", ids);
            }
            case U5 -> {
                var rows = query(t, """
                        SELECT quantity,updated_at,product_id,warehouse_id FROM inventory
                        WHERE product_id IN (SELECT product_id FROM order_items WHERE order_id=?)
                        """, p.order());
                yield () -> batch(t, "UPDATE inventory SET quantity=?,updated_at=? WHERE product_id=? AND warehouse_id=?", rows);
            }
            case U6 -> {
                var rows = query(t, """
                        SELECT price,id FROM products WHERE supplier_id=?
                        AND id IN (SELECT product_id FROM product_categories WHERE category_id=?)
                        """, p.supplier(), p.category());
                yield () -> batch(t, "UPDATE products SET price=? WHERE id=?", rows);
            }
            case D1 -> () -> deleteItem(p, t, false);
            default -> throw new IllegalArgumentException("Expected write scenario");
        };
    }

    @Override
    public void setup(Scenario scenario, Scenario.Parameters p, int t) throws Exception {
        switch (scenario) {
            case D1 -> transaction(() -> {
                insertItems(new Scenario.Order(p.order(), p.user(), "PENDING", Scenario.FIXTURE_DATE, List.of(p.item())), t);
                total(p.order(), t);
            });
            case D2 -> {
                orders(p.fixtures(), t);
                var order = p.fixtures().get(0);
                transaction(() -> attachments(order.id(), order.id(), p.warehouse(), order.cents(), t));
            }
            case D3 -> createCustomer(p, true, t);
            case D4 -> orders(p.fixtures(), t);
            case D5, D6 -> products(p, scenario.batchSize, scenario == Scenario.D6 ? p.retiredColor() : p.color(), true, t);
            default -> { }
        }
    }

    private void orders(List<Scenario.Order> orders, int t) throws Exception {
        transaction(() -> {
            List<List<Object>> rows = new ArrayList<>();
            for (var o : orders) rows.add(List.of(o.id(), o.user(), o.user(), o.status(), money(o.cents()), o.created()));
            batch(t, "INSERT INTO orders (id,user_id,address_id,status,total,created_at) VALUES (?,?,?,?,?,?)", rows);
            List<List<Object>> items = new ArrayList<>();
            for (var o : orders) items.addAll(itemRows(o));
            batch(t, "INSERT INTO order_items (id,product_id,order_id,quantity,unit_price) VALUES (?,?,?,?,?)", items);
        });
    }

    private void insertItems(Scenario.Order order, int t) throws Exception {
        batch(t, "INSERT INTO order_items (id,product_id,order_id,quantity,unit_price) VALUES (?,?,?,?,?)", itemRows(order));
    }

    private static List<List<Object>> itemRows(Scenario.Order order) {
        return order.items().stream().map(it -> List.<Object>of(it.id(), it.product(), order.id(), it.quantity(), money(it.cents()))).toList();
    }

    private void deleteOrders(List<Scenario.Order> orders, int t) throws Exception {
        batch(t, "DELETE FROM orders WHERE id=?", orders.stream().map(o -> List.<Object>of(o.id())).toList());
    }

    private void attachments(long fixture, long order, int warehouse, long cents, int t) throws Exception {
        update(t, "INSERT INTO payments (id,order_id,method,amount,status,paid_at) VALUES (?,?,'CARD',?,'PAID',?)",
                fixture + 6, order, money(cents), Scenario.FIXTURE_DATE);
        update(t, "INSERT INTO shipments (id,order_id,warehouse_id,carrier,status,shipped_at) VALUES (?,?,?,'DHL','SHIPPED',?)",
                fixture + 7, order, warehouse, Scenario.FIXTURE_DATE);
    }

    private void products(Scenario.Parameters p, int count, String color, boolean reviews, int t) throws Exception {
        transaction(() -> {
            for (int i = 0; i < count; i++) {
                long id = p.fixture() + i;
                update(t, "INSERT INTO products (id,supplier_id,name,sku,price,attributes) VALUES (?,?,?, ?,?," + jsonParameter() + ")",
                        id, p.supplier(), "Benchmark " + id, "BENCH-" + id, money(2500), productJson(color));
                update(t, "INSERT INTO product_categories (product_id,category_id) VALUES (?,?)", id, p.category());
                update(t, "INSERT INTO inventory (product_id,warehouse_id,quantity,updated_at) VALUES (?,?,100,?)",
                        id, p.warehouse(), Scenario.FIXTURE_DATE);
                if (reviews) {
                    update(t, "INSERT INTO reviews (id,user_id,product_id,rating,comment,created_at) VALUES "
                            + "(?,?,?,4,'Benchmark',?),(?,?,?,5,'Benchmark',?)",
                            p.fixture() + 100 + i * 2L, p.user(), id, Scenario.FIXTURE_DATE,
                            p.fixture() + 101 + i * 2L, p.user(), id, Scenario.FIXTURE_DATE);
                }
            }
        });
    }

    private void deleteItem(Scenario.Parameters p, int t, boolean required) throws Exception {
        transaction(() -> {
            int deleted = update(t, "DELETE FROM order_items WHERE id=?", p.item().id());
            if (required) expect(deleted, 1);
            if (deleted > 0) total(p.order(), t);
        });
    }

    private void total(long id, int t) throws Exception {
        update(t, "UPDATE orders SET total=(SELECT SUM(quantity*unit_price) FROM order_items WHERE order_id=?) WHERE id=?", id, id);
    }

    private String jsonParameter() { return postgres ? "CAST(? AS jsonb)" : "?"; }

    private String colorExpression() { return postgres ? "attributes->>'color'" : "JSON_VALUE(attributes, '$.color')"; }

    static String productJson(String color) {
        return "{\"color\":\"" + color + "\",\"weight_g\":850,\"material\":\"stal\",\"tags\":[\"nowosc\"]}";
    }

    static java.math.BigDecimal money(long cents) { return java.math.BigDecimal.valueOf(cents, 2); }

    static void expect(long actual, long expected) {
        if (actual != expected) throw new IllegalStateException("Expected " + expected + " affected records, got " + actual);
    }

    @FunctionalInterface
    private interface Work { void run() throws Exception; }

    private void transaction(Work work) throws Exception {
        connection.setAutoCommit(false);
        try {
            work.run();
            connection.commit();
        } catch (Exception error) {
            connection.rollback();
            throw error;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private void batch(int timeout, String sql, List<List<Object>> rows) throws Exception {
        if (rows.isEmpty()) return;
        try (var statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(timeout);
            for (var row : rows) {
                for (int i = 0; i < row.size(); i++) statement.setObject(i + 1, row.get(i));
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private void createCustomer(Scenario.Parameters p, boolean reviews, int timeout) throws Exception {
        Timestamp created = Timestamp.valueOf("2026-01-01 00:00:00");
        long id = p.fixture();
        connection.setAutoCommit(false);
        try {
            update(timeout, "INSERT INTO users (id,email,first_name,last_name,created_at) VALUES (?,?,?,?,?)",
                    id, p.fixtureEmail(), p.firstName(), p.lastName(), created);
            update(timeout, """
                    INSERT INTO addresses (id,user_id,street,city,postal_code,country,is_default)
                    VALUES (?,?,'Parkowa 1',?,'00-001','PL',true)
                    """, id, id, p.city());
            if (reviews) {
                update(timeout, """
                        INSERT INTO reviews (id,user_id,product_id,rating,comment,created_at)
                        VALUES (?,?,?,4,'Benchmark',?), (?,?,?,5,'Benchmark',?)
                        """, id + 1, id, p.product(), created, id + 2, id, p.product(), created);
            }
            connection.commit();
        } catch (Exception error) {
            connection.rollback();
            throw error;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    private void deleteCustomer(long id, boolean required, int timeout) throws Exception {
        int count = update(timeout, "DELETE FROM users WHERE id = ?", id);
        if (required && count != 1) throw new IllegalStateException("Expected one customer to delete");
    }

    private void setOrderStatus(long id, String previous, String status, boolean required, int timeout) throws Exception {
        int count = update(timeout, "UPDATE orders SET status = ? WHERE id = ? AND status = ?", status, id, previous);
        if (required && count != 1) throw new IllegalStateException("Expected one order to update");
    }

    private int update(int timeout, String sql, Object... args) throws Exception {
        try (var statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(timeout);
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            return statement.executeUpdate();
        }
    }

    private List<List<Object>> query(int timeoutSeconds, String sql, Object... args) throws Exception {
        try (var statement = connection.prepareStatement(sql)) {
            statement.setQueryTimeout(timeoutSeconds);
            for (int i = 0; i < args.length; i++) {
                statement.setObject(i + 1, args[i]);
            }
            try (var result = statement.executeQuery()) {
                List<List<Object>> rows = new ArrayList<>();
                var metadata = result.getMetaData();
                int columns = metadata.getColumnCount();
                while (result.next()) {
                    List<Object> row = new ArrayList<>(columns);
                    for (int column = 1; column <= columns; column++) {
                        row.add(metadata.getColumnType(column) == java.sql.Types.TIMESTAMP
                                ? result.getObject(column, java.time.LocalDateTime.class) : result.getObject(column));
                    }
                    rows.add(row);
                }
                return rows;
            }
        }
    }

    @Override
    public void close() throws Exception {
        connection.close();
    }
}
