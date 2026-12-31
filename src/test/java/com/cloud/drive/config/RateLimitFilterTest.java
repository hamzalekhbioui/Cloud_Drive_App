package com.cloud.drive.config;

import com.cloud.drive.service.EntitlementService;
import com.cloud.drive.service.EntitlementService.Entitlements;
import com.cloud.drive.service.admin.AdminBillingService.SubscriptionChanged;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.context.SecurityContextHolder;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

class RateLimitFilterTest {
    private static final String EMAIL = "owner@example.com";
    private static final Entitlements FREE = new Entitlements("FREE", 100, 10, 1, 3, 1, null);
    private final EntitlementService entitlements = mock(EntitlementService.class);
    private final RateLimitFilter filter = new RateLimitFilter(entitlements);

    @AfterEach
    void clearAuthentication() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void committedPlanChangeRefreshesOnlyTheAffectedUser() throws Exception {
        authenticate();
        when(entitlements.forUser(EMAIL))
                .thenReturn(new Entitlements("PRO", 500, 50, 5, 10, 5, null), FREE);
        assertThat(request()).isEqualTo(200);
        filter.onSubscriptionChanged(new SubscriptionChanged("other@example.com"));
        assertThat(request()).isEqualTo(200);
        verify(entitlements).forUser(EMAIL);
        filter.onSubscriptionChanged(new SubscriptionChanged(EMAIL));
        assertThat(request()).isEqualTo(200);
        assertThat(request()).isEqualTo(429);
        verify(entitlements, times(2)).forUser(EMAIL);
    }

    @Test
    void expiredBucketRefreshesBeforeTheNormalFiveMinuteInterval() throws Exception {
        authenticate();
        when(entitlements.forUser(EMAIL))
                .thenReturn(new Entitlements("PRO", 500, 50, 5, 10, 5, LocalDateTime.now()), FREE);
        assertThat(request()).isEqualTo(200);
        assertThat(request()).isEqualTo(200);
        assertThat(request()).isEqualTo(429);
        verify(entitlements, times(2)).forUser(EMAIL);
    }

    @Test
    void guestRequestsDoNotLookupSubscriptions() throws Exception {
        assertThat(request()).isEqualTo(200);
        verifyNoInteractions(entitlements);
    }

    private void authenticate() {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(EMAIL, null, List.of()));
    }

    private int request() throws Exception {
        var response = new MockHttpServletResponse();
        filter.doFilter(new MockHttpServletRequest(), response, new MockFilterChain());
        return response.getStatus();
    }
}
