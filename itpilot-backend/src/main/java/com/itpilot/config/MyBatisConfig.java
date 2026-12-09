package com.itpilot.config;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.context.annotation.Configuration;

@Configuration
@MapperScan("com.itpilot.ticket.mapper")
public class MyBatisConfig {
}
