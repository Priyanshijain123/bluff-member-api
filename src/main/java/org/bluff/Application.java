package org.bluff;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.Bean;
import org.springframework.beans.factory.annotation.Value;
import java.time.LocalDate;
import java.sql.SQLException;

@SpringBootApplication
public class Application {
    public static void main(String[] args) { SpringApplication.run(Application.class,args); }

    @Bean
    Store store(@Value("${DB_PATH:members.sqlite}") String path,
                @Value("${AS_OF:2026-12-11}") String asOf) throws SQLException {
        return new Store(path,LocalDate.parse(asOf));
    }
}
