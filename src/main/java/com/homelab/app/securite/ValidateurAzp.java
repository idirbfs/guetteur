package com.homelab.app.securite;

import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jwt.Jwt;

/** Refuse les jetons émis pour un autre client que l'interface (claim {@code azp}). */
public class ValidateurAzp implements OAuth2TokenValidator<Jwt> {

    private final String clientId;

    public ValidateurAzp(String clientId) {
        this.clientId = clientId;
    }

    @Override
    public OAuth2TokenValidatorResult validate(Jwt jwt) {
        String azp = jwt.getClaimAsString("azp");
        if (clientId != null && clientId.equals(azp)) {
            return OAuth2TokenValidatorResult.success();
        }
        return OAuth2TokenValidatorResult.failure(new OAuth2Error("invalid_token",
                "Jeton émis pour un autre client que " + clientId, null));
    }
}
