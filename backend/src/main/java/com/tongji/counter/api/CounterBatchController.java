package com.tongji.counter.api;

import com.tongji.auth.exception.BusinessException;
import com.tongji.auth.exception.ErrorCode;
import com.tongji.auth.token.JwtService;
import com.tongji.counter.service.CounterService;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@RestController
@RequestMapping("/api/counter/knowpost")
public class CounterBatchController {

    private static final int MAX_IDS = 50;
    private static final List<String> METRICS = List.of("like", "fav");

    private final CounterService counterService;
    private final JwtService jwtService;

    public CounterBatchController(CounterService counterService, JwtService jwtService) {
        this.counterService = counterService;
        this.jwtService = jwtService;
    }

    @PostMapping("/batch")
    public BatchResponse batch(@RequestBody BatchRequest request, @AuthenticationPrincipal Jwt jwt) {
        List<String> ids = validate(request);
        long userId = jwtService.extractUserId(jwt);
        Map<String, Map<String, Long>> counts = counterService.getCountsBatch("knowpost", ids, METRICS);
        Map<String, Interaction> items = new LinkedHashMap<>();
        for (String id : ids) {
            Map<String, Long> values = counts.getOrDefault(id, Map.of());
            items.put(id, new Interaction(
                    values.getOrDefault("like", 0L),
                    values.getOrDefault("fav", 0L),
                    counterService.isLiked("knowpost", id, userId),
                    counterService.isFaved("knowpost", id, userId)
            ));
        }
        return new BatchResponse(items);
    }

    private List<String> validate(BatchRequest request) {
        if (request == null || request.ids() == null || request.ids().isEmpty() || request.ids().size() > MAX_IDS) {
            throw new BusinessException(ErrorCode.BAD_REQUEST, "ids must contain between 1 and 50 values");
        }
        Set<String> unique = new HashSet<>();
        for (String id : request.ids()) {
            if (id == null || !id.matches("[1-9][0-9]*") || !unique.add(id)) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "ids must be unique positive integers");
            }
            try {
                Long.parseUnsignedLong(id);
            } catch (NumberFormatException ex) {
                throw new BusinessException(ErrorCode.BAD_REQUEST, "id is outside the supported range");
            }
        }
        return List.copyOf(request.ids());
    }

    public record BatchRequest(List<String> ids) {}

    public record Interaction(long likeCount, long favoriteCount, boolean liked, boolean faved) {}

    public record BatchResponse(Map<String, Interaction> items) {}
}
