package net.dublinux.ignition.config;

import jakarta.servlet.http.HttpServletResponse;
import net.dublinux.ignition.auth.AppUserRepository;
import net.dublinux.ignition.auth.IgnitionUserDetailsService;
import net.dublinux.ignition.auth.PasskeyPrompt;
import net.dublinux.ignition.auth.PasskeyRelyingParty;
import net.dublinux.ignition.security.DeployTokenFilter;
import net.dublinux.ignition.security.ZoneAuthorizationManager;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.config.ObjectPostProcessor;
import org.springframework.security.web.webauthn.authentication.WebAuthnAuthenticationFilter;
import org.springframework.security.web.webauthn.management.JdbcPublicKeyCredentialUserEntityRepository;
import org.springframework.security.web.webauthn.management.JdbcUserCredentialRepository;
import org.springframework.security.web.webauthn.management.PublicKeyCredentialUserEntityRepository;
import org.springframework.security.web.webauthn.management.UserCredentialRepository;
import org.springframework.security.web.webauthn.management.WebAuthnRelyingPartyOperations;
import org.springframework.security.authentication.dao.DaoAuthenticationProvider;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.annotation.web.configurers.AbstractHttpConfigurer;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.authentication.UsernamePasswordAuthenticationFilter;

@Configuration
public class SecurityConfig {

    private static final Logger log = LoggerFactory.getLogger(SecurityConfig.class);

    private static void json(HttpServletResponse res, int status, String body) throws java.io.IOException {
        res.setStatus(status);
        res.setContentType("application/json");
        res.getWriter().write(body);
    }

    @Bean
    PublicKeyCredentialUserEntityRepository passkeyUsers(JdbcTemplate jdbc) {
        return new JdbcPublicKeyCredentialUserEntityRepository(jdbc);
    }

    @Bean
    UserCredentialRepository passkeyCredentials(JdbcTemplate jdbc) {
        return new JdbcUserCredentialRepository(jdbc);
    }

    @Bean
    WebAuthnRelyingPartyOperations webAuthnRelyingParty(PublicKeyCredentialUserEntityRepository passkeyUsers,
                                                        UserCredentialRepository passkeyCredentials,
                                                        AppUserRepository users, IgnitionProperties props) {
        return new PasskeyRelyingParty(passkeyUsers, passkeyCredentials, users,
                props.getPublicUrl(), props.getBaseDomain());
    }

    @Bean
    DaoAuthenticationProvider authenticationProvider(IgnitionUserDetailsService uds, PasswordEncoder enc) {
        DaoAuthenticationProvider p = new DaoAuthenticationProvider(uds);
        p.setPasswordEncoder(enc);
        return p;
    }

    /**
     * {@code /mcp} is for API keys only, checked by {@code McpController}: no session, no console sign-in, and so
     * no CSRF to defend against. Everything else falls to the chain below.
     */
    @Bean
    @org.springframework.core.annotation.Order(1)
    SecurityFilterChain mcpFilterChain(HttpSecurity http) throws Exception {
        http.securityMatcher("/mcp")
                .authorizeHttpRequests(auth -> auth.anyRequest().permitAll())
                .csrf(AbstractHttpConfigurer::disable)
                .requestCache(AbstractHttpConfigurer::disable)
                .sessionManagement(s -> s.sessionCreationPolicy(
                        org.springframework.security.config.http.SessionCreationPolicy.STATELESS));
        return http.build();
    }

    @Bean
    SecurityFilterChain filterChain(HttpSecurity http, DeployTokenFilter deployFilter,
                                    ZoneAuthorizationManager zoneAuthz,
                                    net.dublinux.ignition.auth.LoginAudit audit) throws Exception {
        http
                .authorizeHttpRequests(auth -> auth
                        .requestMatchers("/actuator/health/**", "/error",
                                "/login", "/logout", "/setup", "/setup/**",
                                "/signup", "/activate", "/forgot", "/reset", "/api/activation/resend",
                                "/login/link", "/webauthn/authenticate/options", "/login/webauthn",
                                "/api/version", "/css/**", "/js/**", "/vendor/**", "/img/**", "/favicon.ico").permitAll()
                        .requestMatchers(HttpMethod.POST, "/deploy", "/undeploy").hasRole("DEPLOY")
                        // The landing page every login redirects to — has to be reachable by
                        // anyone signed in (not just platform admins), or a member with no
                        // platform-admin flag would authenticate fine and then immediately hit
                        // this filter chain's catch-all as a 403, which looks exactly like a
                        // failed login. PlatformConsoleController itself branches the content by
                        // role (admin Teams list vs. "your teams" for everyone else).
                        .requestMatchers("/").authenticated()
                        // Your own passkeys. Registration is POST only on purpose: Spring Security's
                        // DELETE /webauthn/register/{id} does not check whose passkey it is, so it stays
                        // under the catch-all and removal goes through /account/passkeys/remove.
                        .requestMatchers("/account", "/account/**").authenticated()
                        .requestMatchers(HttpMethod.POST, "/webauthn/register/options", "/webauthn/register").authenticated()
                        .requestMatchers(HttpMethod.DELETE, "/webauthn/**").denyAll()
                        // The team console + its actions — any member reaches their own team
                        // (checked against the {slug} path variable, see
                        // ZoneAuthorizationManager); a platform admin reaches everything else.
                        // Zone-*management* actions (status/destroy/move) stay under /teams/{slug}/...
                        // too but keep distinct final segments, so they fall through to the
                        // PLATFORM_ADMIN catch-all below untouched.
                        .requestMatchers("/teams/{slug}").access(zoneAuthz)
                        .requestMatchers("/teams/{slug}/members/**", "/teams/{slug}/apps/**",
                                "/teams/{slug}/repos/**", "/teams/{slug}/runner/**", "/teams/{slug}/mirror/**").access(zoneAuthz)
                        .requestMatchers("/roster/**", "/sweep").hasAuthority("PLATFORM_ADMIN")
                        .anyRequest().hasAuthority("PLATFORM_ADMIN"))
                .formLogin(form -> form
                        .loginPage("/login")
                        .loginProcessingUrl("/login")
                        .usernameParameter("email")
                        .passwordParameter("password")
                        .successHandler((req, res, authentication) -> {
                            audit.success("password", authentication.getName(), req);
                            PasskeyPrompt.arm(req); // a password sign-in: offer a passkey if there is none
                            res.sendRedirect(req.getContextPath() + "/");
                        })
                        .failureHandler((req, res, failure) -> {
                            audit.failure("password", req.getParameter("email"), failure.getMessage(), req);
                            res.sendRedirect(req.getContextPath() + "/login?error");
                        }))
                .webAuthn(w -> w
                        .disableDefaultRegistrationPage(true)
                        .withObjectPostProcessor(new ObjectPostProcessor<WebAuthnAuthenticationFilter>() {
                            @Override
                            public <O extends WebAuthnAuthenticationFilter> O postProcess(O filter) {
                                // The page signs in with fetch, so answer in JSON rather than redirect.
                                filter.setAuthenticationSuccessHandler((req, res, authentication) -> {
                                    log.info("passkey sign-in {}", authentication.getName());
                                    audit.success("passkey", authentication.getName(), req);
                                    json(res, 200, "{\"authenticated\":true,\"redirectUrl\":\""
                                            + req.getContextPath() + "/\"}");
                                });
                                filter.setAuthenticationFailureHandler((req, res, failure) -> {
                                    log.warn("passkey sign-in refused: {}", failure.getMessage());
                                    audit.failure("passkey", null, failure.getMessage(), req);
                                    json(res, 401, "{\"authenticated\":false}");
                                });
                                return filter;
                            }
                        }))
                .logout(out -> out.logoutUrl("/logout").logoutSuccessUrl("/login?out"))
                .csrf(csrf -> csrf.ignoringRequestMatchers("/deploy", "/undeploy", "/api/activation/resend"))
                // A POST after the session expired fails the CSRF check (the token lived in the
                // session) and arrives as 403 — to a signed-out visitor that should be "sign in
                // again", not an error page. A signed-in user who is genuinely refused still gets 403.
                .exceptionHandling(ex -> ex.accessDeniedHandler((req, res, denied) -> {
                    var auth = org.springframework.security.core.context.SecurityContextHolder.getContext().getAuthentication();
                    boolean signedIn = auth != null && auth.isAuthenticated()
                            && !(auth instanceof org.springframework.security.authentication.AnonymousAuthenticationToken);
                    if (signedIn) {
                        res.sendError(jakarta.servlet.http.HttpServletResponse.SC_FORBIDDEN);
                    } else {
                        res.sendRedirect(req.getContextPath() + "/login");
                    }
                }))
                .httpBasic(AbstractHttpConfigurer::disable)
                .addFilterBefore(deployFilter, UsernamePasswordAuthenticationFilter.class);
        return http.build();
    }
}
