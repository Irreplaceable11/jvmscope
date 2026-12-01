package io.jvmscope.server;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;

@SpringBootApplication
@EnableConfigurationProperties(Settings.class)
public class JvmScopeApplication {
    public static void main(String[] args) {
        SpringApplication.run(JvmScopeApplication.class, args);
    }
}
