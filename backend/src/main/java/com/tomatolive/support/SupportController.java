package com.tomatolive.support;

import com.tomatolive.auth.JwtPrincipal;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.*;

import java.util.Map;
import java.util.UUID;

@RestController
@RequestMapping("/api/support")
public class SupportController {

    private final SupportService supportService;

    public SupportController(SupportService supportService) {
        this.supportService = supportService;
    }

    public record SupportAskRequest(@NotNull UUID orderId, @NotBlank String question) {}

    @PostMapping("/ask")
    public ResponseEntity<Map<String, Object>> ask(
            @Valid @RequestBody SupportAskRequest req,
            @AuthenticationPrincipal JwtPrincipal principal) {
        return ResponseEntity.ok(supportService.ask(req.orderId(), req.question(), principal));
    }
}
