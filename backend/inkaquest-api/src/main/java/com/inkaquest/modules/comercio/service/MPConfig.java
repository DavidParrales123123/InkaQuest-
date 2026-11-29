package com.inkaquest.modules.comercio.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Credenciales de Mercado Pago. Los secretos solo existen en el backend. */
@Component
public class MPConfig {

    @Value("${mp.access-token:}")
    private String accessToken;

    @Value("${mp.public-key:}")
    private String publicKey;

    @Value("${mp.api-base:https://api.mercadopago.com}")
    private String apiBase;

    @Value("${mp.webhook-url:https://inkaquest-production.up.railway.app/api/v1/webhooks/mercadopago}")
    private String webhookUrl;

    @Value("${mp.front-url:https://athletic-quietude-production.up.railway.app}")
    private String frontUrl;

    public String getAccessToken() {
        return accessToken == null ? "" : accessToken.trim();
    }

    public String getPublicKey() {
        return publicKey == null ? "" : publicKey.trim();
    }

    public String getApiBase() {
        return apiBase == null || apiBase.isBlank()
                ? "https://api.mercadopago.com" : apiBase.replaceAll("/+$", "");
    }

    public String getWebhookUrl() {
        return webhookUrl == null || webhookUrl.isBlank()
                ? "https://inkaquest-production.up.railway.app/api/v1/webhooks/mercadopago" : webhookUrl.trim();
    }

    public String getFrontUrl() {
        return frontUrl == null || frontUrl.isBlank()
                ? "https://athletic-quietude-production.up.railway.app" : frontUrl.replaceAll("/+$", "");
    }

    public boolean configurado() {
        return !getAccessToken().isEmpty();
    }
}
