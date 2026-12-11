package ztbd.benchmark;

import org.neo4j.driver.AuthTokens;
import org.neo4j.driver.Driver;
import org.neo4j.driver.GraphDatabase;
import org.neo4j.driver.Session;
import org.neo4j.driver.TransactionConfig;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.ZoneOffset;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static ztbd.benchmark.ScenarioEngine.setting;

final class NeoScenarios implements ScenarioEngine {
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private final Driver driver;
    private final Session session;

    NeoScenarios(Map<String, String> settings) {
        driver = GraphDatabase.driver("bolt://127.0.0.1:" + setting(settings, "NEO4J_BOLT_PORT", "7687"),
                AuthTokens.basic("neo4j", setting(settings, "DB_PASSWORD", "bench_pass")));
        session = driver.session();
    }

    @Override
    public List<List<Object>> execute(Scenario scenario, Scenario.Parameters p, int timeoutSeconds) throws Exception {
        return switch (scenario) {
            case R1 -> query(timeoutSeconds, """
                    MATCH (u:User {email:$email})
                    RETURN u.id,u.email,u.first_name,u.last_name,u.created_at
                    """, Map.of("email", p.email()));
            case R2 -> query(timeoutSeconds, """
                    MATCH (u:User)-[:PLACED]->(o:Order {id:$id})-[:SHIP_TO]->(a:Address)
                    MATCH (o)-[i:CONTAINS]->(p:Product)
                    OPTIONAL MATCH (o)-[:HAS_PAYMENT]->(pay:Payment)
                    OPTIONAL MATCH (o)-[:HAS_SHIPMENT]->(s:Shipment)
                    RETURN o.id,u.id,a.id,o.status,o.total_cents,o.created_at,
                           i.id,p.id,i.quantity,i.unit_price_cents,p.name,pay.status,s.carrier
                    ORDER BY i.id,pay.id,s.id
                    """, Map.of("id", p.order()), 4, 9);
            case R3 -> query(timeoutSeconds, """
                    MATCH (:User {id:$id})-[:PLACED]->(o:Order)
                    RETURN o.id,o.created_at,o.total_cents,COUNT { (o)-[:CONTAINS]->() }
                    ORDER BY o.created_at DESC,o.id LIMIT 10
                    """, Map.of("id", p.user()), 2);
            case R4 -> query(timeoutSeconds, """
                    MATCH (o:Order)-[i:CONTAINS]->(:Product)-[:IN_CATEGORY]->(:Category)-[:PARENT_CATEGORY]->(c:Category)
                    WHERE o.status = 'DELIVERED' AND o.created_at >= $start AND o.created_at < $end
                    RETURN c.id,sum(i.quantity * i.unit_price_cents),sum(i.quantity) ORDER BY c.id
                    """, Map.of("start", p.day().atStartOfDay().atOffset(ZoneOffset.UTC),
                            "end", p.day().plusDays(7).atStartOfDay().atOffset(ZoneOffset.UTC)), 1);
            case R5 -> query(timeoutSeconds, """
                    MATCH (p:Product) WHERE p.price_cents >= $lo AND p.price_cents <= $hi
                      AND p.attributes CONTAINS $color
                    RETURN p.id,p.name,p.price_cents ORDER BY p.price_cents,p.id LIMIT 50
                    """, Map.of("lo", p.lowPrice() * 100, "hi", (p.lowPrice() + 50) * 100,
                            "color", "\"color\":\"" + p.color() + "\""), 2);
            case R6 -> query(timeoutSeconds, """
                    MATCH (:Product {id:$id})<-[:CONTAINS]-(o:Order)
                    WITH DISTINCT o
                    MATCH (o)-[:CONTAINS]->(p:Product) WHERE p.id <> $id
                    RETURN p.id,count(*) AS n ORDER BY n DESC,p.id LIMIT 10
                    """, Map.of("id", p.product()));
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
            case C5 -> attachments(p.fixture(), p.order(), p.warehouse(), p.amountCents(), t);
            case C6 -> expect(query(t, """
                    MATCH (u:User {id:$user})-[:PLACED]->(:Order)-[:CONTAINS]->(p:Product {id:$product})
                    WITH u,p LIMIT 1
                    CREATE (u)-[:WROTE]->(:Review {id:$id,user_id:$user,product_id:$product,rating:$rating,
                        comment:'Benchmark',created_at:$date})-[:REVIEWS_PRODUCT]->(p)
                    RETURN count(*)
                    """, Map.of("user", p.user(), "product", p.product(), "id", p.fixture(),
                    "rating", p.rating(), "date", date(Scenario.FIXTURE_DATE))), 1);
            case U1 -> setOrderStatus(p.order(), "PENDING", "PAID", true, t);
            case U2 -> changeItem(p.item().id(), p.item().quantity() + 1, t);
            case U3 -> changeJson(p, t);
            case U4 -> query(t, """
                    MATCH (o:Order {status:'PENDING'}) WHERE o.created_at >= $start AND o.created_at < $end
                    SET o.status='CANCELLED'
                    """, day(p));
            case U5 -> query(t, """
                    MATCH (:Order {id:$id})-[i:CONTAINS]->(p:Product)
                    WITH p,sum(i.quantity) AS quantity
                    MATCH (:Warehouse)-[s:STOCKS]->(p)
                    SET s.quantity=s.quantity+quantity,s.updated_at=$date
                    """, Map.of("id", p.order(), "date", date(Scenario.FIXTURE_DATE)));
            case U6 -> query(t, """
                    MATCH (:Supplier {id:$supplier})-[:SUPPLIES]->(p:Product)-[:IN_CATEGORY]->(:Category {id:$category})
                    SET p.price_cents=p.price_cents+100
                    """, supplierCategory(p));
            case D1 -> deleteItem(p.item().id(), true, t);
            case D2 -> expect(deleteOrders("MATCH (o:Order {id:$id})", Map.of("id", p.fixture()), t), 1);
            case D3 -> deleteCustomer(p.fixture(), true, t);
            case D4 -> expect(deleteOrders("""
                    MATCH (o:Order {status:'CANCELLED'}) WHERE o.created_at < $cutoff
                    WITH o ORDER BY o.id LIMIT 100
                    """, Map.of("cutoff", date(Scenario.RETENTION_DATE)), t), 100);
            case D5 -> expect(deleteProducts("MATCH (p:Product {id:$id})", Map.of("id", p.fixture()), t), 1);
            case D6 -> expect(deleteProducts("MATCH (p:Product) WHERE p.attributes CONTAINS $color",
                    Map.of("color", "\"color\":\"" + p.retiredColor() + "\""), t), 20);
            default -> throw new IllegalArgumentException("Expected write scenario");
        }
    }

    @Override
    public Cleanup capture(Scenario scenario, Scenario.Parameters p, int t) throws Exception {
        return switch (scenario) {
            case C1, D3 -> () -> deleteCustomer(p.fixture(), false, t);
            case C2, C3, D2, D4 -> () -> deleteOrders("UNWIND $ids AS id MATCH (o:Order {id:id})",
                    Map.of("ids", p.fixtures().stream().map(Scenario.Order::id).toList()), t);
            case C4, D5, D6 -> () -> deleteProducts("UNWIND range($first,$last) AS id MATCH (p:Product {id:id})",
                    Map.of("first", p.fixture(), "last", p.fixture() + scenario.batchSize - 1), t);
            case C5 -> () -> query(t, """
                    OPTIONAL MATCH (x:Payment {id:$pay}) OPTIONAL MATCH (y:Shipment {id:$ship})
                    DETACH DELETE x,y
                    """, Map.of("pay", p.fixture() + 6, "ship", p.fixture() + 7));
            case C6 -> () -> query(t, "MATCH (r:Review {id:$id}) DETACH DELETE r", Map.of("id", p.fixture()));
            case U1 -> () -> setOrderStatus(p.order(), "PAID", "PENDING", false, t);
            case U2 -> () -> changeItem(p.item().id(), p.item().quantity(), t);
            case U3 -> {
                Object original = query(t, "MATCH (p:Product {id:$id}) RETURN p.attributes",
                        Map.of("id", p.product())).get(0).get(0);
                yield () -> query(t, "MATCH (p:Product {id:$id}) SET p.attributes=$value",
                        Map.of("id", p.product(), "value", original));
            }
            case U4 -> {
                var ids = query(t, """
                        MATCH (o:Order {status:'PENDING'}) WHERE o.created_at >= $start AND o.created_at < $end
                        RETURN o.id
                        """, day(p)).stream().map(row -> row.get(0)).toList();
                yield () -> query(t, "UNWIND $ids AS id MATCH (o:Order {id:id}) SET o.status='PENDING'", Map.of("ids", ids));
            }
            case U5 -> {
                var state = query(t, """
                        MATCH (:Order {id:$id})-[:CONTAINS]->(p:Product)<-[s:STOCKS]-(w:Warehouse)
                        RETURN DISTINCT p.id,w.id,s.quantity,s.updated_at
                        """, Map.of("id", p.order()));
                yield () -> query(t, """
                        UNWIND $rows AS row
                        MATCH (:Warehouse {id:row[1]})-[s:STOCKS]->(:Product {id:row[0]})
                        SET s.quantity=row[2],s.updated_at=row[3]
                        """, Map.of("rows", state));
            }
            case U6 -> {
                var state = query(t, """
                        MATCH (:Supplier {id:$supplier})-[:SUPPLIES]->(p:Product)-[:IN_CATEGORY]->(:Category {id:$category})
                        RETURN p.id,p.price_cents
                        """, supplierCategory(p));
                yield () -> query(t, """
                        UNWIND $rows AS row MATCH (p:Product {id:row[0]}) SET p.price_cents=row[1]
                        """, Map.of("rows", state));
            }
            case D1 -> () -> deleteItem(p.item().id(), false, t);
            default -> throw new IllegalArgumentException("Expected write scenario");
        };
    }

    @Override
    public void setup(Scenario scenario, Scenario.Parameters p, int t) throws Exception {
        switch (scenario) {
            case D1 -> expect(query(t, """
                    MATCH (o:Order {id:$order}), (p:Product {id:$product})
                    CREATE (o)-[:CONTAINS {id:$id,quantity:$qty,unit_price_cents:$price}]->(p)
                    SET o.total_cents=o.total_cents+$qty*$price RETURN count(*)
                    """, Map.of("order", p.order(), "product", p.item().product(), "id", p.item().id(),
                    "qty", p.item().quantity(), "price", p.item().cents())), 1);
            case D2 -> {
                orders(p.fixtures(), t);
                var order = p.fixtures().get(0);
                attachments(order.id(), order.id(), p.warehouse(), order.cents(), t);
            }
            case D3 -> createCustomer(p, true, t);
            case D4 -> orders(p.fixtures(), t);
            case D5, D6 -> products(p, scenario.batchSize, scenario == Scenario.D6 ? p.retiredColor() : p.color(), true, t);
            default -> { }
        }
    }

    private void orders(List<Scenario.Order> orders, int t) {
        var values = orders.stream().map(o -> Map.of("id", o.id(), "user", o.user(), "status", o.status(),
                "date", date(o.created()), "total", o.cents(),
                "items", o.items().stream().map(i -> Map.of("id", i.id(), "product", i.product(),
                        "quantity", i.quantity(), "price", i.cents())).toList())).toList();
        expect(query(t, """
                UNWIND $orders AS data
                MATCH (u:User {id:data.user})-[:HAS_ADDRESS]->(a:Address {id:data.user})
                CREATE (u)-[:PLACED]->(o:Order {id:data.id,user_id:data.user,address_id:data.user,
                       status:data.status,created_at:data.date,total_cents:data.total})-[:SHIP_TO]->(a)
                WITH o,data UNWIND data.items AS line
                MATCH (p:Product {id:line.product})
                CREATE (o)-[:CONTAINS {id:line.id,quantity:line.quantity,unit_price_cents:line.price}]->(p)
                RETURN count(*)
                """, Map.of("orders", values)), orders.stream().mapToInt(o -> o.items().size()).sum());
    }

    private void attachments(long fixture, long order, int warehouse, long cents, int t) {
        expect(query(t, """
                MATCH (o:Order {id:$order}), (w:Warehouse {id:$warehouse})
                CREATE (o)-[:HAS_PAYMENT]->(:Payment {id:$pay,order_id:$order,method:'CARD',
                    amount_cents:$cents,status:'PAID',paid_at:$date}),
                    (o)-[:HAS_SHIPMENT]->(:Shipment {id:$ship,order_id:$order,warehouse_id:$warehouse,
                    carrier:'DHL',status:'SHIPPED',shipped_at:$date})-[:SHIPS_FROM]->(w)
                RETURN count(*)
                """, Map.of("order", order, "warehouse", warehouse, "pay", fixture + 6, "ship", fixture + 7,
                "date", date(Scenario.FIXTURE_DATE), "cents", cents)), 1);
    }

    private void products(Scenario.Parameters p, int count, String color, boolean reviews, int t) {
        String graph = """
                MATCH (s:Supplier {id:$supplier}), (c:Category {id:$category}), (w:Warehouse {id:$warehouse})
                UNWIND range(0,$count-1) AS i
                WITH s,c,w,i,$base+i AS id
                CREATE (s)-[:SUPPLIES]->(p:Product {id:id,supplier_id:$supplier,name:'Benchmark '+toString(id),
                    sku:'BENCH-'+toString(id),price_cents:2500,attributes:$attributes})-[:IN_CATEGORY]->(c),
                    (w)-[:STOCKS {quantity:100,updated_at:$date}]->(p)
                """;
        String addReviews = """
                WITH p,i MATCH (u:User {id:$user})
                FOREACH (n IN [0,1] |
                    CREATE (u)-[:WROTE]->(:Review {id:$base+100+i*2+n,user_id:$user,product_id:p.id,
                        rating:4+n,comment:'Benchmark',created_at:$date})-[:REVIEWS_PRODUCT]->(p))
                """;
        expect(query(t, graph + (reviews ? addReviews : "") + "RETURN count(*)",
                Map.of("supplier", p.supplier(), "category", p.category(), "warehouse", p.warehouse(),
                        "count", count, "base", p.fixture(), "attributes", SqlScenarios.productJson(color),
                        "date", date(Scenario.FIXTURE_DATE), "user", p.user())), count);
    }

    private void changeItem(long id, int quantity, int t) {
        expect(query(t, """
                MATCH (o:Order)-[i:CONTAINS {id:$id}]->(:Product)
                SET i.quantity=$quantity
                WITH o MATCH (o)-[line:CONTAINS]->(:Product)
                WITH o,sum(line.quantity*line.unit_price_cents) AS total SET o.total_cents=total
                RETURN count(*)
                """, Map.of("id", id, "quantity", quantity)), 1);
    }

    private void changeJson(Scenario.Parameters p, int t) throws Exception {
        var config = TransactionConfig.builder().withTimeout(Duration.ofSeconds(t)).build();
        try (var tx = session.beginTransaction(config)) {
            var id = Map.<String, Object>of("id", p.product());
            var value = tx.run("MATCH (p:Product {id:$id}) RETURN p.attributes", id).single().get(0).asString();
            var attributes = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(value);
            attributes.put("color", p.color());
            attributes.put("weight_g", p.weight());
            tx.run("MATCH (p:Product {id:$id}) SET p.attributes=$json",
                    Map.of("id", p.product(), "json", JSON.writeValueAsString(attributes))).consume();
            tx.commit();
        }
    }

    private void deleteItem(long id, boolean required, int t) {
        var rows = query(t, """
                MATCH (o:Order)-[i:CONTAINS {id:$id}]->(:Product) DELETE i
                WITH o MATCH (o)-[line:CONTAINS]->(:Product)
                WITH o,sum(line.quantity*line.unit_price_cents) AS total SET o.total_cents=total
                RETURN count(*)
                """, Map.of("id", id));
        if (required) expect(rows, 1);
    }

    private List<List<Object>> deleteOrders(String match, Map<String, Object> values, int t) {
        return query(t, match + "\n" + """
                OPTIONAL MATCH (o)-[:HAS_PAYMENT|HAS_SHIPMENT]->(x)
                WITH o,collect(x) AS dependents
                FOREACH (x IN dependents | DETACH DELETE x)
                DETACH DELETE o RETURN count(*)
                """, values);
    }

    private List<List<Object>> deleteProducts(String match, Map<String, Object> values, int t) {
        return query(t, match + "\n" + """
                WITH p WHERE NOT EXISTS { MATCH (:Order)-[:CONTAINS]->(p) }
                OPTIONAL MATCH (r:Review)-[:REVIEWS_PRODUCT]->(p)
                WITH p,collect(r) AS reviews
                FOREACH (r IN reviews | DETACH DELETE r)
                DETACH DELETE p RETURN count(*)
                """, values);
    }

    private static void expect(List<List<Object>> rows, long count) {
        SqlScenarios.expect(((Number) rows.get(0).get(0)).longValue(), count);
    }

    private static Map<String, Object> supplierCategory(Scenario.Parameters p) {
        return Map.of("supplier", p.supplier(), "category", p.category());
    }

    private static Map<String, Object> day(Scenario.Parameters p) {
        return Map.of("start", date(p.day().atStartOfDay()), "end", date(p.day().plusDays(1).atStartOfDay()));
    }

    private static java.time.OffsetDateTime date(java.time.LocalDateTime date) { return date.atOffset(ZoneOffset.UTC); }

    private void createCustomer(Scenario.Parameters p, boolean reviews, int timeout) {
        String customer = """
                CREATE (u:User {id:$id,email:$email,first_name:$first,last_name:$last,created_at:$date})
                    -[:HAS_ADDRESS]->(:Address {id:$id,user_id:$id,street:'Parkowa 1',city:$city,
                        postal_code:'00-001',country:'PL',is_default:true})
                """;
        String withReviews = """
                MATCH (p:Product {id:$product})
                """ + customer + """
                WITH u,p
                UNWIND [1,2] AS offset
                CREATE (u)-[:WROTE]->(:Review {id:$id+offset,user_id:$id,product_id:$product,
                    rating:3+offset,comment:'Benchmark',created_at:$date})-[:REVIEWS_PRODUCT]->(p)
                RETURN count(*) AS affected
                """;
        var config = TransactionConfig.builder().withTimeout(Duration.ofSeconds(timeout)).build();
        try (var transaction = session.beginTransaction(config)) {
            var result = transaction.run(reviews ? withReviews : customer + "RETURN count(*) AS affected",
                    Map.of("id", p.fixture(), "email", p.fixtureEmail(), "first", p.firstName(), "last", p.lastName(),
                            "city", p.city(), "product", p.product(),
                            "date", java.time.OffsetDateTime.parse("2026-01-01T00:00:00Z")));
            if (result.single().get("affected").asLong() != (reviews ? 2 : 1)) {
                throw new IllegalStateException("Customer fixture could not be created");
            }
            transaction.commit();
        }
    }

    private void deleteCustomer(long id, boolean required, int timeout) {
        var rows = query(timeout, """
                MATCH (u:User {id:$id}) WHERE NOT (u)-[:PLACED]->()
                OPTIONAL MATCH (u)-[:HAS_ADDRESS|WROTE]->(x)
                WITH u, collect(x) AS dependents
                FOREACH (dependent IN dependents | DETACH DELETE dependent)
                DETACH DELETE u
                RETURN count(*) AS affected
                """, Map.of("id", id));
        if (required && ((Number) rows.get(0).get(0)).longValue() != 1) {
            throw new IllegalStateException("Expected one customer to delete");
        }
    }

    private void setOrderStatus(long id, String previous, String status, boolean required, int timeout) {
        var rows = query(timeout, """
                MATCH (o:Order {id:$id,status:$previous})
                SET o.status = $status
                RETURN count(*) AS affected
                """, Map.of("id", id, "previous", previous, "status", status));
        if (required && ((Number) rows.get(0).get(0)).longValue() != 1) {
            throw new IllegalStateException("Expected one order to update");
        }
    }

    private List<List<Object>> query(int timeoutSeconds, String cypher, Map<String, Object> parameters, int... cents) {
        var config = TransactionConfig.builder().withTimeout(Duration.ofSeconds(timeoutSeconds)).build();
        try (var transaction = session.beginTransaction(config)) {
            var rows = transaction.run(cypher, parameters).list(row -> {
                List<Object> values = row.values().stream().map(value -> value.asObject())
                        .collect(java.util.stream.Collectors.toCollection(java.util.ArrayList::new));
                Arrays.stream(cents).forEach(i ->
                        values.set(i, BigDecimal.valueOf(((Number) values.get(i)).longValue(), 2)));
                return values;
            });
            transaction.commit();
            return rows;
        }
    }

    @Override
    public void close() {
        try {
            session.close();
        } finally {
            driver.close();
        }
    }
}
