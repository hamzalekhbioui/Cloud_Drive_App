package com.cloud.drive.controller;

import com.cloud.drive.dto.billing.UsageResponse;
import com.cloud.drive.service.UsageService;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

/** Reports storage and AI usage. The path predates the removal of payments and is kept for clients. */
@RestController
public class UsageController {

    private final UsageService usageService;

    public UsageController(UsageService usageService) {
        this.usageService = usageService;
    }

    @GetMapping("/api/billing/usage")
    public UsageResponse getUsage(@AuthenticationPrincipal UserDetails user) {
        return usageService.getUsage(user.getUsername());
    }
}
