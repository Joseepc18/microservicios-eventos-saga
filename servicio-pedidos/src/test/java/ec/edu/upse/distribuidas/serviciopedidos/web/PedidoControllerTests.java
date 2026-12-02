package ec.edu.upse.distribuidas.serviciopedidos.web;

import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import ec.edu.upse.distribuidas.serviciopedidos.dominio.EstadoPedido;
import ec.edu.upse.distribuidas.serviciopedidos.dominio.Pedido;
import ec.edu.upse.distribuidas.serviciopedidos.dominio.TransicionPedido;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.MedioPagoNoValidoException;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.PedidoNoEncontradoException;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.ProductoNoEncontradoException;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.ServicioPagosNoDisponibleException;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.ServicioProductosNoDisponibleException;
import ec.edu.upse.distribuidas.serviciopedidos.excepcion.TotalFueraDeRangoException;
import ec.edu.upse.distribuidas.serviciopedidos.servicio.DetallePedido;
import ec.edu.upse.distribuidas.serviciopedidos.servicio.PedidoService;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

@WebMvcTest(PedidoController.class)
@Import({ManejadorErrores.class, TrazaFilter.class})
class PedidoControllerTests {

    private static final String JSON_VALIDO = "{\"productoId\":1,\"cantidad\":2,\"medioPagoId\":\"mp-1\"}";

    @Autowired
    private MockMvc mvc;

    @MockitoBean
    private PedidoService servicio;

    private static Pedido pedido() {
        return new Pedido(1L, 2, new BigDecimal("25.00"), "mp-1");
    }

    private static DetallePedido detalle() {
        return new DetallePedido(pedido(),
                List.of(new TransicionPedido(1L, null, EstadoPedido.PENDIENTE, null)));
    }

    @Test
    void crearDevuelve202ConElPedidoPendienteLocationYHeaders() throws Exception {
        when(servicio.crear(1L, 2, "mp-1")).thenReturn(pedido());

        mvc.perform(post("/pedidos").contentType(MediaType.APPLICATION_JSON).content(JSON_VALIDO))
                .andExpect(status().isAccepted())
                .andExpect(header().exists("Location"))
                .andExpect(header().string("X-Instance-Id", "test-1"))
                .andExpect(header().exists("X-Request-Id"))
                .andExpect(jsonPath("$.total").value(25.00))
                .andExpect(jsonPath("$.estado").value("PENDIENTE"))
                .andExpect(jsonPath("$.medioPagoId").value("mp-1"))
                .andExpect(jsonPath("$.correlationId").isNotEmpty())
                .andExpect(jsonPath("$.historial").doesNotExist());
    }

    @Test
    void sinMedioDePagoDevuelve400() throws Exception {
        mvc.perform(post("/pedidos").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"productoId\":1,\"cantidad\":2}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.startsWith("medioPagoId")));

        verifyNoInteractions(servicio);
    }

    @Test
    void unTotalFueraDeRangoDevuelve400() throws Exception {
        when(servicio.crear(1L, 2, "mp-1"))
                .thenThrow(new TotalFueraDeRangoException(new BigDecimal("999999999999.99")));

        mvc.perform(post("/pedidos").contentType(MediaType.APPLICATION_JSON).content(JSON_VALIDO))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("999999999999.99")));
    }

    @Test
    void conservaElRequestIdRecibido() throws Exception {
        when(servicio.crear(1L, 2, "mp-1")).thenReturn(pedido());

        mvc.perform(post("/pedidos").header("X-Request-Id", "req-42")
                        .contentType(MediaType.APPLICATION_JSON).content(JSON_VALIDO))
                .andExpect(header().string("X-Request-Id", "req-42"));
    }

    @Test
    void reemplazaUnRequestIdInvalido() throws Exception {
        when(servicio.listar()).thenReturn(List.of());

        mvc.perform(get("/pedidos").header("X-Request-Id", "inválido con espacios"))
                .andExpect(status().isOk())
                .andExpect(header().string("X-Request-Id", org.hamcrest.Matchers.not("inválido con espacios")));
    }

    @Test
    void productoInexistenteDevuelve404() throws Exception {
        when(servicio.crear(1L, 2, "mp-1")).thenThrow(new ProductoNoEncontradoException(1L));

        mvc.perform(post("/pedidos").contentType(MediaType.APPLICATION_JSON).content(JSON_VALIDO))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value("No existe el producto con id 1"));
    }

    @Test
    void servicioDeProductosNoDisponibleDevuelve503ConMensajeClaro() throws Exception {
        when(servicio.crear(1L, 2, "mp-1")).thenThrow(new ServicioProductosNoDisponibleException("timeout", null));

        mvc.perform(post("/pedidos").contentType(MediaType.APPLICATION_JSON).content(JSON_VALIDO))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.message").value("El servicio de productos no está disponible: timeout"));
    }

    @Test
    void unMedioDePagoNoValidoDevuelve422ConElMotivo() throws Exception {
        when(servicio.crear(1L, 2, "mp-1"))
                .thenThrow(new MedioPagoNoValidoException("el medio de pago está inactivo"));

        mvc.perform(post("/pedidos").contentType(MediaType.APPLICATION_JSON).content(JSON_VALIDO))
                .andExpect(status().isUnprocessableEntity())
                .andExpect(jsonPath("$.status").value(422))
                .andExpect(jsonPath("$.message").value("Medio de pago no válido: el medio de pago está inactivo"));
    }

    @Test
    void servicioDePagosNoDisponibleDevuelve503ConMensajeClaro() throws Exception {
        when(servicio.crear(1L, 2, "mp-1"))
                .thenThrow(new ServicioPagosNoDisponibleException("sin conexión", null));

        mvc.perform(post("/pedidos").contentType(MediaType.APPLICATION_JSON).content(JSON_VALIDO))
                .andExpect(status().isServiceUnavailable())
                .andExpect(jsonPath("$.status").value(503))
                .andExpect(jsonPath("$.message").value("El servicio de pagos no está disponible: sin conexión"));
    }

    @Test
    void datosInvalidosDevuelven400() throws Exception {
        mvc.perform(post("/pedidos").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"productoId\":-1,\"cantidad\":0}"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").isNotEmpty());
    }

    @Test
    void jsonMalformadoDevuelve400() throws Exception {
        mvc.perform(post("/pedidos").contentType(MediaType.APPLICATION_JSON).content("{roto"))
                .andExpect(status().isBadRequest());
    }

    @Test
    void tipoDeContenidoNoSoportadoDevuelve415() throws Exception {
        mvc.perform(post("/pedidos").contentType(MediaType.TEXT_PLAIN).content("hola"))
                .andExpect(status().isUnsupportedMediaType());
    }

    @Test
    void obtenerSinParametroEsUnaLecturaOrdinaria() throws Exception {
        when(servicio.obtener(1L)).thenReturn(detalle());

        mvc.perform(get("/pedidos/1"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.estado").value("PENDIENTE"))
                .andExpect(jsonPath("$.historial[0].estado").value("PENDIENTE"));

        verify(servicio).obtener(1L);
        verify(servicio, never()).obtenerDesdePrimario(1L);
    }

    @Test
    void obtenerConConsistenciaFuerteLeeDelPrimario() throws Exception {
        when(servicio.obtenerDesdePrimario(1L)).thenReturn(detalle());

        mvc.perform(get("/pedidos/1").param("consistencia", "fuerte")).andExpect(status().isOk());

        verify(servicio).obtenerDesdePrimario(1L);
        verify(servicio, never()).obtener(1L);
    }

    @Test
    void consistenciaDesconocidaDevuelve400() throws Exception {
        mvc.perform(get("/pedidos/1").param("consistencia", "maxima")).andExpect(status().isBadRequest());
    }

    @Test
    void obtenerInexistenteDevuelve404() throws Exception {
        when(servicio.obtener(9L)).thenThrow(new PedidoNoEncontradoException(9L));

        mvc.perform(get("/pedidos/9"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.path").value("/pedidos/9"));
    }
}
