package ec.edu.upse.distribuidas.servicioproductos.mensajeria;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Configuration;
import org.springframework.scheduling.annotation.EnableScheduling;
import org.springframework.scheduling.annotation.Scheduled;

/**
 * Ejecuta el despachador periódicamente. Está separado de él para poder apagarlo
 * ({@code saga.outbox.activo=false}) y llamar al despachador a mano, como hacen las pruebas.
 */
@Configuration(proxyBeanMethods = false)
@EnableScheduling
@ConditionalOnProperty(name = "saga.outbox.activo", havingValue = "true", matchIfMissing = true)
class PlanificadorOutbox {

    private final DespachadorOutbox despachador;

    PlanificadorOutbox(DespachadorOutbox despachador) {
        this.despachador = despachador;
    }

    @Scheduled(fixedDelayString = "${saga.outbox.intervalo}")
    void despachar() {
        despachador.despachar();
    }
}
