package com.dentalplatform.erp.financebilling.application.supervisor.lifecycle;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.access.AccessDeniedException;
import org.springframework.security.core.authority.AuthorityUtils;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationToken;

import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

class SupervisorScheduleIssuerProbeTest {
    private static final String PROD = "https://prod.invalid/realms/erp", LOCAL = "http://local.invalid/realms/dev";
    private final UUID id = UUID.randomUUID();
    private final SupervisorScheduleStore store = mock(SupervisorScheduleStore.class);

    @AfterEach void clear() { SecurityContextHolder.clearContext(); }

    @Test
    void issuerIsSelectedByTheActiveChainAndBlankConfigurationFailsClosed() {
        when(store.lockActiveAdmin("s")).thenReturn(Optional.of(id));
        var prod = new MockEnvironment().withProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri", PROD)
                .withProperty("erp.security.local-dev-user.jwt-issuer-uri", LOCAL);
        assertThat(bind(new SupervisorScheduleAuthorization(store, prod), PROD).userId()).isEqualTo(id);
        assertThatThrownBy(() -> bind(new SupervisorScheduleAuthorization(store, prod), LOCAL))
                .isInstanceOf(AccessDeniedException.class);
        var local = new MockEnvironment().withProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri", PROD)
                .withProperty("erp.security.local-dev-user.enabled", "true")
                .withProperty("erp.security.local-dev-user.jwt-issuer-uri", LOCAL);
        local.setActiveProfiles("local");
        assertThat(bind(new SupervisorScheduleAuthorization(store, local), LOCAL).userId()).isEqualTo(id);
        assertThatThrownBy(() -> bind(new SupervisorScheduleAuthorization(store, local), PROD))
                .isInstanceOf(AccessDeniedException.class);
        var blank = new MockEnvironment();
        assertThatThrownBy(() -> bind(new SupervisorScheduleAuthorization(store, blank), ""))
                .isInstanceOf(AccessDeniedException.class);
        var blankLocal = new MockEnvironment().withProperty("erp.security.local-dev-user.enabled", "true");
        blankLocal.setActiveProfiles("local");
        assertThatThrownBy(() -> bind(new SupervisorScheduleAuthorization(store, blankLocal), PROD))
                .isInstanceOf(AccessDeniedException.class);
    }

    @Test
    void headerOrDevAnonymousAuthenticationCannotCreateOwnerBinding() {
        var auth = new org.springframework.security.authentication.UsernamePasswordAuthenticationToken("admin", null,
                AuthorityUtils.createAuthorityList("ROLE_ADMIN"));
        SecurityContextHolder.getContext().setAuthentication(auth);
        var env = new MockEnvironment().withProperty("spring.security.oauth2.resourceserver.jwt.issuer-uri", PROD);
        assertThatThrownBy(() -> new SupervisorScheduleAuthorization(store, env).currentAdmin())
                .isInstanceOf(AccessDeniedException.class);
        verifyNoInteractions(store);
    }

    private static SupervisorSchedule.OwnerBinding bind(SupervisorScheduleAuthorization a, String issuer) {
        var b = Jwt.withTokenValue("t").header("alg", "RS256").subject("s");
        if (!issuer.isEmpty()) b.issuer(issuer);
        SecurityContextHolder.getContext().setAuthentication(new JwtAuthenticationToken(b.build(),
                AuthorityUtils.createAuthorityList("ROLE_ADMIN")));
        return a.currentAdmin();
    }
}
