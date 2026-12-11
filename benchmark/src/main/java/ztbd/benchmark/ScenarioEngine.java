package ztbd.benchmark;

import java.util.List;
import java.util.Map;

interface ScenarioEngine extends AutoCloseable {
    enum Database { postgres, mariadb, mongodb, neo4j }

    List<List<Object>> execute(Scenario scenario, Scenario.Parameters parameters, int timeoutSeconds) throws Exception;

    interface Cleanup {
        void restore() throws Exception;
    }

    Cleanup capture(Scenario scenario, Scenario.Parameters parameters, int timeout) throws Exception;
    void setup(Scenario scenario, Scenario.Parameters parameters, int timeout) throws Exception;

    static ScenarioEngine connect(Database database, Map<String, String> settings) throws Exception {
        return switch (database) {
            case postgres, mariadb -> new SqlScenarios(database, settings);
            case mongodb -> new MongoScenarios(settings);
            case neo4j -> new NeoScenarios(settings);
        };
    }

    static String setting(Map<String, String> settings, String key, String fallback) {
        return System.getenv().getOrDefault(key, settings.getOrDefault(key, fallback));
    }
}
