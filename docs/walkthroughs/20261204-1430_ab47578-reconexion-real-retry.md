# Walkthrough: reconexión real en RETRY y entrega ordenada de los datos recibidos

**Fecha:** 2026-12-04  
**Hora:** 14:30  
**Feature/Branch:** `fix/reconexion-y-orden` (lib-socket), `fix/reconexion` (lib-utilidades), `master` (samr2-drivers), `sergio/dev` → `develop` (samr2-adq)  
**Versión:** lib-socket 2.2.0 · lib-utilidades 2.2.0 · samr.drivers 2.1.3 · samr2-adq 1.14.27  
**Work item:** AB#47578 (relacionado con AB#47538)

---

## Resumen

Cuando una lectura entraba en RETRY, el driver casi nunca la recuperaba. Había tres causas:

1. **`requestReconnect()` no hacía nada.** El cuerpo estaba comentado en `SocketChannelDriver` y en `SocketDriver`, así que el reintento reusaba el mismo socket aunque estuviera muerto.
2. **`RetryState` reconectaba antes de esperar.** La marca de reconexión quedaba con 10 s de antigüedad al reenviar el handshake. El primer control de inactividad volvía a RETRY en 1 ms, sin esperar la respuesta.
3. **Las porciones de datos podían llegar desordenadas a los listeners.** El pool de notificación tenía 10 hilos.

Ninguna firma pública cambió: todo lo que se agregó es nuevo, sin quitar nada.

---

## Cambio 1: lib-utilidades 2.2.0, `supportsReconnect()`

- `DataInterface` gana `default boolean supportsReconnect()`, que devuelve `false` por defecto.
- `DefaultDataReader` sigue vivo ante una desconexión o un error de lectura solo si se cumplen dos condiciones: el receptor soporta reconexión y nadie pidió detenerlo. En ese caso espera la conexión nueva.
- Quien no implementa el método conserva el comportamiento anterior.

## Cambio 2: lib-socket 2.2.0, reconexión real

**`SocketChannelDriver`:**
- `requestReconnect()` cierra el canal, abre otro con la misma configuración y lo vuelve a registrar en el lector.
- Si la reconexión falla, el driver sigue usable. Solo `disconnect()` y `shutdown()` lo terminan.
- El lector (`SocketChannelDataReader`) guarda el driver, no el canal, como attachment de la `SelectionKey`. Así sobrevive al cambio de socket.
- Un corte remoto cierra solo el socket, con `closeConnection()`.

**`SocketDriver` (bloqueante):**
- Misma semántica que `SocketChannelDriver`.
- El socket viejo se cierra antes de tomar el lock, para desbloquear un `readData()` en curso.
- Un timeout de lectura ya no termina el lector.

**Comunes a los dos drivers:**
- Los listeners se notifican con un solo hilo, así que los datos llegan en orden.
- `disconnect()` siempre quita el shutdown hook. Sin esto, después de un corte remoto el hook quedaba registrado y retenía el driver en la JVM: un objeto por lectura en el adq.
- `SOCKET_LISTENERS_THREAD_POOL_SIZE` queda `@Deprecated`.

## Cambio 3: samr2-drivers 2.1.3, orden de `RetryState`

Antes: `requestReconnect` → `responseWaitDelay` → `buffer.clear` → `SEND_HANDSHAKE`.  
Ahora: `responseWaitDelay` → `buffer.clear` → `requestReconnect` → `SEND_HANDSHAKE`.

## Cambio 4: samr2-adq 1.14.27

- Jars publicados en `local-maven-repo` y dependencias actualizadas en `pom.xml`.
- Bump de los 4 `version-*.txt`.
- Novedad cargada por la migración `V2026_12_04_01__changelog_adq_1_14_27.sql`, en `samr2-database`.
- Los jars de driver por fabricante (`clou.jar`, etc.) no cambian: no incluyen las clases de la base, que vienen del classpath del adq.
- Todos los usos del adq (`PrediosAdqService`, `GCAdqService`, `PMFAdqService`, `TotalizadorGCAdqService`, `MedidorService`) interrumpen el lector y llaman a `disconnect()` en el `finally`.
  - Esto importa porque, con el cambio, el hilo lector ya no termina solo ante un corte remoto.

---

## Archivos modificados

| Archivo | Cambio |
|---|---|
| `lib-utilidades/.../interfaces/DataInterface.java` | `supportsReconnect()` default |
| `lib-utilidades/.../communication/DefaultDataReader.java` | no termina ante una pérdida de conexión si el receptor reconecta |
| `lib-socket/.../drivers/SocketChannelDriver.java` | `openConnection`, `requestReconnect`, `closeConnection`, un hilo de listeners, hook |
| `lib-socket/.../drivers/SocketDriver.java` | `requestReconnect`, `openSocket`, cierre ante corte remoto, hook |
| `lib-socket/.../readers/SocketChannelDataReader.java` | driver como attachment, registro y desregistro por canal |
| `lib-socket/src/test/.../drivers/*ReconnectTest.java`, `TestSupport.java` | 12 tests nuevos |
| `samr2-drivers/.../states/RetryState.java` | espera y limpia antes de reconectar |
| `samr2-adq/pom.xml`, `local-maven-repo/`, `version-*.txt` | 2.2.0 / 2.2.0 / 2.1.3, adq 1.14.27 |
| `samr2-database/.../V2026_12_04_01__changelog_adq_1_14_27.sql` | novedad ADQ 1.14.27 |
| `samr2-infra-test`, `samr2-infra-prod` → `samr2-adq/docker-compose.yaml` | imagen 1.14.27 |
| `samr2-infra-test` → `samr2-flyway/docker-compose.yaml` | db-migration 1.1.127 |

---

## Verificación

**JUnit de lib-socket:** 22 tests, 10 de 10 corridas en verde. La versión 2.1.2 falla en 5 de los 6 tests de `SocketChannelDriver`. El test de orden muestra las porciones reordenadas.

**E2E con `samr2-simulador`** (`Clou01` y `SocketChannelDriver`, con el mismo patrón que el adq):

| Caso | Antes (2.1.2) | Ahora |
|---|---|---|
| Lectura normal, perfil ideal | NO_ERROR | NO_ERROR (0,1 s) |
| Lectura normal, perfil m2m-directo | NO_ERROR | NO_ERROR (4,3 s) |
| Primera sesión colgada (proxy que no contesta la 1.ª conexión) | NO_RESPONSE, 1 conexión | **NO_ERROR en 24 s, 2 conexiones** |
| Medidor mudo (acepta y no contesta) | NO_RESPONSE | NO_RESPONSE al vencer el plazo, 7 conexiones, sin hilos colgados |

**Tests del adq:** 44 pasan y 2 fallan (`ZonaHorariaTest`). Los dos fallan por el JDK local 17.0.13, cuyos datos de zona horaria no tienen el cambio de Paraguay a UTC−3 permanente. No tienen relación con este cambio.

**Despliegue:**
1. **DEV (2026-12-04):** adq 1.14.27 levantó sin errores; el jar trae `lib.socket-2.2.0`, `lib.utilidades-2.2.0` y `samr.drivers-2.1.3`. DEV no alcanza medidores, así que la prueba real fue en TEST.
2. **TEST (2026-12-04, 16:12):** `samr2-infra-test` 1d6ac8c (adq 1.14.27) y 08a23b2 (flyway 1.1.127). Flyway aplicó `V2026_12_04_01__changelog_adq_1_14_27.sql` (exit 0) y la fila de novedades quedó en `samr.changelog`. El adq arrancó en 21 s, sin errores.
3. **PROD: miércoles 2026-12-09**, entre 13:00 y 04:00. Pasos: merge `test` → `master` del adq (dispara la imagen de PROD), push de `samr2-infra-prod` 68a6820 (adq `samr2-adq-prod:1.14.27`), y en el servidor `git pull` + `pull`/`up -d` del adq. Lunes 7 y martes 8 son feriados.
   - La 1.14.27 incluye el trabajo de AB#47538 (1.14.25 y 1.14.26) que ya está en TEST. No necesita migraciones nuevas: usa columnas que PROD ya tiene.
   - PROD sigue en db-migration 1.1.117: la fila de novedades de la 1.14.27 llega con la próxima liberación de la base.

**Pruebas con medidores reales en TEST** (pedidos de diagnóstico desde el frontend, 2026-12-04). TEST no tiene crons de lectura; se pidió a mano.

| Pedido | Medidor | Resultado | Conexiones | Duración | Historial |
|---|---|---|---|---|---|
| 25 | ISKRA MT174 3982643 (buffer 1024) | OK con `IGNORING_FRAME` | 3 (2 RETRY con socket nuevo) | 63 s | 123 s |
| 26 | ISKRA MT174 3982643 (buffer 32768) | OK | 1 | 10 s | — |
| 27 | CLOU DDS720A 3821482 | OK | 1 | 6 s | 100 s |
| 28 | CLOU DDS720A 3294521 (no contesta) | NO_RESPONSE | 3 intentos de 20 s + 1 al vencer | 67 s | NO_RESPONSE a 123 s |

- Cada RETRY abrió una conexión nueva, con otro puerto local. Después de cada pedido el adq quedó INACTIVO y el job ACKeado.
- **Pedido 25, causa de los RETRY:** la trama del ISKRA es correcta (4621 bytes STX…ETX, BCC `0x6D` coincide, 172 OBIS sin repetir). Pero el modelo ISKRA MT174 tenía `samr.modelos.buffer_size = 1024` en TEST. El buffer circular pisa el STX antes de que llegue el ETX, el extractor nunca arma la trama, el driver entra en RETRY por inactividad y al vencer el plazo usa lo juntado en modo leniente.
- **En PROD ya estaba corregido:** ISKRA MT174 (id 10) y ELGAMA GAMA300 / GAMA300 - 22 (ids 7 y 9) tienen 32768; el resto, 1024. Sergio aplicó en TEST `UPDATE samr.modelos SET buffer_size = 32768 WHERE id IN (7, 9, 10);` y el pedido 26 leyó en 10 s.
- El readout del CLOU 3821482 pesa 131 bytes: el buffer de 1024 de los CLOU no lo afecta. Su BCC según la norma no coincide (`0x48` calculado, `0x4B` recibido); es el comportamiento conocido de CLOU que el driver 2.1.3 ya tolera.

---

## Pendiente o fuera de alcance

- Un medidor mudo reintenta con una conexión nueva cada ~20 s hasta vencer el plazo de la petición, que es la misma duración que antes. Si se quiere un tope por cantidad de reintentos, es otro cambio.
- `lastMessageSentNano` se sigue marcando en el evento asíncrono `onDataSent`. Con el nuevo orden ya no provoca el falso RETRY, así que se dejó igual.
- `RetryState` reconecta aunque el plazo de la petición ya venció: recién el estado siguiente lo detecta y finaliza (pedido 28, conexión de 17:04:26 que abre y cierra en el acto). Es inofensivo; se arregla mirando el plazo antes de `requestReconnect()`.
- `MedidorService` loguea «Datos crudos obtenidos correctamente» también cuando el resultado es NO_RESPONSE. Ya pasaba antes; confunde al leer el log.
- `samr.modelos.buffer_size` se cambió a mano en PROD y TEST quedó desfasado. Conviene una migración Flyway que lo fije por modelo.
