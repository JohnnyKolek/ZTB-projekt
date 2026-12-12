package ztbd.benchmark;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.autoconfigure.mongo.MongoAutoConfiguration;
import org.springframework.boot.autoconfigure.neo4j.Neo4jAutoConfiguration;

@SpringBootApplication(exclude = {MongoAutoConfiguration.class, Neo4jAutoConfiguration.class})
public class BenchmarkApplication {
    public static void main(String[] args) {
        // Generated SQL timestamps represent UTC; JDBC must preserve them even in local DST gaps.
        java.util.TimeZone.setDefault(java.util.TimeZone.getTimeZone("UTC"));
        var context = SpringApplication.run(BenchmarkApplication.class, args);
        if (context.getEnvironment().containsProperty("benchmark.request")) {
            context.close();
        }
    }
}
