package com.atlas.ad.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

@Configuration
@EnableConfigurationProperties({AdProperties.class, AdCloseProperties.class})
public class AdConfiguration {
}
