package com.example.sentinal_backend.core.security;

import com.example.sentinal_backend.auth.model.AppUserDetails;
import com.example.sentinal_backend.auth.service.JwtService;
import com.example.sentinal_backend.user.model.AppUser;
import com.example.sentinal_backend.user.model.UserRole;
import io.jsonwebtoken.MalformedJwtException;
import jakarta.servlet.FilterChain;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class JwtAuthenticationFilterTest {

    @Mock
    private JwtService jwtService;

    @Mock
    private UserDetailsService userDetailsService;

    @Mock
    private FilterChain filterChain;

    private JwtAuthenticationFilter filter;

    @BeforeEach
    void setUp() {
        SecurityContextHolder.clearContext();
        filter = new JwtAuthenticationFilter(jwtService, userDetailsService);
    }

    @AfterEach
    void tearDown() {
        SecurityContextHolder.clearContext();
    }

    @Test
    void shouldAuthenticateEnabledUserWithValidToken() throws Exception {
        AppUser user = buildUser("analyst", true);
        AppUserDetails userDetails = new AppUserDetails(user);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer valid-jwt");
        MockHttpServletResponse response = new MockHttpServletResponse();

        when(jwtService.extractUsername("valid-jwt")).thenReturn("analyst");
        when(userDetailsService.loadUserByUsername("analyst")).thenReturn(userDetails);
        when(jwtService.isTokenValid("valid-jwt", userDetails)).thenReturn(true);

        filter.doFilterInternal(request, response, filterChain);

        assertNotNull(SecurityContextHolder.getContext().getAuthentication());
        assertEquals("analyst", SecurityContextHolder.getContext().getAuthentication().getName());
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void shouldRejectDisabledUserEvenWithValidJwt() throws Exception {
        AppUser disabledUser = buildUser("compromised", false);
        AppUserDetails userDetails = new AppUserDetails(disabledUser);

        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer valid-jwt");
        MockHttpServletResponse response = new MockHttpServletResponse();

        when(jwtService.extractUsername("valid-jwt")).thenReturn("compromised");
        when(userDetailsService.loadUserByUsername("compromised")).thenReturn(userDetails);

        filter.doFilterInternal(request, response, filterChain);

        assertNull(SecurityContextHolder.getContext().getAuthentication(),
                "Disabled user must never be authenticated into SecurityContext");
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void shouldSwallowUsernameNotFoundAndContinueUnauthenticatedForDeletedUser() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer deleted-user-jwt");
        MockHttpServletResponse response = new MockHttpServletResponse();

        when(jwtService.extractUsername("deleted-user-jwt")).thenReturn("ghost");
        when(userDetailsService.loadUserByUsername("ghost"))
                .thenThrow(new UsernameNotFoundException("User not found: ghost"));

        filter.doFilterInternal(request, response, filterChain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verify(filterChain).doFilter(request, response);
    }

    @Test
    void shouldPassThroughWhenJwtIsMalformed() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        request.addHeader("Authorization", "Bearer not-a-jwt");
        MockHttpServletResponse response = new MockHttpServletResponse();

        when(jwtService.extractUsername("not-a-jwt")).thenThrow(new MalformedJwtException("bad jwt"));

        filter.doFilterInternal(request, response, filterChain);

        assertNull(SecurityContextHolder.getContext().getAuthentication());
        verifyNoInteractions(userDetailsService);
        verify(filterChain).doFilter(request, response);
    }

    private static AppUser buildUser(String username, boolean enabled) {
        AppUser user = new AppUser();
        user.setUsername(username);
        user.setPasswordHash("hashed");
        user.setRole(UserRole.ANALYST);
        user.setEnabled(enabled);
        return user;
    }
}
