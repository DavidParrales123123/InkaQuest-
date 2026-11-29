package com.inkaquest.modules.comercio.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.inkaquest.modules.academico.entity.Curso;
import com.inkaquest.modules.comercio.entity.*;
import com.inkaquest.modules.comercio.repository.*;
import com.inkaquest.modules.identidad.entity.Perfil;
import com.inkaquest.modules.matriculas.entity.Matricula;
import com.inkaquest.modules.matriculas.repository.MatriculaRepository;
import com.inkaquest.shared.enums.*;
import com.inkaquest.shared.exception.BadRequestException;
import com.inkaquest.shared.exception.ResourceNotFoundException;
import com.inkaquest.shared.exception.ServiceUnavailableException;
import com.inkaquest.shared.security.RlsExecutor;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

/**
 * Checkout Pro de Mercado Pago. El webhook es la única fuente de verdad para
 * activar la matrícula; el pago se vuelve a consultar en la API de MP antes
 * de confirmar, igual que con Culqi.
 */
@Service
public class MercadoPagoService {

    private static final Logger log = LoggerFactory.getLogger(MercadoPagoService.class);

    private final MercadoPagoClient client;
    private final MPConfig config;
    private final WebhookPagoRepository webhookPagoRepository;
    private final PedidoRepository pedidoRepository;
    private final DetallePedidoRepository detallePedidoRepository;
    private final TransaccionRepository transaccionRepository;
    private final CuponRepository cuponRepository;
    private final MatriculaRepository matriculaRepository;
    private final RlsExecutor rls;
    private final ObjectMapper mapper = new ObjectMapper();

    public MercadoPagoService(MercadoPagoClient client, MPConfig config,
                              WebhookPagoRepository webhookPagoRepository,
                              PedidoRepository pedidoRepository,
                              DetallePedidoRepository detallePedidoRepository,
                              TransaccionRepository transaccionRepository,
                              CuponRepository cuponRepository,
                              MatriculaRepository matriculaRepository,
                              RlsExecutor rls) {
        this.client = client;
        this.config = config;
        this.webhookPagoRepository = webhookPagoRepository;
        this.pedidoRepository = pedidoRepository;
        this.detallePedidoRepository = detallePedidoRepository;
        this.transaccionRepository = transaccionRepository;
        this.cuponRepository = cuponRepository;
        this.matriculaRepository = matriculaRepository;
        this.rls = rls;
    }

    /** Crea la preferencia de pago para un pedido pendiente del estudiante. */
    @Transactional
    public String crearPreferencia(UUID actorId, String numero) {
        if (!config.configurado()) {
            throw new ServiceUnavailableException("Mercado Pago no está configurado en el servidor.");
        }
        return rls.executeAs(actorId, () -> {
            Pedido pedido = pedidoRepository.findByNumero(numero)
                    .orElseThrow(() -> new ResourceNotFoundException("Pedido no encontrado."));
            if (pedido.getUsuarioId() == null || !pedido.getUsuarioId().getId().equals(actorId)) {
                throw new ResourceNotFoundException("Pedido no encontrado.");
            }
            if (pedido.getEstado() != EstadoPedido.pendiente) {
                throw new BadRequestException("Este pedido ya no está pendiente de pago.");
            }
            Transaccion transaccion = transaccionRepository.findDePedido(pedido.getId()).stream()
                    .filter(t -> t.getEstado() == EstadoPago.iniciado)
                    .findFirst()
                    .orElseThrow(() -> new BadRequestException("No hay una transacción pendiente para este pedido."));

            String titulo = detallePedidoRepository.findDePedido(pedido.getId()).stream()
                    .findFirst()
                    .map(d -> d.getCursoId() == null ? "Curso InkaQuest" : d.getCursoId().getTitulo())
                    .orElse("Curso InkaQuest");

            String url = client.crearPreferencia(titulo, pedido.getTotal(), pedido.getMoneda(),
                    pedido.getUsuarioId().getEmail(), pedido.getNumero());
            transaccion.setReferencia("MP-" + pedido.getNumero());
            transaccion.setDatos(Map.of("proveedor", "mercadopago", "numero_pedido", pedido.getNumero()));
            transaccionRepository.save(transaccion);
            return url;
        });
    }

    /** Procesa la notificación de Mercado Pago de forma idempotente. */
    @Transactional
    public void procesarWebhook(String rawBody) {
        JsonNode payload;
        try {
            payload = mapper.readTree(rawBody);
        } catch (Exception e) {
            throw new BadRequestException("El webhook no contiene JSON válido.");
        }
        String tipo = payload.path("type").asText(payload.path("action").asText(""));
        if (tipo == null || !tipo.toLowerCase().contains("payment")) {
            return; // evento que no confirma un pago
        }
        String pagoId = payload.path("data").path("id").asText(null);
        if (pagoId == null || pagoId.isBlank()) {
            throw new BadRequestException("El webhook no contiene el identificador del pago.");
        }
        final String eventoId = "mp_" + pagoId;
        Optional<WebhookPago> previo = rls.executeAsSystem(() -> webhookPagoRepository.findByEventoId(eventoId));
        if (previo.isPresent() && Boolean.TRUE.equals(previo.get().getProcesado())) {
            return;
        }

        JsonNode pago;
        try {
            pago = client.consultarPago(pagoId);
        } catch (RuntimeException e) {
            throw new ServiceUnavailableException("No se pudo verificar el pago con Mercado Pago.");
        }
        String estado = pago.path("status").asText("");
        if (!"approved".equals(estado)) {
            guardarEvento(eventoId, tipo, rawBody, true, "Pago no aprobado: " + estado);
            return;
        }
        String numeroPedido = pago.path("external_reference").asText(null);
        if (numeroPedido == null || numeroPedido.isBlank()) {
            throw new BadRequestException("El pago no contiene el número de pedido.");
        }

        rls.executeAsSystem(() -> {
            Pedido pedido = pedidoRepository.findByNumero(numeroPedido)
                    .orElseThrow(() -> new ResourceNotFoundException("Pedido no encontrado."));
            BigDecimal esperado = pedido.getTotal().setScale(2, java.math.RoundingMode.HALF_UP);
            BigDecimal recibido = pago.path("transaction_amount").decimalValue();
            if (recibido == null || recibido.setScale(2, java.math.RoundingMode.HALF_UP).compareTo(esperado) != 0
                    || !pedido.getMoneda().equalsIgnoreCase(pago.path("currency_id").asText(""))) {
                throw new BadRequestException("El importe o la moneda del pago no coincide con el pedido.");
            }

            WebhookPago webhook = webhookPagoRepository.findByEventoId(eventoId).orElseGet(() -> {
                WebhookPago nuevo = new WebhookPago();
                nuevo.setEventoId(eventoId);
                nuevo.setTipoEvento(tipo);
                nuevo.setProveedor("mercadopago");
                try { nuevo.setPayload(mapper.readValue(rawBody, Map.class)); }
                catch (Exception e) { nuevo.setPayload(Map.of("payload", "no-disponible")); }
                nuevo.setRecibidoEn(Instant.now());
                nuevo.setProcesado(false);
                return webhookPagoRepository.save(nuevo);
            });

            if (pedido.getEstado() == EstadoPedido.pagado) {
                webhook.setProcesado(true);
                webhook.setProcesadoEn(Instant.now());
                webhookPagoRepository.save(webhook);
                return null;
            }

            Transaccion transaccion = transaccionRepository.findDePedido(pedido.getId()).stream()
                    .findFirst()
                    .orElseThrow(() -> new ResourceNotFoundException("Transacción del pedido no encontrada."));
            transaccion.setEstado(EstadoPago.capturado);
            transaccion.setReferencia(pagoId);
            transaccion.setCapturadoEn(Instant.now());
            transaccionRepository.save(transaccion);

            pedido.setEstado(EstadoPedido.pagado);
            pedidoRepository.save(pedido);
            if (pedido.getCuponId() != null) {
                cuponRepository.incrementarUso(pedido.getCuponId().getId());
            }
            activarMatricula(pedido);

            webhook.setTransaccionId(transaccion);
            webhook.setProcesado(true);
            webhook.setProcesadoEn(Instant.now());
            webhook.setError(null);
            webhookPagoRepository.save(webhook);
            log.info("Pago Mercado Pago {} confirmado. Pedido {}", pagoId, numeroPedido);
            return null;
        });
    }

    private void guardarEvento(String eventoId, String tipo, String rawBody, boolean procesado, String detalle) {
        rls.executeAsSystem(() -> {
            WebhookPago w = webhookPagoRepository.findByEventoId(eventoId).orElseGet(() -> {
                WebhookPago nuevo = new WebhookPago();
                nuevo.setEventoId(eventoId);
                nuevo.setTipoEvento(tipo);
                nuevo.setProveedor("mercadopago");
                try { nuevo.setPayload(mapper.readValue(rawBody, Map.class)); }
                catch (Exception e) { nuevo.setPayload(Map.of("payload", "no-disponible")); }
                nuevo.setRecibidoEn(Instant.now());
                return webhookPagoRepository.save(nuevo);
            });
            w.setProcesado(procesado);
            w.setProcesadoEn(procesado ? Instant.now() : null);
            w.setError(detalle);
            webhookPagoRepository.save(w);
            return null;
        });
    }

    private void activarMatricula(Pedido pedido) {
        List<DetallePedido> lineas = detallePedidoRepository.findDePedido(pedido.getId());
        if (lineas.isEmpty()) return;
        Perfil estudiante = pedido.getUsuarioId();
        Curso curso = lineas.get(0).getCursoId();
        if (estudiante == null || curso == null) return;
        Matricula matricula = matriculaRepository.findByEstudianteIdAndCursoId(estudiante, curso).orElse(null);
        Instant ahora = Instant.now();
        if (matricula == null) {
            matricula = new Matricula();
            matricula.setEstudianteId(estudiante);
            matricula.setCursoId(curso);
            matricula.setEstado(EstadoMatricula.activa);
            matricula.setPrecioPagado(pedido.getTotal());
            matricula.setMoneda(pedido.getMoneda());
            matricula.setPorcentajeProgreso(BigDecimal.ZERO);
            matricula.setXpGanado(0);
            matricula.setMatriculadoEn(ahora);
            matriculaRepository.save(matricula);
            return;
        }
        matricula.setEstado(EstadoMatricula.activa);
        matricula.setPrecioPagado(pedido.getTotal());
        matricula.setMoneda(pedido.getMoneda());
        matricula.setMatriculadoEn(ahora);
        matricula.setCanceladoEn(null);
        matricula.setCompletadoEn(null);
        matriculaRepository.save(matricula);
    }
}
