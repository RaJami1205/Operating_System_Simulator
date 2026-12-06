# Formato binario del disco `.fs` (versión 1)

El archivo `.fs` es el **único** almacenamiento persistente: no hay JSON, serialización Java ni
carpetas del sistema anfitrión. Tiene longitud fija (no crece). Todos los números del disco son
**Little Endian**; los UUID se guardan en el orden textual de sus octetos.

## Geometría

- Capacidad de 1 MiB a 1 GiB, múltiplo exacto del bloque. Bloque de 512, 1024, 2048 o 4096 B.
- Por defecto: 10 MiB y bloque de 512 B. Sector = 512 B.
- Bloque global `id` empieza en el byte `id × tamañoDeBloque`.

## Regiones, en orden

Cada región ocupa bloques completos:

| Región | Bloques | Contenido |
|---|---|---|
| MBR | 0 | Firma, UUID y tabla de particiones (sin código de arranque) |
| Superbloque | 1 | Geometría, descriptores de regiones, volumen, estado |
| Bitmap | desde 2 | Un bit por bloque global |
| Tabla de usuarios | siguiente | 128 registros × 256 B |
| Tabla de grupos | siguiente | 64 registros × 128 B |
| Tabla de FCB | siguiente | `min(16384, max(128, bytesDelDisco / 4096))` registros × 128 B |
| Área dinámica | resto | Bloques de índice y de datos de archivos, directorios y links |

Ejemplo de 10 MiB con bloque de 512 B (lo que muestra `format` y `inspectFS superblock`):

| Región | Bloques |
|---|---|
| MBR | 0 |
| Superbloque | 1 |
| Bitmap | 2–6 (5) |
| Usuarios | 7–70 (64) |
| Grupos | 71–86 (16) |
| FCB | 87–726 (640, capacidad 2560) |
| Área dinámica | 727–20479 (19753) |

## MBR (bloque 0)

| Bytes | Campo |
|---|---|
| 0–7 | ASCII `OSFSIMG1` |
| 8–11 | Versión `1` (u32) |
| 12–27 | UUID del disco |
| 28–445 | Reservado, ceros |
| 446–461 | Partición 0 (activa) |
| 462–509 | Particiones 1–3, ceros |
| 510–511 | `55 AA` |

Entrada de partición (16 B): `+0` arranque `0x80`, `+1..3` CHS en cero, `+4` tipo `0xDA`,
`+5..7` CHS en cero, `+8` LBA inicial (u32) = `bloque / 512`, `+12` sectores (u32) =
`bytesDelDisco / 512 − LBA inicial`. El resto del bloque 0 es cero.

## Superbloque (bloque 1, cabecera de 256 B)

| Offset | Campo | Tamaño |
|---:|---|---:|
| 0 | ASCII `OSFSVOL1` | 8 |
| 8 / 12 / 16 / 20 | Versión 1 / tamaño de cabecera 256 / tamaño de bloque / asignación 1 = INDEXED | 4 c/u |
| 24 | Bytes del disco | 8 |
| 32 / 36 / 40 / 44 | LBA inicial / sectores / bloques totales / primer bloque asignable | 4 c/u |
| 48 | Bitmap: bloque inicial, cantidad de bloques | 8 |
| 56 / 72 / 88 | Usuarios / grupos / FCB: inicio, bloques, tamaño de registro, capacidad | 16 c/u |
| 104 / 108 | FCB raíz (0) / UID raíz (0) | 4 c/u |
| 112 | UUID (igual al del MBR) | 16 |
| 128 / 130 | Largo del nombre del volumen / nombre UTF-8 (máx. 64 B) | 2 / 64 |
| 200 | Creación, milisegundos Unix (i64) | 8 |
| 208 | Estado: 0 INCOMPLETE, 1 FORMATTED | 4 |

Todo lo demás es cero. `format` escribe primero todo con estado INCOMPLETE, valida el disco
completo y solo entonces cambia el estado a FORMATTED. El montaje rechaza un disco INCOMPLETE.

## Bitmap

Un bit por bloque global, el menos significativo primero: `0` libre, `1` ocupado, reservado o
inexistente. Los bloques de metadatos y los bits de relleno después del último bloque valen 1.
La asignación toma siempre los bloques libres de número más bajo.

## FCB (128 B)

| Offset | Campo | Tamaño |
|---:|---|---:|
| 0 / 1 / 2 | Estado (0 libre, 1 activo) / tipo (1 archivo, 2 directorio, 3 link) / permisos | 1 / 1 / 2 |
| 4 / 8 / 12 / 16 / 20 | ID / UID dueño / GID / FCB padre / primer bloque de índice (−1 si vacío) | 4 c/u |
| 24 | Tamaño lógico | 8 |
| 32 / 40 / 48 | Creación / modificación / acceso (siempre −1: `noatime`) | 8 c/u |
| 56–127 | Reservado, ceros | 72 |

- El ID del FCB es su posición en la tabla. El 0 es siempre la raíz `/`.
- El nombre no está en el FCB: está en la entrada de directorio del padre. La ruta se
  reconstruye subiendo por los padres. Que un archivo esté abierto solo vive en memoria.
- Permisos: `(dueño << 3) | grupo`, dos dígitos octales (por ejemplo `75` = `rwxr-x`).

## Asignación indexada encadenada

Todo contenido (archivo, directorio o destino de un link) usa la misma estructura:

```
FCB.primerÍndice → [IDX1 | siguiente | ref | 0 | dato, dato, dato ...]
                                ↓
                   [IDX1 | −1        | ref | 0 | dato, dato ...]
```

Bloque de índice: `0` ASCII `IDX1`, `4` siguiente índice (i32, −1 = último), `8` cantidad de
referencias (i32), `12` cero, desde `16` los IDs de los bloques de datos (i32).
Referencias por índice = `(bloque − 16) / 4` (124 con bloques de 512 B).

- Bloques de datos = `ceil(tamañoLógico / bloque)`; índices = `ceil(datos / referenciasPorÍndice)`.
- Un contenido vacío no tiene bloques (primer índice −1).
- Al reescribir se reutilizan los bloques existentes, se piden más si crece y se liberan los
  que sobran. Cada bloque ocupado tiene exactamente un dueño; el montaje rechaza huérfanos,
  ciclos y bloques compartidos.

## Entradas de directorio

El contenido de un directorio es una secuencia compacta de entradas:

| Offset | Campo |
|---:|---|
| 0 | FCB hijo (i32) |
| 4 | Largo del nombre (u16) |
| 6 | Cero (u16) |
| 8 | Nombre UTF-8 (1–255 B), con relleno en cero hasta múltiplo de 4 |

No se guardan `.` ni `..`. Los nombres no admiten `/`, `\`, `*`, `?`, ni caracteres de control,
y son únicos dentro del directorio. El destino de un link se guarda como texto (la ruta), no
como un puntero al FCB destino.

## Usuarios (256 B) y grupos (128 B)

Usuario: `0` estado, `1` algoritmo (1 = PBKDF2-HMAC-SHA256), `4` UID, `8` GID primario,
`12` FCB del HOME, `16` iteraciones (600000), `20`/`22` largos de usuario y nombre completo,
`24` usuario (32 B ASCII), `56` nombre completo (128 B UTF-8), `184` sal (16 B), `200` hash
(32 B), `232` creación (i64).

Grupo: `0` estado, `4` GID, `8` largo del nombre, `12` nombre (32 B ASCII), `48` creación (i64).

- El UID/GID es la posición en su tabla. root es UID 0 y grupo 0; `users` es el grupo 1.
- La pertenencia a grupos no se guarda: es el grupo primario más `users` (salvo root).
- Nunca se guarda la contraseña: solo sal aleatoria y hash. `inspectFS` los muestra en cero.

## Árbol inicial

| Ruta | FCB | Dueño:grupo | Permisos |
|---|---:|---|---:|
| `/` | 0 | root:users | 75 |
| `/root` | 1 | root:root | 70 |
| `/user` | 2 | root:users | 75 |
| `/user/<usuario>` | — | usuario:grupo primario | 70 |

Estos directorios y los HOME registrados no se pueden borrar, mover ni cambiar de dueño.
