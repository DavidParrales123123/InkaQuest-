package com.inkaquest.modules.comercio.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.io.InputStream;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Cliente HTTP de Mercado Pago (Checkout Pro).
 * Solo envía importe, moneda, correo y el número de pedido como referencia
 * externa. Ningún dato de tarjeta pasa por InkaQuest.
 */
@Service
public class MercadoPagoClient {

    private static final Duration TIMEOUT = Duration.ofSeconds(20);

    private final MPConfig config;
    private final ObjectMapper mapper = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(TIMEOUT).build();

    public MercadoPagoClient(MPConfig config) {
        this.config = config;
    }

    /** Crea una preferencia y devuelve la URL segura de pago (sandbox en prueba). */
    public String crearPreferencia(String titulo, BigDecimal total, String moneda,
                                   String email, String numeroPedido) {
        if (!config.configurado()) {
            throw new IllegalStateException("Mercado Pago no está configurado en el servidor.");
        }
        String front = config.getFrontUrl();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("items", List.of(Map.of(
                "title", titulo,
                "quantity", 1,
                "currency_id", moneda,
                "unit_price", total)));
        body.put("payer", Map.of("email", email));
        body.put("external_reference", numeroPedido);
        body.put("notification_url", config.getWebhookUrl());
        body.put("back_urls", Map.of(
                "success", front + "/pagos?mp=approved",
                "pending", front + "/pagos?mp=pending",
                "failure", front + "/pagos?mp=failure"));
        body.put("auto_return", "approved");

        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(config.getApiBase() + "/checkout/preferences"))
                    .timeout(TIMEOUT)
                    .header("Authorization", "Bearer " + config.getAccessToken())
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body)))
                    .build();
            HttpResponse<InputStream> response = http.send(request, HttpResponse.BodyHandlers.ofInputStream());
            byte[] raw = response.body().readAllBytes();
            JsonNode json = mapper.readTree(raw);
            if (response.statusCode() / 100 != 2) {
                String detalle = json.path("message").asText(json.path("error").asText(""));
                throw new MPException("Mercado Pago rechazó la preferencia (HTTP "
                        + response.statusCode() + "): " + detalle);
            }
            // init_point ya apunta al entorno correcto según las credenciales
            // (TEST -> sandbox, APP_USR -> producción). sandbox_init_point es
            // solo un alias de prueba y enviaría a un alumno al sandbox aunque
            // el comercio esté en producción.
            String url = json.path("init_point").asText(null);
            if (url == null || url.isBlank()) {
                url = json.path("sandbox_init_point").asText(null);
            }
            if (url == null || url.isBlank()) {
                throw new MPException("Mercado Pago no devolvió una URL de pago.");
            }
            return url;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MPException("Interrumpido al contactar con Mercado Pago.");
        } catch (java.io.IOException e) {
            throw new MPException("No se pudo contactar con Mercado Pago: " + e.getMessage());
        }
    }

    /** Consulta un pago directamente en la API autenticada de Mercado Pago. */
    public JsonNode consultarPago(String pagoId) {
        if (pagoId == null || !pagoId.matches("^[0-9]{5,20}$")) {
            throw new MPException("Identificador de pago inválido.");
        }
        try {
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(config.getApiBase() + "/v1/payments/" + pagoId))
                    .timeout(TIMEOUT)
                    .header("Authorization", "Bearer " + config.getAccessToken())
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            HttpResponse<String> response = http.send(request, HttpResponse.BodyHandlers.ofString());
            JsonNode json = mapper.readTree(response.body());
            if (response.statusCode() / 100 != 2) {
                throw new MPException("No se pudo verificar el pago en Mercado Pago (HTTP "
                        + response.statusCode() + ").");
            }
            return json;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new MPException("Se interrumpió la verificación del pago.");
        } catch (java.io.IOException e) {
            throw new MPException("No se pudo verificar el pago en Mercado Pago.");
        }
    }

    public static class MPException extends RuntimeException {
        public MPException(String message) { super(message); }
    }
}
