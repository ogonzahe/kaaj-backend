package com.kaaj.api.controller;

import com.kaaj.api.service.PagoConfirmacionService;
import com.stripe.exception.EventDataObjectDeserializationException;
import com.stripe.exception.SignatureVerificationException;
import com.stripe.model.EventDataObjectDeserializer;
import com.stripe.model.Event;
import com.stripe.model.PaymentIntent;
import com.stripe.model.StripeObject;
import com.stripe.net.Webhook;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Webhook de Stripe: es la fuente de verdad del resultado de un pago.
 * Configurar en Stripe: POST https://<tu-dominio>/api/pagos/webhook con los eventos
 * payment_intent.succeeded y payment_intent.payment_failed.
 */
@Slf4j
@RestController
@RequestMapping("/api/pagos")
public class StripeWebhookController {

    private final PagoConfirmacionService pagoConfirmacionService;
    private final String webhookSecret;

    public StripeWebhookController(PagoConfirmacionService pagoConfirmacionService,
                                   @Value("${stripe.api.webhook-secret:}") String webhookSecret) {
        this.pagoConfirmacionService = pagoConfirmacionService;
        this.webhookSecret = webhookSecret;
    }

    // El body debe llegar como String crudo: Stripe firma los bytes exactos de la petición.
    @PostMapping("/webhook")
    public ResponseEntity<String> recibirWebhook(
            @RequestBody String payload,
            @RequestHeader(value = "Stripe-Signature", required = false) String firma) {

        if (webhookSecret == null || webhookSecret.isBlank()) {
            log.error("STRIPE_WEBHOOK_SECRET no está configurado; se rechaza el webhook");
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body("Webhook no configurado");
        }
        if (firma == null) {
            return ResponseEntity.badRequest().body("Falta la firma");
        }

        Event event;
        try {
            // Verifica la firma y la tolerancia de tiempo (5 min) contra repeticiones.
            event = Webhook.constructEvent(payload, firma, webhookSecret);
        } catch (SignatureVerificationException e) {
            log.warn("Firma de webhook inválida: {}", e.getMessage());
            return ResponseEntity.badRequest().body("Firma inválida");
        } catch (Exception e) {
            log.warn("Webhook con payload inválido: {}", e.getMessage());
            return ResponseEntity.badRequest().body("Payload inválido");
        }

        try {
            switch (event.getType()) {
                case "payment_intent.succeeded" -> {
                    PaymentIntent intent = extraerPaymentIntent(event);
                    if (intent == null) {
                        log.warn("No se pudo leer el PaymentIntent del evento {}", event.getId());
                        break;
                    }
                    pagoConfirmacionService.registrarPagoConfirmado(intent, null);
                }
                case "payment_intent.payment_failed" -> {
                    PaymentIntent intent = extraerPaymentIntent(event);
                    log.warn("Pago fallido: {}", intent != null ? intent.getId() : event.getId());
                }
                default -> log.debug("Evento de Stripe ignorado: {}", event.getType());
            }
        } catch (PagoConfirmacionService.PagoInvalidoException e) {
            // Un pago que no podemos asociar no mejora al reintentar: se responde 200 y se deja el log.
            log.error("Evento {} no procesable: {}", event.getId(), e.getMessage());
        } catch (Exception e) {
            // Error transitorio (p. ej. base de datos): 500 para que Stripe reintente.
            log.error("Error procesando el evento {}", event.getId(), e);
            return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR).body("Error de procesamiento");
        }

        return ResponseEntity.ok("ok");
    }

    private PaymentIntent extraerPaymentIntent(Event event) {
        EventDataObjectDeserializer deserializer = event.getDataObjectDeserializer();
        StripeObject objeto = deserializer.getObject().orElse(null);
        if (objeto == null) {
            try {
                // Cuenta y librería con distinta versión de API: se deserializa sin validar versión.
                objeto = deserializer.deserializeUnsafe();
            } catch (EventDataObjectDeserializationException e) {
                return null;
            }
        }
        return objeto instanceof PaymentIntent pi ? pi : null;
    }
}
