package net.dublinux.ignition.auth;

import org.springframework.security.core.userdetails.User;
import org.springframework.security.core.userdetails.UserDetails;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.core.userdetails.UsernameNotFoundException;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/** Loads an {@link AppUser} by email for form login. Only ACTIVE users can sign in. */
@Service
public class IgnitionUserDetailsService implements UserDetailsService {

    private final AppUserRepository users;
    private final AuthorityService authorities;

    private final PasskeyService passkeys;
    /** Stands in for the password of a passkey account: a real hash of a value nobody knows. */
    private final String refused;

    public IgnitionUserDetailsService(AppUserRepository users, AuthorityService authorities,
                                      PasskeyService passkeys, PasswordEncoder encoder) {
        this.passkeys = passkeys;
        this.refused = encoder.encode(java.util.UUID.randomUUID().toString());
        this.users = users;
        this.authorities = authorities;
    }

    @Override
    public UserDetails loadUserByUsername(String email) throws UsernameNotFoundException {
        AppUser u = users.findByEmailIgnoreCase(email.strip())
                .orElseThrow(() -> new UsernameNotFoundException("no such account"));
        boolean enabled = u.status() == AppUser.Status.ACTIVE;
        return User.withUsername(u.email())
                // a passkey account fails exactly like a wrong password: same answer, same time
                .password(passkeys.passwordRefused(u) ? refused
                        : u.passwordHash() == null ? "{noop}\0" : u.passwordHash())
                .authorities(authorities.forUser(u))
                .disabled(!enabled)
                .accountLocked(u.status() == AppUser.Status.DISABLED)
                .build();
    }
}
