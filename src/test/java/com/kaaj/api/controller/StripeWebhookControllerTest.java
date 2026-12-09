package com.kaaj.api.controller;

import com.kaaj.api.service.PagoConfirmacionService;
import com.stripe.model.PaymentIntent;
import com.stripe.net.Webhook;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

class StripeWebhookControllerTest {

    private static final String SECRET = "whsec_test_secret";

    private PagoConfirmacionService servicio;
    private StripeWebhookController controller;

    @BeforeEach
    void setUp() {
        servicio = mock(PagoConfirmacionService.class);
        controller = new StripeWebhookController(servicio, SECRET);
    }

    private String eventoSucceeded() {
        return "{\"id\":\"evt_1\",\"object\":\"event\",\"api_version\":\"2024-06-20\","
                + "\"created\":" + (System.currentTimeMillis() / 1000) + ",\"type\":\"payment_intent.succeeded\","
                + "\"data\":{\"object\":{\"id\":\"pi_1\",\"object\":\"payment_intent\",\"status\":\"succeeded\","
                + "\"amount\":50000,\"currency\":\"mxn\",\"metadata\":{\"email\":\"residente@kaaj.mx\"}}}}";
    }

    private String firmar(String payload) throws Exception {
        long t = System.currentTimeMillis() / 1000;
        String firma = Webhook.Util.computeHmacSha256(SECRET, t + "." + payload);
        return "t=" + t + ",v1=" + firma;
    }

    @Test
    void sinFirmaResponde400() {
        assertEquals(400, controller.recibirWebhook(eventoSucceeded(), null).getStatusCode().value());
        verifyNoInteractions(servicio);
    }

    @Test
    void firmaInvalidaResponde400YNoRegistraNada() {
        ResponseEntity<String> r = controller.recibirWebhook(eventoSucceeded(), "t=1,v1=falsa");
        assertEquals(400, r.getStatusCode().value());
        verifyNoInteractions(servicio);
    }

    @Test
    void sinSecretoConfiguradoRechazaTodo() throws Exception {
        var sinSecreto = new StripeWebhookController(servicio, "");
        String payload = eventoSucceeded();
        assertEquals(503, sinSecreto.recibirWebhook(payload, firmar(payload)).getStatusCode().value());
        verifyNoInteractions(servicio);
    }

    @Test
    void eventoValidoRegistraElPago() throws Exception {
        String payload = eventoSucceeded();
        ResponseEntity<String> r = controller.recibirWebhook(payload, firmar(payload));
        assertEquals(200, r.getStatusCode().value());
        verify(servicio).registrarPagoConfirmado(any(PaymentIntent.class), isNull());
    }

    @Test
    void errorTransitorioResponde500ParaQueStripeReintente() throws Exception {
        when(servicio.registrarPagoConfirmado(any(), any())).thenThrow(new RuntimeException("db caída"));
        String payload = eventoSucceeded();
        assertEquals(500, controller.recibirWebhook(payload, firmar(payload)).getStatusCode().value());
    }

    @Test
    void pagoNoProcesableResponde200ParaNoReintentarEnVano() throws Exception {
        when(servicio.registrarPagoConfirmado(any(), any()))
                .thenThrow(new PagoConfirmacionService.PagoInvalidoException("Usuario no encontrado"));
        String payload = eventoSucceeded();
        assertEquals(200, controller.recibirWebhook(payload, firmar(payload)).getStatusCode().value());
    }
}
