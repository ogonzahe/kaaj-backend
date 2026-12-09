package com.kaaj.api.service;

import com.kaaj.api.model.PagoStripe;
import com.kaaj.api.model.Saldo;
import com.kaaj.api.model.Usuario;
import com.kaaj.api.repository.PagoStripeRepository;
import com.kaaj.api.repository.SaldoRepository;
import com.kaaj.api.repository.UsuarioRepository;
import com.stripe.model.PaymentIntent;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;

import java.math.BigDecimal;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class PagoConfirmacionServiceTest {

    private UsuarioRepository usuarioRepository;
    private SaldoRepository saldoRepository;
    private PagoStripeRepository pagoStripeRepository;
    private PagoConfirmacionService service;
    private Usuario usuario;

    @BeforeEach
    void setUp() {
        usuarioRepository = mock(UsuarioRepository.class);
        saldoRepository = mock(SaldoRepository.class);
        pagoStripeRepository = mock(PagoStripeRepository.class);
        service = new PagoConfirmacionService(usuarioRepository, saldoRepository, pagoStripeRepository,
                mock(PlatformTransactionManager.class));

        usuario = new Usuario();
        usuario.setId(7);
        usuario.setCorreo("residente@kaaj.mx");
        when(usuarioRepository.findByCorreo("residente@kaaj.mx")).thenReturn(usuario);
        when(pagoStripeRepository.findByStripePaymentId(any())).thenReturn(Optional.empty());
    }

    private PaymentIntent intent(String status, long centavos, Map<String, String> metadata) {
        PaymentIntent pi = new PaymentIntent();
        pi.setId("pi_test_1");
        pi.setStatus(status);
        pi.setAmount(centavos);
        pi.setCurrency("mxn");
        pi.setMetadata(metadata);
        return pi;
    }

    private Saldo saldo(int id, Usuario dueno, String monto) {
        Saldo s = new Saldo();
        s.setId(id);
        s.setUsuario(dueno);
        s.setMonto(new BigDecimal(monto));
        s.setPagado(false);
        return s;
    }

    @Test
    void rechazaPagoQueNoEstaCobrado() {
        PaymentIntent pi = intent("requires_payment_method", 50000, Map.of("email", "residente@kaaj.mx"));
        assertThrows(PagoConfirmacionService.PagoInvalidoException.class,
                () -> service.registrarPagoConfirmado(pi, null));
        verify(pagoStripeRepository, never()).save(any());
    }

    @Test
    void rechazaPagoSinUsuarioAsociado() {
        PaymentIntent pi = intent("succeeded", 50000, Map.of());
        assertThrows(PagoConfirmacionService.PagoInvalidoException.class,
                () -> service.registrarPagoConfirmado(pi, null));
    }

    @Test
    void registraElMontoCobradoPorStripeYMarcaElSaldoComoPagado() {
        Saldo saldo = saldo(3, usuario, "500.00");
        when(saldoRepository.findById(3L)).thenReturn(Optional.of(saldo));
        PaymentIntent pi = intent("succeeded", 50000, Map.of("email", "residente@kaaj.mx", "saldo_id", "3"));

        var r = service.registrarPagoConfirmado(pi, null);

        assertFalse(r.yaRegistrado());
        assertEquals(0, new BigDecimal("500.00").compareTo(r.monto()));
        assertTrue(saldo.getPagado());
        assertEquals(0, BigDecimal.ZERO.compareTo(saldo.getSaldoActual()));
        verify(pagoStripeRepository, times(1)).save(any(PagoStripe.class));
    }

    @Test
    void pagoParcialDejaSaldoPendiente() {
        Saldo saldo = saldo(3, usuario, "800.00");
        when(saldoRepository.findById(3L)).thenReturn(Optional.of(saldo));
        PaymentIntent pi = intent("succeeded", 30000, Map.of("email", "residente@kaaj.mx", "saldo_id", "3"));

        var r = service.registrarPagoConfirmado(pi, null);

        assertTrue(r.esParcial());
        assertFalse(saldo.getPagado());
        assertEquals(0, new BigDecimal("500.00").compareTo(saldo.getSaldoActual()));
    }

    @Test
    void esIdempotenteSiElPagoYaSeRegistro() {
        PagoStripe existente = new PagoStripe();
        existente.setMonto(new BigDecimal("500.00"));
        existente.setEsParcial(false);
        when(pagoStripeRepository.findByStripePaymentId("pi_test_1")).thenReturn(Optional.of(existente));
        PaymentIntent pi = intent("succeeded", 50000, Map.of("email", "residente@kaaj.mx"));

        var r = service.registrarPagoConfirmado(pi, null);

        assertTrue(r.yaRegistrado());
        verify(pagoStripeRepository, never()).save(any());
        verify(saldoRepository, never()).saveAll(any());
    }

    @Test
    void rechazaSaldoDeOtroUsuario() {
        Usuario otro = new Usuario();
        otro.setId(99);
        when(saldoRepository.findById(3L)).thenReturn(Optional.of(saldo(3, otro, "500.00")));
        PaymentIntent pi = intent("succeeded", 50000, Map.of("email", "residente@kaaj.mx", "saldo_id", "3"));

        assertThrows(PagoConfirmacionService.PagoInvalidoException.class,
                () -> service.registrarPagoConfirmado(pi, null));
        verify(pagoStripeRepository, never()).save(any());
    }
}
