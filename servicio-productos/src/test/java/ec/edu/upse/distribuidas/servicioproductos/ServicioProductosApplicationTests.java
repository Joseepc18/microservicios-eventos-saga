package ec.edu.upse.distribuidas.servicioproductos;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.listener.RabbitListenerEndpointRegistry;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.web.servlet.MockMvc;

// El puerto 1 no tiene ningún broker: las pruebas no dependen de un RabbitMQ local.
@SpringBootTest(properties = {"eureka.client.enabled=false", "spring.rabbitmq.port=1"})
@AutoConfigureMockMvc
class ServicioProductosApplicationTests {

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private RabbitListenerEndpointRegistry listeners;

    @Test
    void contextLoads() {
    }

    @Test
    void sinRabbitMqLaSaludSigueUp() throws Exception {
        // El Gateway consulta este endpoint: si cayera con el broker, dejaría de enviar solicitudes.
        mockMvc.perform(get("/actuator/health"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.status").value("UP"));
    }

    @Test
    void elConsumidorSePuedeApagarConAutoStartupFalseParaP02() {
        assertThat(listeners.getListenerContainers()).isNotEmpty();
        assertThat(listeners.isRunning()).isFalse();
    }
}
