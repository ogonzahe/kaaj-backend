package com.kaaj.api.service;

import com.kaaj.api.model.Condominio;
import com.kaaj.api.model.PagoStripe;
import com.kaaj.api.model.Saldo;
import com.kaaj.api.model.Usuario;
import com.kaaj.api.repository.PagoStripeRepository;
import com.kaaj.api.repository.SaldoRepository;
import com.kaaj.api.repository.UsuarioRepository;
import com.stripe.model.PaymentIntent;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.sql.Timestamp;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Registra un pago de Stripe y aplica el importe a los saldos del usuario.
 *
 * Lo usan dos caminos: el webhook (fuente de verdad) y /confirmar-pago (respuesta inmediata
 * a la app). Los dos llegan aquí, así que el pago se registra una sola vez (idempotente)
 * y solo a partir de un PaymentIntent verificado con Stripe, nunca de datos del cliente.
 */
@Slf4j
@Service
public class PagoConfirmacionService {

    /** Resultado del registro. {@code yaRegistrado} = otro camino lo había procesado antes. */
    public record ResultadoPago(boolean yaRegistrado, BigDecimal monto, int saldosActualizados,
                                BigDecimal saldoRestante, boolean esParcial) {
    }

    /** El PaymentIntent no se puede registrar (no cobrado, usuario inexistente, saldo ajeno...). */
    public static class PagoInvalidoException extends RuntimeException {
        public PagoInvalidoException(String message) {
            super(message);
        }
    }

    private static final int LOCKS = 64;

    private final UsuarioRepository usuarioRepository;
    private final SaldoRepository saldoRepository;
    private final PagoStripeRepository pagoStripeRepository;
    private final TransactionTemplate transactionTemplate;
    // Un lock por PaymentIntent (rayado) para que webhook y /confirmar-pago no lo procesen a la vez.
    private final Object[] locks = new Object[LOCKS];

    public PagoConfirmacionService(UsuarioRepository usuarioRepository,
                                   SaldoRepository saldoRepository,
                                   PagoStripeRepository pagoStripeRepository,
                                   PlatformTransactionManager transactionManager) {
        this.usuarioRepository = usuarioRepository;
        this.saldoRepository = saldoRepository;
        this.pagoStripeRepository = pagoStripeRepository;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
        for (int i = 0; i < LOCKS; i++) {
            locks[i] = new Object();
        }
    }

    /**
     * @param intent           PaymentIntent obtenido de Stripe o de un evento con firma verificada.
     * @param saldoIdSugerido  saldo que indicó la app; solo se usa si la metadata no trae saldo_id.
     */
    public ResultadoPago registrarPagoConfirmado(PaymentIntent intent, Integer saldoIdSugerido) {
        if (!"succeeded".equals(intent.getStatus())) {
            throw new PagoInvalidoException("El pago no está completado. Estado: " + intent.getStatus());
        }
        if (!"mxn".equalsIgnoreCase(intent.getCurrency())) {
            throw new PagoInvalidoException("Moneda no soportada: " + intent.getCurrency());
        }

        Map<String, String> metadata = intent.getMetadata();
        String correo = metadata != null ? metadata.get("email") : null;
        if (correo == null || correo.isBlank()) {
            throw new PagoInvalidoException("El pago no tiene usuario asociado");
        }

        Integer saldoId = saldoIdSugerido;
        if (metadata.get("saldo_id") != null && !metadata.get("saldo_id").isBlank()) {
            saldoId = Integer.valueOf(metadata.get("saldo_id"));
        }
        final Integer saldoIdFinal = saldoId;

        synchronized (locks[Math.floorMod(intent.getId().hashCode(), LOCKS)]) {
            return transactionTemplate.execute(status -> registrar(intent, correo, saldoIdFinal));
        }
    }

    private ResultadoPago registrar(PaymentIntent intent, String correo, Integer saldoId) {
        Optional<PagoStripe> existente = pagoStripeRepository.findByStripePaymentId(intent.getId());
        if (existente.isPresent()) {
            PagoStripe p = existente.get();
            log.info("Pago {} ya estaba registrado, se omite", intent.getId());
            return new ResultadoPago(true, p.getMonto(), 0, BigDecimal.ZERO, Boolean.TRUE.equals(p.getEsParcial()));
        }

        Usuario usuario = usuarioRepository.findByCorreo(correo);
        if (usuario == null) {
            throw new PagoInvalidoException("Usuario no encontrado");
        }

        // El importe sale de lo que Stripe realmente cobró (centavos -> pesos).
        BigDecimal monto = BigDecimal.valueOf(intent.getAmount()).movePointLeft(2);

        if (intent.getCustomer() != null && !intent.getCustomer().equals(usuario.getStripeCustomerId())) {
            usuario.setStripeCustomerId(intent.getCustomer());
            usuarioRepository.save(usuario);
        }

        PagoStripe pagoStripe = new PagoStripe();
        pagoStripe.setUsuario(usuario);
        pagoStripe.setStripePaymentId(intent.getId());
        pagoStripe.setMonto(monto);
        pagoStripe.setMoneda("MXN");
        pagoStripe.setConcepto(intent.getDescription());
        pagoStripe.setEstado("succeeded");
        pagoStripe.setFechaCreacion(LocalDateTime.now());
        pagoStripe.setFechaConfirmacion(LocalDateTime.now());
        pagoStripe.setStripeCustomerId(intent.getCustomer());

        BigDecimal saldoRestante = monto;
        List<Saldo> saldosActualizados = new ArrayList<>();

        if (saldoId != null) {
            Saldo saldoEspecifico = saldoRepository.findById(saldoId.longValue())
                    .orElseThrow(() -> new PagoInvalidoException("Saldo no encontrado con ID: " + saldoId));

            if (!saldoEspecifico.getUsuario().getId().equals(usuario.getId())) {
                throw new PagoInvalidoException("El saldo no pertenece al usuario");
            }

            BigDecimal saldoPendiente = saldoEspecifico.getSaldoActual();
            if (saldoPendiente == null) {
                saldoPendiente = saldoEspecifico.getMonto();
            }

            if (monto.compareTo(saldoPendiente) >= 0) {
                saldoEspecifico.setPagado(true);
                saldoEspecifico.setSaldoActual(BigDecimal.ZERO);
                saldoEspecifico.setFechaPagoCompletado(LocalDateTime.now());
                saldoRestante = monto.subtract(saldoPendiente);
                pagoStripe.setEsParcial(false);
            } else {
                saldoEspecifico.setSaldoActual(saldoPendiente.subtract(monto));
                saldoEspecifico.setPagado(false);
                saldoRestante = BigDecimal.ZERO;
                pagoStripe.setEsParcial(true);
            }

            saldoEspecifico.setFechaPago(LocalDate.now());
            saldoEspecifico.setUltimoMovimiento(new Timestamp(System.currentTimeMillis()));
            saldosActualizados.add(saldoEspecifico);
        } else {
            pagoStripe.setEsParcial(false);

            Condominio condominioUsuario = usuario.getCondominio();
            List<Saldo> saldosPendientes = condominioUsuario != null
                    ? saldoRepository.findByUsuarioAndCondominioAndPagadoFalse(usuario, condominioUsuario)
                    : saldoRepository.findSaldosPendientesByUsuario(usuario);

            for (Saldo saldo : saldosPendientes) {
                if (saldoRestante.compareTo(BigDecimal.ZERO) <= 0) {
                    break;
                }

                BigDecimal saldoPendiente = saldo.getSaldoActual();
                if (saldoPendiente == null) {
                    saldoPendiente = saldo.getMonto();
                }

                if (saldoPendiente != null && saldoPendiente.compareTo(BigDecimal.ZERO) > 0) {
                    if (saldoPendiente.compareTo(saldoRestante) <= 0) {
                        saldo.setPagado(true);
                        saldo.setSaldoActual(BigDecimal.ZERO);
                        saldo.setFechaPago(LocalDate.now());
                        saldo.setFechaPagoCompletado(LocalDateTime.now());
                        saldoRestante = saldoRestante.subtract(saldoPendiente);
                    } else {
                        saldo.setSaldoActual(saldoPendiente.subtract(saldoRestante));
                        saldo.setPagado(false);
                        saldo.setFechaPago(LocalDate.now());
                        pagoStripe.setEsParcial(true);
                        saldoRestante = BigDecimal.ZERO;
                    }

                    saldo.setUltimoMovimiento(new Timestamp(System.currentTimeMillis()));
                    saldosActualizados.add(saldo);
                }
            }
        }

        pagoStripeRepository.save(pagoStripe);
        if (!saldosActualizados.isEmpty()) {
            saldoRepository.saveAll(saldosActualizados);
        }

        log.info("Pago {} registrado: {} MXN, {} saldo(s) actualizado(s)",
                intent.getId(), monto, saldosActualizados.size());
        return new ResultadoPago(false, monto, saldosActualizados.size(), saldoRestante,
                Boolean.TRUE.equals(pagoStripe.getEsParcial()));
    }
}
