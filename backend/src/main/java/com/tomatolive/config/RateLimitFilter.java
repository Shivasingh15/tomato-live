package com.tomatolive.config;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.tomatolive.auth.JwtPrincipal;
import com.tomatolive.common.ApiError;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.time.Duration;
import java.util.Map;

@Component
public class RateLimitFilter extends OncePerRequestFilter {

    private static final int USER_GENERAL_LIMIT_PER_MIN = 300;
    private static final int RIDER_HIGH_FREQ_LIMIT_PER_MIN = 600;
    private static final int IP_FALLBACK_LIMIT_PER_MIN = 3000;

    private final StringRedisTemplate redisTemplate;
    private final ObjectMapper objectMapper;

    public RateLimitFilter(StringRedisTemplate redisTemplate, ObjectMapper objectMapper) {
        this.redisTemplate = redisTemplate;
        this.objectMapper = objectMapper;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        String path = request.getRequestURI();
        if (!path.startsWith("/api/") || path.startsWith("/api/payments/webhook") || path.startsWith("/api/eval/")) {
            filterChain.doFilter(request, response);
            return;
        }

        Authentication auth = SecurityContextHolder.getContext().getAuthentication();
        String subjectKey;
        int limit;
        if (auth != null && auth.getPrincipal() instanceof JwtPrincipal principal) {
            boolean isRiderHighFreq = path.endsWith("/location") || path.endsWith("/offers");
            subjectKey = "user:" + principal.userId() + (isRiderHighFreq ? ":hf" : ":gen");
            limit = isRiderHighFreq ? RIDER_HIGH_FREQ_LIMIT_PER_MIN : USER_GENERAL_LIMIT_PER_MIN;
        } else {
            subjectKey = "ip:" + request.getRemoteAddr();
            limit = IP_FALLBACK_LIMIT_PER_MIN;
        }

        long minuteBucket = System.currentTimeMillis() / 60_000L;
        String redisKey = "ratelimit:" + subjectKey + ":" + minuteBucket;

        try {
            Long count = redisTemplate.opsForValue().increment(redisKey);
            if (count != null && count == 1L) {
                redisTemplate.expire(redisKey, Duration.ofSeconds(65));
            }
            if (count != null && count > limit) {
                response.setStatus(HttpStatus.TOO_MANY_REQUESTS.value());
                response.setHeader("Retry-After", "60");
                response.setContentType(MediaType.APPLICATION_JSON_VALUE);
                ApiError err = ApiError.of("RATE_LIMIT_EXCEEDED", "Too many requests", Map.of("limitPerMinute", limit), path);
                response.getWriter().write(objectMapper.writeValueAsString(err));
                return;
            }
        } catch (Exception ignored) {
            // Fail open if Redis is temporarily unavailable
        }

        filterChain.doFilter(request, response);
    }
}
