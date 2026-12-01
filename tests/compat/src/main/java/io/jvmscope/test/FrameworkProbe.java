package io.jvmscope.test;

import com.alibaba.druid.pool.DruidDataSource;
import com.zaxxer.hikari.HikariDataSource;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.sql.DataSource;
import org.apache.commons.dbcp2.BasicDataSource;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.hibernate.SessionFactory;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.web.bind.annotation.*;

@SpringBootApplication
@RestController
public class FrameworkProbe {
    private final Map<String, Access> pools = new LinkedHashMap<>();

    public static void main(String[] args) {
        SpringApplication.run(FrameworkProbe.class,args);
    }

    public interface Mapper {
        @Select("select cast(#{v} as integer)") int probe(@Param("v") int value);
    }

    record Access(JdbcTemplate jdbc, SqlSessionFactory mybatis, SessionFactory hibernate) {
        Access(DataSource source) { this(new JdbcTemplate(source), mapper(source), orm(source)); }

        private static SqlSessionFactory mapper(DataSource source) {
            var cfg = new org.apache.ibatis.session.Configuration(new Environment("probe",new JdbcTransactionFactory(),source));
            cfg.addMapper(Mapper.class);
            return new SqlSessionFactoryBuilder().build(cfg);
        }

        private static SessionFactory orm(DataSource source) {
            var cfg = new org.hibernate.cfg.Configuration();
            cfg.getProperties().put("hibernate.connection.datasource",source);
            return cfg.buildSessionFactory();
        }
    }

    // Publish one DataSource for Spring's own JDBC auto-configuration. Each probe uses its explicitly named pool.
    @Bean DataSource dataSource() {
        String url = System.getenv("SMOKE_JDBC_URL");
        String user = System.getenv("SMOKE_DB_USER");
        String password = System.getenv("SMOKE_DB_PASSWORD");
        var direct = new DriverManagerDataSource(url,user,password);
        var hikari = new HikariDataSource();
        hikari.setJdbcUrl(url);
        hikari.setUsername(user);
        hikari.setPassword(password);
        hikari.setMaximumPoolSize(2);
        var druid = new DruidDataSource();
        druid.setUrl(url);
        druid.setUsername(user);
        druid.setPassword(password);
        var dbcp = new BasicDataSource();
        dbcp.setUrl(url);
        dbcp.setUsername(user);
        dbcp.setPassword(password);
        pools.put("direct", new Access(direct));
        pools.put("hikari", new Access(hikari));
        pools.put("druid", new Access(druid));
        pools.put("dbcp2", new Access(dbcp));
        return direct;
    }

    @GetMapping("/health")
    String health() { return "ready"; }

    @GetMapping("/probe/{pool}/{access}/{value}")
    int probe(@PathVariable("pool") String pool, @PathVariable("access") String access, @PathVariable("value") int value) {
        var selected = pools.get(pool);
        return switch (access) {
            case "jdbc" -> selected.jdbc.queryForObject("select cast(? as integer)",Integer.class,value);
            case "mybatis" -> {
                try (var session = selected.mybatis.openSession()) {
                    yield session.getMapper(Mapper.class).probe(value);
                }
            }
            case "hibernate" -> {
                try (var session = selected.hibernate.openSession()) {
                    yield ((Number) session.createNativeQuery("select cast(:v as integer)")
                            .setParameter("v",value).getSingleResult()).intValue();
                }
            }
            default -> throw new IllegalArgumentException("Unknown access strategy");
        };
    }
}
