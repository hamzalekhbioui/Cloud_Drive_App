package com.cloud.drive.service;

import com.cloud.drive.dto.plan.PlanResponse;
import com.cloud.drive.exception.ApiException;
import com.cloud.drive.model.Plan;
import com.cloud.drive.repository.PlanRepository;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.List;

@Service
public class PlanService {

    private final PlanRepository planRepository;

    public PlanService(PlanRepository planRepository) {
        this.planRepository = planRepository;
    }

    @Transactional(readOnly = true)
    public List<PlanResponse> getActivePlans() {
        return planRepository.findByActiveTrueOrderByIdAsc().stream().map(this::toResponse).toList();
    }

    @Transactional(readOnly = true)
    public Plan getRequiredPlan(String slug) {
        return planRepository.findBySlug(slug.toUpperCase())
                .filter(Plan::isActive)
                .orElseThrow(() -> new ApiException("Plan not found: " + slug, HttpStatus.INTERNAL_SERVER_ERROR));
    }

    private PlanResponse toResponse(Plan plan) {
        PlanResponse response = new PlanResponse();
        response.setName(plan.getName());
        response.setSlug(plan.getSlug());
        response.setStorageLimitBytes(plan.getStorageLimitBytes());
        response.setMaxFileSizeBytes(plan.getMaxFileSizeBytes());
        response.setMaxTeams(plan.getMaxTeams());
        response.setMaxTeamMembers(plan.getMaxTeamMembers());
        response.setAiQueriesPerMonth(plan.getAiQueriesPerMonth());
        response.setRateLimitPerMinute(plan.getRateLimitPerMinute());
        return response;
    }
}
