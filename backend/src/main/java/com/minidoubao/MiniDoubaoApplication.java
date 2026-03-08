package com.minidoubao;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableAsync;

@SpringBootApplication
@MapperScan("com.minidoubao.mapper")
@EnableAsync
public class MiniDoubaoApplication {

    public static void main(String[] args) {
        SpringApplication.run(MiniDoubaoApplication.class, args);
    }
}
