# Arquitectura, runtime y seguridad

## Capas

```
Terminal → Presentation → Application → Model
                              ↑
                        Infrastructure (disco, codecs, contraseñas)
```

| Paquete `io.github.rajami1205.filesystem` | Clases | Responsabilidad |
|---|---|---|
| `presentation` | `FileSystemApplication`, `Shell`, `CommandLine`, `FormatWizard`, `Pager`, `Editor`, `TextBuffer`, `Utf8Stream` | Terminal JLine: leer comandos, pedir datos, dibujar. No toca el disco |
| `application` (cliente) | `RuntimeClient`, `Report` | Encontrar o arrancar el runtime y hablar el protocolo |
| `application` (runtime) | `RuntimeMain`, `RuntimeServer`, `RuntimeWire`, `Discovery`, `Bootstrap` | Proceso dueño del disco: conexiones, sesiones, archivos abiertos |
| `application` (operaciones) | `OperationalFileSystem`, `DirectoryHierarchy`, `IdentityCatalog`, `IndexedStorage`, `FileSystemViews` | Permisos, rutas, transacciones, `infoFS` y `viewFCB` |
| `infrastructure.disk` | `VirtualDisk`, `DiskHeaderCodec`, `IndexedLayout`, `StorageCodec`, `DirectoryCodec`, `IdentityCodec` | Lectura/escritura de bloques y formatos binarios |
| `infrastructure.security` | `Passwords` | PBKDF2 con la criptografía estándar de Java |
| `model.disk`, `model.identity` | `DiskGeometry`, `AllocationBitmap`, `Fcb`, `IndexBlock`, `DirectoryEntry`, `Identity`, `Credential` | Reglas e invariantes sin E/S |

El launcher `myFileSystem` (paquete por defecto) solo llama a `FileSystemApplication`. El
paquete `filesystem` no depende del simulador `osimulator` ni al revés (`FoundationIT` lo
verifica sobre las clases compiladas).

## Un proceso dueño por disco

La terminal nunca abre el `.fs`. El disco lo abre un único proceso Java sin interfaz
(`RuntimeMain`) que:

1. Abre el archivo con un `FileLock` exclusivo del sistema operativo y valida todo el disco.
2. Escucha en `127.0.0.1` con un puerto dinámico.
3. Publica `<disco>.runtime`: protocolo, ruta, UUID del disco, UUID de la instancia, PID,
   puerto y un secreto aleatorio de 32 B. El archivo se crea con permisos solo para el
   usuario dueño y se reemplaza de forma atómica.

Cada terminal (`RuntimeClient`) lee ese archivo y se conecta. Si no existe o está viejo,
arranca un `RuntimeMain` nuevo y lo vuelve a buscar (plazo total 30 s). Si dos terminales
arrancan a la vez, solo una gana el `FileLock`; la otra se conecta a la ganadora.

`format` envía los datos del disco y la contraseña de root al proceso nuevo por su entrada
estándar privada, nunca por argumentos, variables de entorno ni archivos.

Ciclo de vida: `STARTING → INITIALIZING → READY → STOPPING → TERMINATED` (o `FAULTED`).
Si nadie se conecta en 10 s tras arrancar, se detiene. Cuando se desconecta la última terminal
se detiene: termina lo pendiente, borra su `.runtime` y libera el disco. Cerrar la ventana de
una terminal no afecta a las demás.

## Protocolo IPC (OSIP v1)

Cabecera de 20 B en Big Endian: `OSIP`, versión 1 (u16), tipo (u16), ID de petición (i64,
estrictamente creciente) y largo del contenido (i32, máximo 8 MiB). Un solo pedido pendiente
por conexión. Los textos van como u16 + UTF-8 estricto. No se usa serialización de Java; cada
mensaje tiene límites de tamaño que se revisan antes de reservar memoria.

**Handshake mutuo** antes de mandar cualquier contraseña: el cliente y el runtime se demuestran
que conocen el secreto del `.runtime` con HMAC-SHA256 sobre nonces aleatorios de ambos lados,
con prefijos distintos por rol (evita reenvíos y reflejos). Plazo de 10 s.

| Mensajes | Feature | Respuesta |
|---|---|---|
| 1 HELLO, 3 PROOF | F06 | 2 CHALLENGE, 4 OK |
| 10 LOGIN, 12 GET_SESSION, 13 SET_CWD, 14 SWITCH_IDENTITY, 15 EXIT | F06 | 11 SESSION / 4 OK |
| 16 GET_PROFILE, 18 USERADD, 19 GROUPADD, 20 PASSWD | F07 | 17 PROFILE / 4 OK |
| 46 LIST_PAGE | F08 | 47 LIST_ROWS: cursor de sesión y registros completos, presupuesto por página de 64 KiB |
| 48 INSPECT, 49 FCB_PAGE, 50 OFT_REPORT | F12 | 45 REPORT: autorización y redacción antes de serializar |
| 21 MKDIR, 22 TOUCH, 23 LIST, 25 REMOVE, 26 MOVE, 27 WHEREIS | F08 | 4 OK / 24 LISTING / 28 MATCHES |
| 29 LINK, 30 CHMOD, 31 CHOWN, 32 CHGRP | F09 | 4 OK |
| 33 OPEN_READ, 35 READ_RANGE, 37 CLOSE, 38 FILES_OPEN | F10 | 34 OPENED / 36 DATA / 4 OK / 39 OPEN_FILES |
| 40 OPEN_EDIT, 41 SAVE | F11 | 34 OPENED / 4 OK |
| 42 INFO, 43 VIEW_FCB | F12 | 45 REPORT (título y pares campo/valor) |

Error (255): código (u16) y resultado (u8: 0 sin cambios, 1 revertido, 2 indeterminado).
Códigos: 1 autenticación, 2 acceso denegado, 3 protocolo, 4 solicitud inválida, 5 límite de
conexiones, 6 archivo en uso, 7 no completado, 8 runtime deteniéndose, 9 almacenamiento FAULTED,
10 no existe, 11 tipo inválido, 12 ya existe, 13 no vacío, 14 protegido, 15 directorio actual de
una sesión, 16 sin espacio, 17 link colgante, 18 ciclo de links.

Si se pierde la respuesta de una modificación, el cliente informa **resultado desconocido** y
no la repite.

## Sesiones y archivos abiertos

- Cada conexión tiene su sesión: usuario, HOME y directorio actual. El runtime los deduce; el
  cliente nunca envía su UID ni su sesión.
- Estados: `UNAUTHENTICATED → COMMAND ↔ READER (less) / EDITOR (note) → CLOSED`.
- Tabla de archivos abiertos global y volátil: varias lecturas a la vez; una escritura excluye
  todo lo demás (`FILE_IN_USE` inmediato, sin cola de espera, también para root). `rm` rechaza
  recursos abiertos. El handle se ata al FCB: si el archivo se mueve, sigue siendo el mismo.
- Al desconectarse (salida, ventana cerrada o error) se liberan sus handles y su sesión; los
  cambios sin guardar de `note` se pierden.

## Concurrencia y transacciones

- Un `ReentrantLock` justo del runtime serializa admisión, sesiones, archivos abiertos y cada
  operación (resolver, autorizar y usar dentro del mismo bloqueo). Se suelta antes de esperar
  red, entrada humana o el cálculo de contraseñas.
- Cada operación es una transacción: prepara todos los bloques que cambian (máximo 32 MiB),
  los escribe, hace `flush` y recién entonces se considera hecha. Si falla, restaura las copias
  previas. Si la restauración también falla, el disco pasa a `FAULTED` y no acepta más
  operaciones.
- No hay journal: una caída del proceso a mitad de una escritura no se recupera; el siguiente
  montaje valida todo y rechaza un disco inconsistente.

## Seguridad

- **Contraseñas**: PBKDF2-HMAC-SHA256, 600000 iteraciones, sal aleatoria de 16 B por
  contraseña, hash de 32 B, comparación en tiempo constante. Se leen sin eco en terminales
  reales y se limpian de memoria cuando es posible. Nunca se escriben en logs, historial ni
  vistas.
- **Permisos (DAC)**: dos dígitos, dueño y grupo (r=4, w=2, x=1). Si eres el dueño se usa el
  primero (sin caer al grupo); si no, el del grupo si perteneces; si no, nada. root salta los
  permisos, pero no las reglas de integridad, protección, espacio ni archivos abiertos.
- **Recorrido**: cada directorio de la ruta necesita x; listar necesita r+x; crear, borrar o
  renombrar en un directorio necesita w+x.
- **Protegidos**: `/`, `/root`, `/user` y los HOME no se borran, mueven ni cambian de dueño.
- **Alcance**: protege contra otros usuarios del sistema virtual. No cifra el disco ni protege
  contra un administrador del equipo: el tráfico local no está cifrado y el `.fs` se puede leer
  con permisos del sistema operativo.
