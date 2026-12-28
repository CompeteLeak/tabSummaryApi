package com.competeleak.summarizer.controller;

import com.competeleak.summarizer.filter.ApiKeyAuthFilter;
import com.competeleak.summarizer.model.User;
import com.competeleak.summarizer.service.SummarizeService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api")
public class SummarizeController {

    private final SummarizeService summarizeService;

    public SummarizeController(SummarizeService summarizeService) {
        this.summarizeService = summarizeService;
    }

    /** Limits are well above what the extension sends (8,000 chars of text) and block oversized abuse. */
    public record SummarizeRequest(@NotBlank @Size(max = 2048) String url,
                                   @NotBlank @Size(max = 20_000) String content) {}

    @PostMapping("/summarize")
    public ResponseEntity<SummarizeService.SummaryResponse> summarize(
            @Valid @RequestBody SummarizeRequest request,
            HttpServletRequest httpRequest) {

        User user = (User) httpRequest.getAttribute(ApiKeyAuthFilter.USER_ATTRIBUTE);
        String clientIp = httpRequest.getHeader("X-Forwarded-For") != null
                ? httpRequest.getHeader("X-Forwarded-For").split(",")[0].trim()
                : httpRequest.getRemoteAddr();

        SummarizeService.SummaryResponse response = summarizeService.summarize(
                request.url(), request.content(), user, clientIp);
        return ResponseEntity.ok(response);
    }
}
