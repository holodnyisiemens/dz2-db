package ru.ustinov.kennel.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations.TypedTuple;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.event.TransactionalEventListener;
import ru.ustinov.kennel.dto.DogRankDto;
import ru.ustinov.kennel.entity.Dog;
import ru.ustinov.kennel.repository.DogRepository;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;

@Service
public class DogRankingService {

    private static final Logger log = LoggerFactory.getLogger(DogRankingService.class);
    private static final String KEY = "dog:ranking:exhibitions";

    private final StringRedisTemplate redis;
    private final JdbcTemplate jdbc;
    private final DogRepository dogs;
    private boolean rebuildNeeded = true;

    public DogRankingService(StringRedisTemplate redis, JdbcTemplate jdbc, DogRepository dogs) {
        this.redis = redis;
        this.jdbc = jdbc;
        this.dogs = dogs;
    }

    public record ParticipationRegistered(Long dogId) {
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void rebuild() {
        rebuildNeeded = true;
        var scores = jdbc.query("SELECT dog_id, COUNT(*) FROM participations GROUP BY dog_id",
                (rs, row) -> TypedTuple.of(rs.getString(1), rs.getDouble(2)));
        redis.delete(KEY);
        if (!scores.isEmpty()) {
            redis.opsForZSet().add(KEY, new HashSet<>(scores));
        }
        rebuildNeeded = false;
    }

    @TransactionalEventListener
    public synchronized void update(ParticipationRegistered event) {
        try {
            if (rebuildNeeded || !redis.hasKey(KEY)) {
                rebuild();
            } else {
                Long count = jdbc.queryForObject("SELECT COUNT(*) FROM participations WHERE dog_id = ?",
                        Long.class, event.dogId());
                redis.opsForZSet().add(KEY, event.dogId().toString(), count);
            }
        } catch (DataAccessException exception) {
            rebuildNeeded = true;
            log.warn("Could not update dog ranking after a committed registration", exception);
        }
    }

    public synchronized List<DogRankDto> top(int limit) {
        ensureRanking();
        var scores = redis.opsForZSet().reverseRangeWithScores(KEY, 0, limit - 1);
        var ids = scores.stream().map(score -> Long.valueOf(score.getValue())).toList();
        var names = new HashMap<Long, String>();
        for (Dog dog : dogs.findAllById(ids)) {
            names.put(dog.getId(), dog.getName());
        }

        var result = new ArrayList<DogRankDto>();
        long rank = 1;
        for (var score : scores) {
            Long id = Long.valueOf(score.getValue());
            result.add(new DogRankDto(id, names.get(id), rank++, score.getScore().longValue()));
        }
        return result;
    }

    public synchronized Optional<DogRankDto> rank(Long id) {
        ensureRanking();
        String member = id.toString();
        Long rank = redis.opsForZSet().reverseRank(KEY, member);
        if (rank == null) {
            return Optional.empty();
        }
        Double score = redis.opsForZSet().score(KEY, member);
        if (score == null) {
            return Optional.empty();
        }
        return dogs.findById(id).map(dog -> new DogRankDto(id, dog.getName(), rank + 1, score.longValue()));
    }

    private void ensureRanking() {
        if (rebuildNeeded || !redis.hasKey(KEY)) {
            rebuild();
        }
    }
}
