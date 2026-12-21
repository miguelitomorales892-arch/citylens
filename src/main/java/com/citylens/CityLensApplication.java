package com.citylens;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@MapperScan("com.citylens.mapper")
@SpringBootApplication
public class CityLensApplication {

  public static void main(String[] args) {
    SpringApplication.run(CityLensApplication.class, args);
  }
}
