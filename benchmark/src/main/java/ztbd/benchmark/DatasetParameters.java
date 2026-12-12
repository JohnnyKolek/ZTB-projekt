package ztbd.benchmark;

import java.io.IOException;
import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

final class DatasetParameters {
    private final Path csv;
    private final long users;
    private final long orders;
    private final long products;
    private final long items;

    DatasetParameters(Path csv, long users, long orders, long products, long items) {
        this.csv = csv;
        this.users = users;
        this.orders = orders;
        this.products = products;
        this.items = items;
    }

    Map<Scenario, List<Scenario.Parameters>> build(List<Scenario> scenarios, int limit) throws IOException {
        Map<Scenario, List<Scenario.Parameters>> result = new LinkedHashMap<>();
        Set<Long> selectedItems = new HashSet<>();
        Map<Scenario, List<Long>> itemIds = new HashMap<>();
        Set<Long> orderUsers = new HashSet<>();
        Set<Long> productPrices = new HashSet<>();
        List<String[]> pending = new ArrayList<>();
        for (Scenario scenario : scenarios) {
            var params = scenario.parameters(users, orders, products, limit);
            result.put(scenario, params);
            if (scenario == Scenario.U2 || scenario == Scenario.C6) {
                Random random = new Random(42 + scenario.ordinal());
                Set<Long> unique = new java.util.LinkedHashSet<>();
                while (unique.size() < params.size()) unique.add(random.nextLong(items) + 1);
                var ids = List.copyOf(unique);
                itemIds.put(scenario, ids);
                selectedItems.addAll(ids);
            }
            if (scenario == Scenario.D1) params.forEach(p -> productPrices.add(p.product()));
        }
        Map<Long, String[]> itemRows = selectedItems.isEmpty() ? Map.of() : select("order_items", selectedItems);
        if (itemIds.containsKey(Scenario.C6)) {
            itemIds.get(Scenario.C6).forEach(id -> orderUsers.add(Long.parseLong(itemRows.get(id)[2])));
        }
        int pendingCount = Math.max(result.getOrDefault(Scenario.C5, List.of()).size(),
                result.getOrDefault(Scenario.U1, List.of()).size());
        Map<Long, String[]> orderRows = pendingCount == 0 && orderUsers.isEmpty()
                ? Map.of() : selectOrders(orderUsers, pendingCount, pending);
        for (var entry : result.entrySet()) {
            Scenario scenario = entry.getKey();
            var params = entry.getValue();
            for (int i = 0; i < params.size(); i++) {
                var p = params.get(i);
                if (scenario == Scenario.U1 || scenario == Scenario.C5) {
                    var order = pending.get(i);
                    p = p.withExisting(Long.parseLong(order[1]), Long.parseLong(order[0]), p.product(), null, cents(order[4]));
                } else if (scenario == Scenario.U2 || scenario == Scenario.C6) {
                    var row = itemRows.get(itemIds.get(scenario).get(i));
                    long orderId = Long.parseLong(row[2]);
                    long userId = scenario == Scenario.C6 ? Long.parseLong(orderRows.get(orderId)[1]) : p.user();
                    var item = new Scenario.Item(Long.parseLong(row[0]), Long.parseLong(row[1]),
                            Integer.parseInt(row[3]), cents(row[4]));
                    p = p.withExisting(userId, orderId, item.product(), item, 0);
                } else if (scenario == Scenario.C2 || scenario == Scenario.C3
                        || scenario == Scenario.D2 || scenario == Scenario.D4) {
                    var batch = makeOrders(scenario, p);
                    batch.forEach(o -> o.items().forEach(item -> productPrices.add(item.product())));
                    p = p.withFixtures(batch, null);
                }
                params.set(i, p);
            }
        }
        var prices = productPrices.isEmpty() ? Map.<Long, Long>of() : prices(productPrices);
        for (var entry : result.entrySet()) {
            var params = entry.getValue();
            for (int i = 0; i < params.size(); i++) {
                var p = params.get(i);
                if (entry.getKey() == Scenario.D1) {
                    params.set(i, p.withFixtures(List.of(), new Scenario.Item(p.fixture(), p.product(), 1, prices.get(p.product()))));
                } else if (!p.fixtures().isEmpty()) {
                    params.set(i, p.withFixtures(p.fixtures().stream()
                            .map(o -> new Scenario.Order(o.id(), o.user(), o.status(), o.created(),
                                    o.items().stream().map(it -> new Scenario.Item(it.id(), it.product(),
                                            it.quantity(), prices.get(it.product()))).toList())).toList(), null));
                }
            }
        }
        return result;
    }

    private List<Scenario.Order> makeOrders(Scenario scenario, Scenario.Parameters p) {
        var random = new Random(p.fixture() + 42);
        List<Scenario.Order> batch = new ArrayList<>();
        for (int pos = 0; pos < scenario.batchSize; pos++) {
            long id = p.fixture() + pos * 8L;
            List<Scenario.Item> orderItems = new ArrayList<>();
            int size = random.nextInt(1, 6);
            for (int i = 1; i <= size; i++) {
                orderItems.add(new Scenario.Item(id + i, random.nextLong(products) + 1, random.nextInt(1, 5), 0));
            }
            long user = pos == 0 ? p.user() : random.nextLong(users) + 1;
            batch.add(new Scenario.Order(id, user, scenario == Scenario.D4 ? "CANCELLED" : "PENDING",
                    scenario == Scenario.D4 ? Scenario.OLD_ORDER_DATE : Scenario.FIXTURE_DATE, orderItems));
        }
        return batch;
    }

    private Map<Long, String[]> select(String table, Set<Long> ids) throws IOException {
        Map<Long, String[]> result = new HashMap<>();
        try (var reader = Files.newBufferedReader(csv.resolve(table + ".csv"))) {
            reader.readLine();
            String line;
            while ((line = reader.readLine()) != null && result.size() < ids.size()) {
                long id = Long.parseLong(line.substring(0, line.indexOf(',')));
                if (ids.contains(id)) result.put(id, line.split(",", -1));
            }
        }
        if (result.size() != ids.size()) throw new IOException("Missing IDs in " + table);
        return result;
    }

    private Map<Long, Long> prices(Set<Long> ids) throws IOException {
        Map<Long, Long> prices = new HashMap<>();
        try (var reader = Files.newBufferedReader(csv.resolve("products.csv"))) {
            reader.readLine();
            String line;
            while ((line = reader.readLine()) != null && prices.size() < ids.size()) {
                long id = Long.parseLong(line.substring(0, line.indexOf(',')));
                if (ids.contains(id)) prices.put(id, cents(splitPrefix(line, 5).get(4)));
            }
        }
        if (prices.size() != ids.size()) throw new IOException("Missing IDs in products");
        return prices;
    }

    // Only the leading fields are needed; names may contain quoted commas or escaped quotes.
    private static List<String> splitPrefix(String line, int count) {
        List<String> fields = new ArrayList<>();
        int start = 0;
        boolean quoted = false;
        for (int i = 0; i < line.length() && fields.size() < count; i++) {
            if (line.charAt(i) == '"') quoted = !quoted;
            if (line.charAt(i) == ',' && !quoted) {
                fields.add(line.substring(start, i));
                start = i + 1;
            }
        }
        return fields;
    }

    private Map<Long, String[]> selectOrders(Set<Long> ids, int count, List<String[]> pending) throws IOException {
        Map<Long, String[]> found = new HashMap<>();
        var random = new Random(42);
        long seen = 0;
        try (var reader = Files.newBufferedReader(csv.resolve("orders.csv"))) {
            reader.readLine();
            String line;
            while ((line = reader.readLine()) != null) {
                long id = Long.parseLong(line.substring(0, line.indexOf(',')));
                if (ids.contains(id)) found.put(id, line.split(",", -1));
                if (count > 0 && line.contains(",PENDING,")) {
                    seen++;
                    if (pending.size() < count) pending.add(line.split(",", -1));
                    else {
                        long slot = random.nextLong(seen);
                        if (slot < count) pending.set((int) slot, line.split(",", -1));
                    }
                }
            }
        }
        if (found.size() != ids.size() || pending.size() != count) throw new IOException("Missing orders in dataset");
        return found;
    }

    private static long cents(String value) { return new BigDecimal(value).movePointRight(2).longValueExact(); }
}
