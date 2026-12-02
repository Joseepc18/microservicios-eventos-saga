# Actividad anterior

Entregables de la actividad anterior de **Aplicaciones Distribuidas**: microservicios con Eureka, Spring Cloud Gateway y PostgreSQL replicado, desarrollados en el repositorio [microservicios-eureka-gateway-pg](https://github.com/Joseepc18/microservicios-eureka-gateway-pg). Ese sistema es la base de este repositorio.

Su numeración de pruebas (P01-P08) **no corresponde** a las pruebas P01-P10 del reto actual.

| Contenido | Dónde |
|---|---|
| Plan de trabajo | [plan-de-trabajo.md](plan-de-trabajo.md) |
| Informe de pruebas P01-P08 | [informe-pruebas.md](informe-pruebas.md) |
| Evidencias | [evidencias/](evidencias/) |
| Scripts de las pruebas P02-P08 | [scripts/](scripts/) (usan [`scripts/lib/`](../scripts/lib/) de la raíz) |

Las evidencias son salidas originales: las rutas y los nombres de proyecto que aparecen dentro de ellas son los de aquel momento.

## Volver a ejecutar las pruebas

P01 no tiene script: se hace con los comandos de [Verificar](../README.md#verificar) y los pasos de su sección del informe. Las demás requieren el sistema completo levantado (`docker compose up -d --build --wait`) y se ejecutan desde la raíz del repositorio con Bash (en Windows, Git Bash). Se escribieron para el sistema de aquella actividad: los cambios del reto actual pueden hacer que dejen de pasar.

### P02 y P03: balanceo y fallo de instancia

```bash
actividad-anterior/scripts/p02-balanceo.sh            # 100 solicitudes por el Gateway y reparto por instancia (X-Instance-Id)
actividad-anterior/scripts/p03-fallo-instancia.sh     # carga continua, termina servicio-productos-2 con kill y mide errores y tiempos
MODO=stop actividad-anterior/scripts/p03-fallo-instancia.sh   # lo mismo con parada ordenada (docker compose stop)
```

`p02-balanceo.sh` envía un `curl` por solicitud, así que en Git Bash sobre Windows tarda unos minutos: es normal. P03 deja la instancia otra vez levantada al terminar, incluso si se interrumpe con Ctrl+C. Con los valores por defecto aplica 90 s de carga, más la recuperación; las variables (`DURACION`, `SERVICIO`, `URL_BASE`, `SALIDA`, etc.) están descritas en el encabezado de cada script y en el informe.

### P04: comunicación entre servicios

```bash
actividad-anterior/scripts/p04-comunicacion.sh    # pedido por el Gateway → servicio-productos; errores 404, 409 y 503
```

Crea pedidos, sigue cada solicitud por su `X-Request-Id` en los logs de ambos servicios y detiene las dos instancias de `servicio-productos` para provocar el `503` (las vuelve a iniciar al terminar, incluso si el script falla). Guarda la salida y las trazas en `target/actividad-anterior/P04/`. Usa las mismas variables que los scripts de persistencia, más `EUREKA` para la URL de Eureka.

### P05 a P08: persistencia

Cada uno provoca su escenario, imprime el resultado (`PXX OK` o `PXX FALLA`) y guarda su salida y el log de enrutamiento de `servicio-pedidos` en `target/actividad-anterior/PXX/`. Ejecutarlos en este orden:

```bash
actividad-anterior/scripts/p05-enrutamiento.sh    # escrituras al primario, lecturas alternadas entre réplicas
actividad-anterior/scripts/p06-fallo-replica.sh   # detiene replica1: las lecturas siguen por replica2 (la deja detenida)
actividad-anterior/scripts/p07-consistencia.sh    # crear y consultar al instante con la lectura crítica (primario)
actividad-anterior/scripts/p08-recuperacion.sh    # reinicia replica1: se pone al día y vuelve a la rotación
```

Usan `curl`, `docker compose` y el `.env` de la raíz. Si las variables están en otro archivo, se indica con `ENV_FILE=/ruta/al/archivo`. Si el Gateway no está en el puerto 8080, se indica con `GATEWAY_PORT`. P07 pausa unos segundos el replay de WAL de las réplicas para mostrar el retraso y lo reanuda siempre al terminar. Los scripts de P04 a P08 no tocan las evidencias originales de [evidencias/](evidencias/): escriben en `target/actividad-anterior/`, que no se versiona y que `./mvnw clean` borra. Para usar otra carpeta, definir `EVIDENCIAS_DIR` (relativa a la raíz).
