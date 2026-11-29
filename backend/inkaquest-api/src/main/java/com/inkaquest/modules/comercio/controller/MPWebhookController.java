package com.inkaquest.modules.comercio.controller;

import com.inkaquest.modules.comercio.service.MercadoPagoService;
import com.inkaquest.shared.response.ApiResponse;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Webhook público de Mercado Pago: se verifica contra su API autenticada. */
@RestController
@RequestMapping("/api/v1/webhooks/mercadopago")
public class MPWebhookController {

    private final MercadoPagoService mercadoPago;

    public MPWebhookController(MercadoPagoService mercadoPago) {
        this.mercadoPago = mercadoPago;
    }

    @PostMapping(consumes = {MediaType.APPLICATION_JSON_VALUE, MediaType.TEXT_PLAIN_VALUE, MediaType.ALL_VALUE})
    public ResponseEntity<ApiResponse<Map<String, String>>> webhook(@RequestBody byte[] rawBody) {
        mercadoPago.procesarWebhook(new String(rawBody, StandardCharsets.UTF_8));
        return ResponseEntity.ok(ApiResponse.ok(Map.of("estado", "recibido"), "Notificación procesada."));
    }
}
