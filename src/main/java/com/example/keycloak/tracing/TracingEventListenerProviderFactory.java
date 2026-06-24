package com.example.keycloak.tracing;

import org.keycloak.Config;
import org.keycloak.events.EventListenerProvider;
import org.keycloak.events.EventListenerProviderFactory;
import org.keycloak.models.KeycloakSession;
import org.keycloak.models.KeycloakSessionFactory;

public class TracingEventListenerProviderFactory implements EventListenerProviderFactory {

    public static final String PROVIDER_ID = "tracing-events";

    @Override
    public EventListenerProvider create(KeycloakSession session) {
        return new TracingEventListenerProvider(session);
    }

    @Override
    public String getId() {
        return PROVIDER_ID;
    }

    @Override
    public void init(Config.Scope config) {
        // no-op
    }

    @Override
    public void postInit(KeycloakSessionFactory factory) {
        // no-op
    }

    @Override
    public void close() {
        // no-op
    }
}
