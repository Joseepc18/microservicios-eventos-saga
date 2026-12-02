package ec.edu.upse.distribuidas.serviciopedidos.cliente;

import io.grpc.Grpc;
import io.grpc.InsecureChannelCredentials;
import io.grpc.ManagedChannel;
import java.time.Duration;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

@Configuration
public class ClientePagosConfig {

    /** Un solo canal para todas las solicitudes; se cierra al detener la aplicación. */
    @Bean(destroyMethod = "shutdownNow")
    ManagedChannel canalPagos(@Value("${pagos.client.direccion}") String direccion) {
        return crearCanal(direccion);
    }

    @Bean
    PagosClient pagosClient(ManagedChannel canalPagos, @Value("${pagos.client.deadline}") Duration deadline) {
        return new PagosClient(canalPagos, deadline);
    }

    /**
     * Canal hacia {@code host:puerto}. servicio-pagos no está en Eureka: el host es su nombre en
     * Compose. Sin TLS, porque es tráfico interno de esa red. No se conecta hasta la primera llamada,
     * así que servicio-pedidos arranca aunque servicio-pagos no exista.
     */
    static ManagedChannel crearCanal(String direccion) {
        return Grpc.newChannelBuilder(direccion, InsecureChannelCredentials.create()).build();
    }
}
