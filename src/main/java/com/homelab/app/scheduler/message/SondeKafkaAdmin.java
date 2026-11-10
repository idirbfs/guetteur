package com.homelab.app.scheduler.message;

import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.DescribeClusterOptions;
import org.apache.kafka.clients.admin.ListTopicsOptions;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/** Sonde réelle : client d'administration Kafka ({@code describeCluster} puis {@code listTopics}). */
@Component
@ConditionalOnProperty(name = "scheduler.message.enabled", havingValue = "true")
public class SondeKafkaAdmin implements SondeKafka {

    @Override
    public Cluster sonder(Map<String, Object> configuration, Duration delai) throws Exception {
        int ms = (int) Math.max(1, Math.min(delai.toMillis(), Integer.MAX_VALUE));
        Map<String, Object> cfg = new HashMap<>(configuration);
        cfg.put("request.timeout.ms", ms);
        cfg.put("default.api.timeout.ms", ms);
        cfg.put("client.id", "app0000-test");
        Admin admin = Admin.create(cfg);
        try {
            int brokers = admin.describeCluster(new DescribeClusterOptions().timeoutMs(ms))
                    .nodes().get(ms, TimeUnit.MILLISECONDS).size();
            var topics = admin.listTopics(new ListTopicsOptions().timeoutMs(ms))
                    .names().get(ms, TimeUnit.MILLISECONDS).stream().sorted().toList();
            return new Cluster(brokers, topics);
        } finally {
            admin.close(Duration.ofSeconds(2));
        }
    }
}
