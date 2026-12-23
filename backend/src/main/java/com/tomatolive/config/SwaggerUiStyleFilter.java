package com.tomatolive.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingResponseWrapper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

@Component
public class SwaggerUiStyleFilter extends OncePerRequestFilter {

    private static final String EXTRA_CSS = """
            
            /* Make entire horizontal schema row clickable, arrow right next to text */
            .swagger-ui section.models .model-container {
                width: 100% !important;
            }
            .swagger-ui section.models .model-container .model-box {
                display: block !important;
                width: 100% !important;
            }
            .swagger-ui .model-box-control {
                display: flex !important;
                width: 100% !important;
                align-items: center !important;
                justify-content: flex-start !important;
                gap: 8px !important;
                text-align: left !important;
                cursor: pointer !important;
            }
            .swagger-ui .model-box-control .model-toggle {
                position: relative !important;
                top: 1px !important;
                margin: 0 !important;
                flex-shrink: 0 !important;
            }
            """;

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain filterChain)
            throws ServletException, IOException {
        if (!request.getRequestURI().endsWith("/swagger-ui/swagger-ui.css")) {
            filterChain.doFilter(request, response);
            return;
        }

        ContentCachingResponseWrapper wrapper = new ContentCachingResponseWrapper(response);
        filterChain.doFilter(request, wrapper);
        byte[] original = wrapper.getContentAsByteArray();
        byte[] extra = EXTRA_CSS.getBytes(StandardCharsets.UTF_8);

        response.setContentLength(original.length + extra.length);
        response.getOutputStream().write(original);
        response.getOutputStream().write(extra);
    }
}
