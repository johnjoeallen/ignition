package net.dublinux.ignition.auth;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.List;

import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.web.webauthn.api.Bytes;
import org.springframework.security.web.webauthn.api.ImmutablePublicKeyCredentialUserEntity;
import org.springframework.security.web.webauthn.api.ResidentKeyRequirement;
import org.springframework.security.web.webauthn.api.UserVerificationRequirement;
import org.springframework.security.web.webauthn.management.ImmutablePublicKeyCredentialRequestOptionsRequest;
import org.springframework.security.web.webauthn.management.ImmutablePublicKeyCredentialCreationOptionsRequest;
import org.springframework.security.web.webauthn.management.PublicKeyCredentialUserEntityRepository;
import org.springframework.security.web.webauthn.management.UserCredentialRepository;

class PasskeyRelyingPartyTest {

    private final PublicKeyCredentialUserEntityRepository userEntities = mock(PublicKeyCredentialUserEntityRepository.class);
    private final PasskeyRelyingParty party = new PasskeyRelyingParty(userEntities, mock(UserCredentialRepository.class),
            mock(AppUserRepository.class), "https://ignition.example", "ignition.example");
    private final UsernamePasswordAuthenticationToken who =
            UsernamePasswordAuthenticationToken.authenticated("a@example.com", null, List.of());

    @Test
    void registeringAPasskeyRequiresTheDeviceToCheckThePerson() {
        when(userEntities.findByUsername("a@example.com")).thenReturn(ImmutablePublicKeyCredentialUserEntity.builder()
                .id(Bytes.random()).name("a@example.com").displayName("a@example.com").build());
        var selection = party.createPublicKeyCredentialCreationOptions(
                new ImmutablePublicKeyCredentialCreationOptionsRequest(who)).getAuthenticatorSelection();
        assertThat(selection.getUserVerification()).isEqualTo(UserVerificationRequirement.REQUIRED);
        assertThat(selection.getResidentKey()).isEqualTo(ResidentKeyRequirement.REQUIRED);
    }

    @Test
    void signingInRequiresTheDeviceToCheckThePerson() {
        var options = party.createCredentialRequestOptions(new ImmutablePublicKeyCredentialRequestOptionsRequest(null));
        assertThat(options.getUserVerification()).isEqualTo(UserVerificationRequirement.REQUIRED);
    }
}
