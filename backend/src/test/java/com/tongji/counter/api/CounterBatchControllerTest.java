package com.tongji.counter.api;

import com.tongji.auth.exception.BusinessException;
import com.tongji.auth.token.JwtService;
import com.tongji.counter.service.CounterService;
import org.junit.jupiter.api.Test;
import org.springframework.security.oauth2.jwt.Jwt;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CounterBatchControllerTest {

    @Test
    void batchUsesJwtIdentityAndReturnsRealCountsAndViewerState() {
        CounterService counters = mock(CounterService.class);
        JwtService jwtService = mock(JwtService.class);
        Jwt jwt = mock(Jwt.class);
        when(jwtService.extractUserId(jwt)).thenReturn(7L);
        Map<String, Map<String, Long>> counts = new LinkedHashMap<>();
        counts.put("12", Map.of("like", 3L, "fav", 2L));
        when(counters.getCountsBatch("knowpost", List.of("12"), List.of("like", "fav"))).thenReturn(counts);
        when(counters.isLiked("knowpost", "12", 7L)).thenReturn(true);
        when(counters.isFaved("knowpost", "12", 7L)).thenReturn(false);
        CounterBatchController controller = new CounterBatchController(counters, jwtService);

        CounterBatchController.BatchResponse response = controller.batch(
                new CounterBatchController.BatchRequest(List.of("12")), jwt);

        CounterBatchController.Interaction item = response.items().get("12");
        assertEquals(3L, item.likeCount());
        assertEquals(2L, item.favoriteCount());
        assertTrue(item.liked());
        verify(jwtService).extractUserId(jwt);
        verify(counters).isLiked("knowpost", "12", 7L);
    }

    @Test
    void batchRejectsMoreThanFiftyIdsBeforeReadingCounters() {
        CounterService counters = mock(CounterService.class);
        JwtService jwtService = mock(JwtService.class);
        CounterBatchController controller = new CounterBatchController(counters, jwtService);
        List<String> ids = new ArrayList<>();
        for (int i = 1; i <= 51; i++) {
            ids.add(Integer.toString(i));
        }

        assertThrows(BusinessException.class,
                () -> controller.batch(new CounterBatchController.BatchRequest(ids), mock(Jwt.class)));
    }

    @Test
    void batchRejectsEmptyInvalidAndDuplicateIds() {
        CounterBatchController controller = new CounterBatchController(
                mock(CounterService.class), mock(JwtService.class));
        Jwt jwt = mock(Jwt.class);

        assertThrows(BusinessException.class,
                () -> controller.batch(new CounterBatchController.BatchRequest(List.of()), jwt));
        assertThrows(BusinessException.class,
                () -> controller.batch(new CounterBatchController.BatchRequest(List.of("not-a-number")), jwt));
        assertThrows(BusinessException.class,
                () -> controller.batch(new CounterBatchController.BatchRequest(List.of("12", "12")), jwt));
    }
}
