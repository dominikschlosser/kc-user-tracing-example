package com.example.keycloak.tracing;

import org.keycloak.authentication.Authenticator;
import org.keycloak.authentication.authenticators.browser.UsernamePasswordFormFactory;
import org.keycloak.models.KeycloakSession;

/**
 * Factory for the traced username/password form. Extends the built-in factory so all
 * configuration / requirement behaviour is inherited; only the provider id and the
 * created instance change. Swap the flow's "Username Password Form" execution for this
 * one ("Username Password Form (traced)") to get per-step spans.
 */
public class TracingUsernamePasswordFormFactory extends UsernamePasswordFormFactory {

    public static final String PROVIDER_ID = "tracing-username-password";

    @Override
    public String getId() {
        return PROVIDER_ID;
    }

    @Override
    public Authenticator create(KeycloakSession session) {
        return new TracingUsernamePasswordForm();
    }

    @Override
    public String getDisplayType() {
        return "Username Password Form (traced)";
    }

    @Override
    public String getHelpText() {
        return "Username/password form that emits a per-step OpenTelemetry span "
                + "(think-time) parented to the login flow trace.";
    }
}
