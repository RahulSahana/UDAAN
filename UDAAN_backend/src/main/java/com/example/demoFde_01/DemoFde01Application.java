package com.example.demoFde_01;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class DemoFde01Application {

	public static void main(String[] args) {
		SpringApplication.run(DemoFde01Application.class, args);
	}

}
