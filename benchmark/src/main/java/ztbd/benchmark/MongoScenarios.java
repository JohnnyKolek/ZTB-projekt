package ztbd.benchmark;

import org.bson.Document;
import org.bson.types.Decimal128;
import com.mongodb.client.MongoClient;
import com.mongodb.client.MongoClients;
import com.mongodb.client.MongoDatabase;

import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static ztbd.benchmark.ScenarioEngine.setting;

final class MongoScenarios implements ScenarioEngine {
    private final MongoClient client;
    private final MongoDatabase database;

    MongoScenarios(Map<String, String> settings) {
        String port = setting(settings, "MONGODB_PORT", "27017");
        client = MongoClients.create("mongodb://127.0.0.1:" + port + "/?directConnection=true&w=1&journal=true");
        database = client.getDatabase(setting(settings, "DB_NAME", "ecommerce"));
    }

    @Override
    public List<List<Object>> execute(Scenario scenario, Scenario.Parameters p, int timeoutSeconds) {
        return switch (scenario) {
            case R1 -> query("users", timeoutSeconds,
                    d("$match", d("email", p.email())),
                    project("$_id", "$email", "$first_name", "$last_name", "$created_at"));
            case R2 -> query("orders", timeoutSeconds,
                    d("$match", d("_id", p.order())),
                    d("$unwind", "$items"),
                    lookup("products", "items.product_id", "_id", "product"),
                    lookup("payments", "_id", "order_id", "payment"),
                    lookup("shipments", "_id", "order_id", "shipment"),
                    unwindOptional("payment"), unwindOptional("shipment"),
                    d("$sort", d("items.id", 1, "payment._id", 1, "shipment._id", 1)),
                    project("$_id", "$user_id", "$address_id", "$status", "$total", "$created_at",
                            "$items.id", "$items.product_id", "$items.quantity", "$items.unit_price",
                            d("$first", "$product.name"), "$payment.status", "$shipment.carrier"));
            case R3 -> query("orders", timeoutSeconds,
                    d("$match", d("user_id", p.user())),
                    d("$sort", d("created_at", -1, "_id", 1)), d("$limit", 10),
                    project("$_id", "$created_at", "$total", d("$size", "$items")));
            case R4 -> query("orders", timeoutSeconds,
                    d("$match", d("status", "DELIVERED", "created_at", d(
                            "$gte", Date.from(p.day().atStartOfDay().toInstant(ZoneOffset.UTC)),
                            "$lt", Date.from(p.day().plusDays(7).atStartOfDay().toInstant(ZoneOffset.UTC))))),
                    d("$unwind", "$items"),
                    lookup("product_categories", "items.product_id", "product_id", "pc"), d("$unwind", "$pc"),
                    lookup("categories", "pc.category_id", "_id", "category"), d("$unwind", "$category"),
                    d("$match", d("category.parent_id", d("$ne", null))),
                    d("$group", d("_id", "$category.parent_id",
                            "revenue", d("$sum", d("$multiply", List.of("$items.quantity", "$items.unit_price"))),
                            "quantity", d("$sum", "$items.quantity"))),
                    d("$sort", d("_id", 1)), project("$_id", "$revenue", "$quantity"));
            case R5 -> query("products", timeoutSeconds,
                    d("$match", d("attributes.color", p.color(), "price", d("$gte", p.lowPrice(), "$lte", p.lowPrice() + 50))),
                    d("$sort", d("price", 1, "_id", 1)), d("$limit", 50), project("$_id", "$name", "$price"));
            case R6 -> query("orders", timeoutSeconds,
                    d("$match", d("items.product_id", p.product())), d("$unwind", "$items"),
                    d("$match", d("items.product_id", d("$ne", p.product()))),
                    d("$group", d("_id", "$items.product_id", "n", d("$sum", 1))),
                    d("$sort", d("n", -1, "_id", 1)), d("$limit", 10), project("$_id", "$n"));
            default -> {
                write(scenario, p, timeoutSeconds);
                yield List.of();
            }
        };
    }

    private void write(Scenario scenario, Scenario.Parameters p, int t) {
        var db = database.withTimeout(t, TimeUnit.SECONDS);
        switch (scenario) {
            case C1 -> createCustomer(p, false, t);
            case C2 -> db.getCollection("orders").insertOne(order(p.fixtures().get(0)));
            case C3 -> transaction(t, session -> database.getCollection("orders").insertMany(session,
                    p.fixtures().stream().map(MongoScenarios::order).toList(),
                    new com.mongodb.client.model.InsertManyOptions().ordered(false)));
            case C4 -> products(p, 1, p.color(), false, t);
            case C5 -> transaction(t, session -> attachments(database, session, p.fixture(), p.order(), p.warehouse(), p.amountCents()));
            case C6 -> transaction(t, session -> {
                var match = database.getCollection("orders").find(session, d("user_id", p.user(), "items.product_id", p.product()))
                        .projection(d("_id", 1)).first();
                if (match == null) throw new IllegalStateException("Product was not purchased");
                database.getCollection("reviews").insertOne(session,
                        review(p.fixture(), p.user(), p.product(), p.rating(), date(Scenario.FIXTURE_DATE)));
            });
            case U1 -> setOrderStatus(p.order(), "PENDING", "PAID", true, t);
            case U2 -> changeItem(db, p.item().id(), p.item().quantity() + 1, true);
            case U3 -> expect(db.getCollection("products").updateOne(d("_id", p.product()),
                    d("$set", d("attributes.color", p.color(), "attributes.weight_g", p.weight()))).getMatchedCount(), 1);
            case U4 -> db.getCollection("orders").updateMany(pendingDay(p), d("$set", d("status", "CANCELLED")));
            case U5 -> transaction(t, session -> {
                var amounts = quantities(database.getCollection("orders").find(session, d("_id", p.order()))
                        .projection(d("items", 1)).first());
                var updates = amounts.entrySet().stream().map(entry -> new com.mongodb.client.model.UpdateManyModel<Document>(
                        d("product_id", entry.getKey()), d("$inc", d("quantity", entry.getValue()),
                                "$set", d("updated_at", date(Scenario.FIXTURE_DATE))))).toList();
                database.getCollection("inventory").bulkWrite(session, updates);
            });
            case U6 -> transaction(t, session -> {
                var ids = database.getCollection("product_categories").distinct(session, "product_id",
                        d("category_id", p.category()), Long.class).into(new ArrayList<>());
                database.getCollection("products").updateMany(session, d("supplier_id", p.supplier(), "_id", d("$in", ids)),
                        d("$inc", d("price", decimal(100))));
            });
            case D1 -> deleteItem(db, p.item().id(), true);
            case D2 -> transaction(t, session -> deleteOrders(database, session, List.of(p.fixture()), true));
            case D3 -> deleteCustomer(p.fixture(), true, t);
            case D4 -> transaction(t, session -> {
                var orders = database.getCollection("orders").find(session, d("status", "CANCELLED",
                                "created_at", d("$lt", date(Scenario.RETENTION_DATE))))
                        .projection(d("_id", 1)).sort(d("_id", 1)).limit(100).into(new ArrayList<>());
                expect(orders.size(), 100);
                deleteOrders(database, session, ids(orders), true);
            });
            case D5 -> deleteProducts(d("_id", p.fixture()), 1, t);
            case D6 -> deleteProducts(d("attributes.color", p.retiredColor()), 20, t);
            default -> throw new IllegalArgumentException("Expected write scenario");
        }
    }

    @Override
    public Cleanup capture(Scenario scenario, Scenario.Parameters p, int t) {
        var db = database.withTimeout(t, TimeUnit.SECONDS);
        return switch (scenario) {
            case C1, D3 -> () -> deleteCustomer(p.fixture(), false, t);
            case C2, C3, D2, D4 -> () -> transaction(t, session ->
                    deleteOrders(database, session, p.fixtures().stream().map(Scenario.Order::id).toList(), false));
            case C4, D5, D6 -> () -> deleteProducts(d("_id", d("$gte", p.fixture(), "$lt", p.fixture() + scenario.batchSize)), -1, t);
            case C5 -> () -> transaction(t, session -> {
                database.getCollection("payments").deleteOne(session, d("_id", p.fixture() + 6));
                database.getCollection("shipments").deleteOne(session, d("_id", p.fixture() + 7));
            });
            case C6 -> () -> db.getCollection("reviews").deleteOne(d("_id", p.fixture()));
            case U1 -> () -> setOrderStatus(p.order(), "PAID", "PENDING", false, t);
            case U2 -> () -> changeItem(db, p.item().id(), p.item().quantity(), true);
            case U3 -> {
                var original = db.getCollection("products").find(d("_id", p.product())).projection(d("attributes", 1)).first();
                yield () -> db.getCollection("products").updateOne(d("_id", p.product()), d("$set", d("attributes", original.get("attributes"))));
            }
            case U4 -> {
                var orders = db.getCollection("orders").find(pendingDay(p)).projection(d("_id", 1)).into(new ArrayList<>());
                yield () -> db.getCollection("orders").updateMany(d("_id", d("$in", ids(orders))), d("$set", d("status", "PENDING")));
            }
            case U5 -> {
                var products = quantities(db.getCollection("orders").find(d("_id", p.order())).projection(d("items", 1)).first());
                var original = db.getCollection("inventory").find(d("product_id", d("$in", List.copyOf(products.keySet()))))
                        .projection(d("quantity", 1, "updated_at", 1)).into(new ArrayList<>());
                yield () -> restore(db, "inventory", original, "quantity", "updated_at");
            }
            case U6 -> {
                var ids = db.getCollection("product_categories").distinct("product_id",
                        d("category_id", p.category()), Long.class).into(new ArrayList<>());
                var original = db.getCollection("products").find(d("supplier_id", p.supplier(), "_id", d("$in", ids)))
                        .projection(d("price", 1)).into(new ArrayList<>());
                yield () -> restore(db, "products", original, "price");
            }
            case D1 -> () -> deleteItem(db, p.item().id(), false);
            default -> throw new IllegalArgumentException("Expected write scenario");
        };
    }

    @Override
    public void setup(Scenario scenario, Scenario.Parameters p, int t) {
        var db = database.withTimeout(t, TimeUnit.SECONDS);
        switch (scenario) {
            case D1 -> expect(db.getCollection("orders").updateOne(d("_id", p.order()),
                    d("$push", d("items", item(p.order(), p.item())),
                      "$inc", d("total", decimal(p.item().quantity() * p.item().cents())))).getMatchedCount(), 1);
            case D2 -> {
                var order = p.fixtures().get(0);
                db.getCollection("orders").insertOne(order(order));
                transaction(t, session -> attachments(database, session, order.id(), order.id(), p.warehouse(), order.cents()));
            }
            case D3 -> createCustomer(p, true, t);
            case D4 -> insertOrders(db, p.fixtures());
            case D5, D6 -> products(p, scenario.batchSize, scenario == Scenario.D6 ? p.retiredColor() : p.color(), true, t);
            default -> { }
        }
    }

    private void transaction(int timeout, java.util.function.Consumer<com.mongodb.client.ClientSession> work) {
        try (var session = client.startSession(com.mongodb.ClientSessionOptions.builder()
                .defaultTimeout(timeout, TimeUnit.SECONDS).build())) {
            session.startTransaction();
            work.accept(session);
            session.commitTransaction();
        }
    }

    private static void insertOrders(MongoDatabase db, List<Scenario.Order> orders) {
        db.getCollection("orders").insertMany(orders.stream().map(MongoScenarios::order).toList(),
                new com.mongodb.client.model.InsertManyOptions().ordered(false));
    }

    private static Document order(Scenario.Order o) {
        return d("_id", o.id(), "id", o.id(), "user_id", o.user(), "address_id", o.user(), "status", o.status(),
                "total", decimal(o.cents()), "created_at", date(o.created()), "items",
                o.items().stream().map(it -> item(o.id(), it)).toList());
    }

    private static Document item(long order, Scenario.Item item) {
        return d("id", item.id(), "order_id", order, "product_id", item.product(), "quantity", item.quantity(),
                "unit_price", decimal(item.cents()));
    }

    private static void attachments(MongoDatabase db, com.mongodb.client.ClientSession session,
                                    long fixture, long order, int warehouse, long cents) {
        db.getCollection("payments").insertOne(session, d("_id", fixture + 6, "id", fixture + 6, "order_id", order,
                "method", "CARD", "amount", decimal(cents), "status", "PAID", "paid_at", date(Scenario.FIXTURE_DATE)));
        db.getCollection("shipments").insertOne(session, d("_id", fixture + 7, "id", fixture + 7, "order_id", order,
                "warehouse_id", warehouse, "carrier", "DHL", "status", "SHIPPED", "shipped_at", date(Scenario.FIXTURE_DATE)));
    }

    private void products(Scenario.Parameters p, int count, String color, boolean reviews, int t) {
        transaction(t, session -> {
            for (int i = 0; i < count; i++) {
                long id = p.fixture() + i;
                database.getCollection("products").insertOne(session, d("_id", id, "id", id, "supplier_id", p.supplier(),
                        "name", "Benchmark " + id, "sku", "BENCH-" + id, "price", decimal(2500),
                        "attributes", Document.parse(SqlScenarios.productJson(color))));
                database.getCollection("product_categories").insertOne(session, d("_id", id + ":" + p.category(),
                        "product_id", id, "category_id", p.category()));
                database.getCollection("inventory").insertOne(session, d("_id", id + ":" + p.warehouse(), "product_id", id,
                        "warehouse_id", p.warehouse(), "quantity", 100, "updated_at", date(Scenario.FIXTURE_DATE)));
                if (reviews) database.getCollection("reviews").insertMany(session, List.of(
                        review(p.fixture() + 100 + i * 2L, p.user(), id, 4, date(Scenario.FIXTURE_DATE)),
                        review(p.fixture() + 101 + i * 2L, p.user(), id, 5, date(Scenario.FIXTURE_DATE))));
            }
        });
    }

    private static Document pendingDay(Scenario.Parameters p) {
        return d("status", "PENDING", "created_at", d("$gte", date(p.day().atStartOfDay()),
                "$lt", date(p.day().plusDays(1).atStartOfDay())));
    }

    private static Date date(java.time.LocalDateTime date) { return Date.from(date.toInstant(ZoneOffset.UTC)); }
    private static Decimal128 decimal(long cents) { return new Decimal128(SqlScenarios.money(cents)); }
    private static List<Long> ids(List<Document> rows) {
        return rows.stream().map(row -> ((Number) row.get("_id")).longValue()).toList();
    }

    private static Map<Long, Integer> quantities(Document order) {
        Map<Long, Integer> quantities = new java.util.LinkedHashMap<>();
        for (var item : order.getList("items", Document.class)) {
            quantities.merge(((Number) item.get("product_id")).longValue(), item.getInteger("quantity"), Integer::sum);
        }
        return quantities;
    }

    private static void restore(MongoDatabase db, String collection, List<Document> rows, String... fields) {
        if (rows.isEmpty()) return;
        var updates = rows.stream().map(row -> {
            Document values = new Document();
            for (String field : fields) values.put(field, row.get(field));
            return new com.mongodb.client.model.UpdateOneModel<Document>(d("_id", row.get("_id")), d("$set", values));
        }).toList();
        db.getCollection(collection).bulkWrite(updates);
    }

    private static void changeItem(MongoDatabase db, long item, int quantity, boolean required) {
        var items = d("$map", d("input", "$items", "in", d("$cond", List.of(
                d("$eq", List.of("$$this.id", item)),
                d("$mergeObjects", List.of("$$this", d("quantity", quantity))), "$$this"))));
        changeItems(db, item, items, required);
    }

    private static void deleteItem(MongoDatabase db, long item, boolean required) {
        changeItems(db, item, d("$filter", d("input", "$items", "cond", d("$ne", List.of("$$this.id", item)))), required);
    }

    private static void changeItems(MongoDatabase db, long item, Document items, boolean required) {
        var total = d("$sum", d("$map", d("input", "$items",
                "in", d("$multiply", List.of("$$this.quantity", "$$this.unit_price")))));
        long count = db.getCollection("orders").updateOne(d("items.id", item),
                List.of(d("$set", d("items", items)), d("$set", d("total", total)))).getMatchedCount();
        if (required) expect(count, 1);
    }

    private static void deleteOrders(MongoDatabase db, com.mongodb.client.ClientSession session,
                                     List<Long> ids, boolean required) {
        var filter = d("$in", ids);
        long removed = db.getCollection("orders").deleteMany(session, d("_id", filter)).getDeletedCount();
        if (required) expect(removed, ids.size());
        db.getCollection("payments").deleteMany(session, d("order_id", filter));
        db.getCollection("shipments").deleteMany(session, d("order_id", filter));
    }

    private void deleteProducts(Document filter, int expected, int t) {
        transaction(t, session -> {
            var products = database.getCollection("products").find(session, filter).projection(d("_id", 1)).into(new ArrayList<>());
            var ids = ids(products);
            if (expected >= 0) expect(ids.size(), expected);
            if (ids.isEmpty()) return;
            Document matches = d("$in", ids);
            if (database.getCollection("orders").find(session, d("items.product_id", matches)).projection(d("_id", 1)).first() != null) {
                throw new IllegalStateException("Products are still referenced by orders");
            }
            database.getCollection("products").deleteMany(session, d("_id", matches));
            for (String collection : List.of("product_categories", "inventory", "reviews")) {
                database.getCollection(collection).deleteMany(session, d("product_id", matches));
            }
        });
    }

    private static void expect(long actual, long expected) { SqlScenarios.expect(actual, expected); }

    private void createCustomer(Scenario.Parameters p, boolean reviews, int timeout) {
        long id = p.fixture();
        Date created = Date.from(java.time.Instant.parse("2026-01-01T00:00:00Z"));
        try (var session = client.startSession(com.mongodb.ClientSessionOptions.builder()
                .defaultTimeout(timeout, TimeUnit.SECONDS).build())) {
            session.startTransaction();
            database.getCollection("users").insertOne(session, d("_id", id, "id", id,
                    "email", p.fixtureEmail(), "first_name", p.firstName(), "last_name", p.lastName(),
                    "created_at", created));
            database.getCollection("addresses").insertOne(session, d("_id", id, "id", id, "user_id", id,
                    "street", "Parkowa 1", "city", p.city(), "postal_code", "00-001", "country", "PL", "is_default", true));
            if (reviews) {
                database.getCollection("reviews").insertMany(session, List.of(
                        review(id + 1, id, p.product(), 4, created), review(id + 2, id, p.product(), 5, created)));
            }
            session.commitTransaction();
        }
    }

    private static Document review(long id, long user, long product, int rating, Date created) {
        return d("_id", id, "id", id, "user_id", user, "product_id", product, "rating", rating,
                "comment", "Benchmark", "created_at", created);
    }

    private void deleteCustomer(long id, boolean required, int timeout) {
        try (var session = client.startSession(com.mongodb.ClientSessionOptions.builder()
                .defaultTimeout(timeout, TimeUnit.SECONDS).build())) {
            session.startTransaction();
            if (database.getCollection("orders").find(session, d("user_id", id))
                    .projection(d("_id", 1)).first() != null) {
                throw new IllegalStateException("Customer still has orders");
            }
            long count = database.getCollection("users").deleteOne(session, d("_id", id)).getDeletedCount();
            if (required && count != 1) throw new IllegalStateException("Expected one customer to delete");
            database.getCollection("addresses").deleteMany(session, d("user_id", id));
            database.getCollection("reviews").deleteMany(session, d("user_id", id));
            session.commitTransaction();
        }
    }

    private void setOrderStatus(long id, String previous, String status, boolean required, int timeout) {
        long count = database.withTimeout(timeout, TimeUnit.SECONDS).getCollection("orders").updateOne(d("_id", id, "status", previous),
                d("$set", d("status", status))).getModifiedCount();
        if (required && count != 1) throw new IllegalStateException("Expected one order to update");
    }

    private List<List<Object>> query(String collection, int timeoutSeconds, Document... pipeline) {
        List<List<Object>> rows = new ArrayList<>();
        try (var cursor = database.withTimeout(timeoutSeconds, TimeUnit.SECONDS)
                .getCollection(collection).aggregate(List.of(pipeline)).iterator()) {
            while (cursor.hasNext()) {
                rows.add(cursor.next().getList("row", Object.class).stream()
                        .map(value -> value instanceof Decimal128 money ? money.bigDecimalValue() : value)
                        .toList());
            }
        }
        return rows;
    }

    private static Document lookup(String collection, String local, String foreign, String alias) {
        return d("$lookup", d("from", collection, "localField", local, "foreignField", foreign, "as", alias));
    }

    private static Document unwindOptional(String field) {
        return d("$unwind", d("path", "$" + field, "preserveNullAndEmptyArrays", true));
    }

    private static Document project(Object... fields) {
        return d("$project", d("_id", 0, "row", Arrays.asList(fields)));
    }

    private static Document d(Object... pairs) {
        Document document = new Document();
        for (int i = 0; i < pairs.length; i += 2) {
            document.append((String) pairs[i], pairs[i + 1]);
        }
        return document;
    }

    @Override
    public void close() {
        client.close();
    }
}
