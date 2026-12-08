package com.smartlb.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class SmartLbGatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(SmartLbGatewayApplication.class, args);
    }
}
