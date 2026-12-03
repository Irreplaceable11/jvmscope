package io.jvmscope.server;

import java.nio.file.Path;
import java.util.Map;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("jvmscope")
record Settings(String adminToken, Map<String, String> apps,
                Path dataDir, int grpcPort, int queueCapacity, int reportIntervalSec, Hardening hardening,
                String adminUsername, String adminPassword) {
    @ConstructorBinding
    Settings {
        if (apps == null) apps = Map.of();
        if (hardening == null) hardening = Hardening.defaults();
    }

    Settings(String adminToken, Map<String, String> apps, Path dataDir,
             int grpcPort, int queueCapacity, int reportIntervalSec) {
        this(adminToken, apps, dataDir, grpcPort, queueCapacity, reportIntervalSec, null, "", "");
    }

    record Hardening(String grpcTlsCert, String grpcTlsKey, @DefaultValue("7") int detailRetentionDays,
                     @DefaultValue("30") int metricRetentionDays) {
        Hardening {
            grpcTlsCert = grpcTlsCert == null ? "" : grpcTlsCert.trim();
            grpcTlsKey = grpcTlsKey == null ? "" : grpcTlsKey.trim();
            if (grpcTlsCert.isEmpty() != grpcTlsKey.isEmpty())
                throw new IllegalArgumentException("gRPC TLS requires both a PEM certificate chain and private key");
            if (detailRetentionDays < 1 || metricRetentionDays < 1)
                throw new IllegalArgumentException("Retention periods must be positive numbers of days");
        }

        static Hardening defaults() { return new Hardening("", "", 7, 30); }
    }
}
