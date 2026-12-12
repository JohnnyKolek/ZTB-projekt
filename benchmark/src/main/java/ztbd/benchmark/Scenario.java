package ztbd.benchmark;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;

enum Scenario {
    C1(1000), C2(1000), C3(10, 1000), C4(1000), C5(1000), C6(200),
    R1(1000), R2(500), R3(500), R4(20), R5(200), R6(100),
    U1(1000), U2(500), U3(1000), U4(20), U5(500), U6(50),
    D1(500), D2(500), D3(500), D4(10, 100), D5(200), D6(10, 20);

    static final LocalDateTime FIXTURE_DATE = LocalDateTime.of(2026, 1, 1, 0, 0);
    static final LocalDateTime RETENTION_DATE = LocalDateTime.of(2025, 1, 1, 0, 0);
    static final LocalDateTime OLD_ORDER_DATE = RETENTION_DATE.minusDays(15);

    final int operations;
    final int batchSize;

    Scenario(int operations) {
        this(operations, 1);
    }

    Scenario(int operations, int batchSize) {
        this.operations = operations;
        this.batchSize = batchSize;
    }

    boolean readOnly() { return name().startsWith("R"); }

    record Item(long id, long product, int quantity, long cents) {}
    record Order(long id, long user, String status, LocalDateTime created, List<Item> items) {
        long cents() { return items.stream().mapToLong(item -> item.quantity() * item.cents()).sum(); }
    }

    record Parameters(long user, long order, long product, LocalDate day, int lowPrice, String color,
                      long fixture, int supplier, int category, int warehouse, int rating, int weight,
                      List<Order> fixtures, Item item, long amountCents) {
        String email() { return "user-" + user + "@example.test"; }
        String fixtureEmail() { return "bench-" + fixture + "@example.test"; }
        String firstName() { return List.of("Anna", "Jan", "Ewa").get((int) (user % 3)); }
        String lastName() { return List.of("Nowak", "Lis", "Kowal").get((int) (order % 3)); }
        String city() { return List.of("Krakow", "Gdansk", "Warszawa").get((int) (product % 3)); }
        String retiredColor() { return "ret-" + fixture; }
        Parameters withExisting(long userId, long orderId, long productId, Item selected, long amount) {
            return new Parameters(userId, orderId, productId, day, lowPrice, color, fixture,
                    supplier, category, warehouse, rating, weight, fixtures, selected, amount);
        }
        Parameters withFixtures(List<Order> orders, Item selected) {
            return new Parameters(user, order, product, day, lowPrice, color, fixture,
                    supplier, category, warehouse, rating, weight, orders, selected, amountCents);
        }
    }

    List<Parameters> parameters(long users, long orders, long products, int limit) {
        Random random = new Random(42L + ordinal());
        List<Parameters> parameters = new ArrayList<>();
        List<LocalDate> days = new ArrayList<>();
        for (int day = 0; day < 359; day++) days.add(LocalDate.of(2025, 1, 1).plusDays(day));
        java.util.Collections.shuffle(days, random);
        for (int position = 0; position < Math.min(limit, operations); position++) {
            parameters.add(new Parameters(
                    random.nextLong(users) + 1, random.nextLong(orders) + 1, random.nextLong(products) + 1,
                    this == U4 ? days.get(position) : days.get(random.nextInt(days.size())), random.nextInt(2451),
                    List.of("zielony", "czarny", "biały").get(random.nextInt(3)),
                    1_000_000_000_000L + position * 10_000L, random.nextInt(1, 13),
                    random.nextInt(5, 25), random.nextInt(1, 6), random.nextInt(1, 6),
                    random.nextInt(100, 3001), List.of(), null, 0));
        }
        return parameters;
    }
}
