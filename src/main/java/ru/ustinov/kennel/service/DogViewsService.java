package ru.ustinov.kennel.service;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.List;

@Service
public class DogViewsService {

    private static final DefaultRedisScript<Long> INCREMENT_WITH_TTL = new DefaultRedisScript<>("""
            local count = redis.call('INCR', KEYS[1])
            if count == 1 then
                redis.call('EXPIRE', KEYS[1], 60)
            end
            return count
            """, Long.class);

    private final StringRedisTemplate redis;

    public DogViewsService(StringRedisTemplate redis) {
        this.redis = redis;
    }

    public long increment(Long dogId) {
        return redis.execute(INCREMENT_WITH_TTL, List.of("dog:views:" + dogId));
    }
}
