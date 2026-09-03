package com.spotilike.userservice.config;

import com.spotilike.userservice.dto.CachedAuthDto;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.serializer.JacksonJsonRedisSerializer;
import org.springframework.data.redis.serializer.StringRedisSerializer;
import tools.jackson.databind.json.JsonMapper;

@Configuration
public class RedisConfig {

    @Bean
    RedisTemplate<String, CachedAuthDto> redisTemplate(RedisConnectionFactory cf) {
        RedisTemplate<String, CachedAuthDto> tpl = new RedisTemplate<>();

        JsonMapper jsonMapper = JsonMapper.builder()
                .findAndAddModules()
                .build();

        tpl.setConnectionFactory(cf);
        tpl.setKeySerializer(new StringRedisSerializer());
        tpl.setValueSerializer(new JacksonJsonRedisSerializer<>(jsonMapper, CachedAuthDto.class));
        return tpl;
    }
}
