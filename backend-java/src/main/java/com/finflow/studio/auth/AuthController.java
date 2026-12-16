package com.finflow.studio.auth;

import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseCookie;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/auth")
public class AuthController {
    public static final String COOKIE_NAME = "FINFLOW_SESSION";
    private final FixedAccountService accounts;
    private final SessionTokenService tokens;
    private final boolean secureCookie;
    private final LoginThrottle throttle;

    public AuthController(FixedAccountService accounts, SessionTokenService tokens, LoginThrottle throttle,
                          @Value("${finflow.auth.secure-cookie:false}") boolean secureCookie) {
        this.throttle = throttle;
        this.accounts = accounts;
        this.tokens = tokens;
        this.secureCookie = secureCookie;
    }

    @PostMapping("/login")
    UserResponse login(@Valid @RequestBody LoginRequest request, HttpServletResponse response, jakarta.servlet.http.HttpServletRequest http) {
        var username = request.username().trim();
        var attempt = throttle.check(http.getRemoteAddr(),username);
        if (!accounts.authenticate(username, request.password())) {
            throw new SecurityException("账号或密码不正确");
        }
        attempt.success();
        response.addHeader(HttpHeaders.SET_COOKIE, cookie(tokens.issue(username), -1).toString());
        return new UserResponse(username, accounts.admin(username));
    }

    @GetMapping("/me")
    UserResponse me() {
        return new UserResponse(ActorContext.current(), accounts.admin(ActorContext.current()),
                accounts.enterprise(ActorContext.current()));
    }

    @PostMapping("/logout")
    void logout(HttpServletResponse response) {
        response.addHeader(HttpHeaders.SET_COOKIE, cookie("", 0).toString());
    }

    record AcceptRequest(String token, String password) { }
    record PasswordRequest(String currentPassword, String password) { }
    record InviteRequest(String username, boolean reset) { }
    record EnableRequest(String username, boolean enabled) { }
    @PostMapping("/accept-invite")
    UserResponse accept(@RequestBody AcceptRequest request, HttpServletResponse response, jakarta.servlet.http.HttpServletRequest http) {
        var attempt = throttle.check(http.getRemoteAddr(),"invite");
        var username=accounts.accept(request.token(),request.password());
        attempt.success();
        response.addHeader(HttpHeaders.SET_COOKIE,cookie(tokens.issue(username),-1).toString());
        return new UserResponse(username,accounts.admin(username));
    }
    @PostMapping("/password")
    void password(@RequestBody PasswordRequest request, HttpServletResponse response) {
        accounts.changePassword(request.currentPassword(),request.password());
        response.addHeader(HttpHeaders.SET_COOKIE,cookie(tokens.issue(ActorContext.current()),-1).toString());
    }
    @GetMapping("/accounts")
    java.util.List<FixedAccountService.Account> accounts() { return accounts.list(); }
    @PostMapping("/invitations")
    FixedAccountService.Invitation invite(@RequestBody InviteRequest request) { return accounts.invite(request.username(),request.reset()); }
    @PostMapping("/accounts/status")
    void enable(@RequestBody EnableRequest request) { accounts.setEnabled(request.username(),request.enabled()); }

    private ResponseCookie cookie(String value, long maxAge) {
        var builder = ResponseCookie.from(COOKIE_NAME, value).httpOnly(true).secure(secureCookie)
                .sameSite("Lax").path("/");
        if (maxAge >= 0) builder.maxAge(maxAge);
        return builder.build();
    }

    record LoginRequest(@NotBlank String username, @NotBlank String password) { }
    public record UserResponse(String username, boolean admin,
            @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
            boolean enterprise) {
        UserResponse(String username, boolean admin) { this(username,admin,false); }
    }
}
