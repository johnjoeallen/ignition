package net.dublinux.ignition.auth;

import java.net.URI;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.springframework.security.web.webauthn.api.AuthenticatorSelectionCriteria;
import org.springframework.security.web.webauthn.api.CredentialRecord;
import org.springframework.security.web.webauthn.api.PublicKeyCredentialCreationOptions;
import org.springframework.security.web.webauthn.api.PublicKeyCredentialRequestOptions;
import org.springframework.security.web.webauthn.api.PublicKeyCredentialRpEntity;
import org.springframework.security.web.webauthn.api.PublicKeyCredentialUserEntity;
import org.springframework.security.web.webauthn.api.ResidentKeyRequirement;
import org.springframework.security.web.webauthn.api.UserVerificationRequirement;
import org.springframework.security.web.webauthn.management.PublicKeyCredentialCreationOptionsRequest;
import org.springframework.security.web.webauthn.management.PublicKeyCredentialRequestOptionsRequest;
import org.springframework.security.web.webauthn.management.PublicKeyCredentialUserEntityRepository;
import org.springframework.security.web.webauthn.management.RelyingPartyAuthenticationRequest;
import org.springframework.security.web.webauthn.management.RelyingPartyRegistrationRequest;
import org.springframework.security.web.webauthn.management.UserCredentialRepository;
import org.springframework.security.web.webauthn.management.WebAuthnRelyingPartyOperations;
import org.springframework.security.web.webauthn.management.Webauthn4JRelyingPartyOperations;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;

/**
 * A passkey belongs to one site address. The console is reached at {@code IGN_PUBLIC_URL} or the bare base domain,
 * so the site is the origin the browser says it is on when that is one of those two, else the public URL — no
 * passkey settings for the operator.
 *
 * <p>It also refuses a passkey whose account is not ACTIVE: Spring Security's passkey sign-in loads the user for
 * its authorities only and never looks at {@code enabled} / {@code locked}.
 */
public class PasskeyRelyingParty implements WebAuthnRelyingPartyOperations {

    private final PublicKeyCredentialUserEntityRepository userEntities;
    private final UserCredentialRepository credentials;
    private final AppUserRepository users;
    private final String publicOrigin;
    private final String baseDomain;
    private final Map<String, WebAuthnRelyingPartyOperations> perOrigin = new ConcurrentHashMap<>();

    public PasskeyRelyingParty(PublicKeyCredentialUserEntityRepository userEntities, UserCredentialRepository credentials,
                               AppUserRepository users, String publicUrl, String baseDomain) {
        this.userEntities = userEntities;
        this.credentials = credentials;
        this.users = users;
        this.publicOrigin = originOf(publicUrl);
        this.baseDomain = baseDomain;
    }

    String originFor(String browserOrigin) {
        if (browserOrigin != null && browserOrigin.equalsIgnoreCase("https://" + baseDomain)) {
            return "https://" + baseDomain.toLowerCase(java.util.Locale.ROOT);
        }
        return publicOrigin;
    }

    static String originOf(String url) {
        URI u = URI.create(url.strip());
        return u.getScheme() + "://" + u.getHost() + (u.getPort() > 0 ? ":" + u.getPort() : "");
    }

    private WebAuthnRelyingPartyOperations current() {
        String browser = RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes s
                ? s.getRequest().getHeader("Origin") : null;
        return perOrigin.computeIfAbsent(originFor(browser), this::operationsFor);
    }

    private WebAuthnRelyingPartyOperations operationsFor(String origin) {
        var operations = new Webauthn4JRelyingPartyOperations(userEntities, credentials,
                PublicKeyCredentialRpEntity.builder().name("Ignition").id(URI.create(origin).getHost()).build(),
                Set.of(origin));
        // The library only prefers verification; "required" makes it refuse a response where the device did not
        // check the person (fingerprint, face or PIN), so holding a security key is not enough.
        operations.setCustomizeRequestOptions(o -> o.userVerification(UserVerificationRequirement.REQUIRED));
        operations.setCustomizeCreationOptions(o -> o.authenticatorSelection(AuthenticatorSelectionCriteria.builder()
                .residentKey(ResidentKeyRequirement.REQUIRED).userVerification(UserVerificationRequirement.REQUIRED)
                .build()));
        return operations;
    }

    @Override
    public PublicKeyCredentialCreationOptions createPublicKeyCredentialCreationOptions(PublicKeyCredentialCreationOptionsRequest r) {
        return current().createPublicKeyCredentialCreationOptions(r);
    }

    @Override
    public CredentialRecord registerCredential(RelyingPartyRegistrationRequest r) {
        return current().registerCredential(r);
    }

    @Override
    public PublicKeyCredentialRequestOptions createCredentialRequestOptions(PublicKeyCredentialRequestOptionsRequest r) {
        return current().createCredentialRequestOptions(r);
    }

    @Override
    public PublicKeyCredentialUserEntity authenticate(RelyingPartyAuthenticationRequest r) {
        PublicKeyCredentialUserEntity who = current().authenticate(r);
        boolean active = users.findByEmailIgnoreCase(who.getName())
                .map(u -> u.status() == AppUser.Status.ACTIVE).orElse(false);
        if (!active) {
            throw new IllegalStateException("account is not active");
        }
        return who;
    }
}
