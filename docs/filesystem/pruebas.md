# Pruebas y limitaciones

## Cómo correrlas

```powershell
.\mvnw.cmd --batch-mode --no-transfer-progress clean verify                  # todo: unitarias + JVMs reales
.\mvnw.cmd "-Dtest=RuntimeServerTest,OperationalFileSystemTest" test         # algunas unitarias
.\mvnw.cmd --batch-mode --no-transfer-progress "-Dit.test=RuntimeIT" verify  # procesos reales
```

- Surefire ejecuta las clases `*Test` (en el mismo proceso).
- Failsafe ejecuta las `*IT`: arrancan JVMs separadas, usan la distribución extraída del ZIP,
  puertos dinámicos y discos temporales.
- CI: en cada Pull Request hacia `dev` y `main` corren `Maven Build & Test` (Ubuntu) y
  `Windows compatibility` (Windows), ambos con Temurin 25.

## Suites del sistema de archivos

| Suite | Qué cubre |
|---|---|
| `DiskLayoutTest`, `DiskHeaderCodecTest`, `VirtualDiskTest` | Geometría, bytes exactos del MBR y superbloque, imágenes inválidas, bloqueo |
| `StorageCodecTest`, `IndexedStorageTest` | FCB e índices byte a byte, asignación, reutilización, contabilidad, transacciones, rollback y FAULTED |
| `DirectoryCodecTest`, `DirectoryHierarchyTest` | Entradas UTF-8, rutas, `.`/`..`, límites de 4096 B, árbol inválido |
| `IdentityCodecTest`, `OperationalFileSystemTest` | Usuarios/grupos byte a byte, PBKDF2, format/mount, permisos, comandos de recursos, links, recursión |
| `RuntimeWireTest`, `RuntimeServerTest` | Protocolo byte a byte, handshake, límites, sesiones, archivos abiertos, editor, inspección y redacción |
| `CommandLineTest`, `PagerTest`, `EditorTest`, `ReportViewTest` | Parser con comillas, `less`, `note` (teclas simuladas y modo por líneas), dibujo en 3 anchos |
| `RuntimeIT` | JVMs reales: arranques en competencia, varias terminales, independencia del primer cliente, editor, reapertura |
| `FoundationIT`, `DiskLockIT`, `ProcessProbeIT` | Contenido exacto del ZIP, aislamiento de paquetes, launcher, bloqueo entre procesos |

## Resultados

| Momento | Pruebas | Resultado |
|---|---:|---|
| Proyecto II (base) | 1289 | BUILD SUCCESS |
| FS-F06 (runtime) | 1418 | BUILD SUCCESS |
| FS-F11 (editor) | 1450 (1426 + 24) | BUILD SUCCESS |
| FS-F12 (visualización) | 1454 (1430 + 24) | BUILD SUCCESS, 0 fallos, 0 omitidas |

## Prueba de humo desde el ZIP

Desde el ZIP recién extraído, con la entrada redirigida, se probaron:
- `format`, `useradd`, `mkdir`, `chmod`, `touch`, `ls -R`, `note`, `cat`, `less`, `ln`, `chown`.
- `whereis`, `mv`, `viewFilesOpen`, `infoFS`, `viewFCB` y las 12 vistas de `inspectFS`.
- `su`, `cd`, `pwd`, `passwd`, `rm` y `rm -R`, `clear` y `exit`.
- Después: volver a montar con login (incluido un intento fallido) y verificar que los datos
  persisten y que el archivo `.runtime` desaparece al salir.

## Aceptación manual (terminal real)

Las pruebas automáticas usan terminales simuladas. En Windows Terminal hay que comprobar a mano:
- Contraseñas sin eco, colores, teclas de `less` y `note`.
- Cerrar ventanas con archivos abiertos.
- Varias terminales a la vez.

El paso a paso está en el README principal (sección *Cómo probarlo*, pasos 1–29) y el guion
corto en [demo.md](demo.md).

## Limitaciones conocidas

- **Sin recuperación ante caídas**: no hay journal. Si el proceso muere a mitad de una
  escritura, el siguiente montaje valida y puede rechazar el disco.
- **Terminal básica** (consola de IDE, entrada redirigida): las contraseñas se ven, `less` y
  `note` funcionan por líneas y no hay colores. En Windows, el texto no ASCII redirigido
  necesita `-Dstdin.encoding=UTF-8 -Dstdout.encoding=UTF-8`.
- `less` y `note` aplican un cambio de tamaño de la ventana al presionar la siguiente tecla.
- En `note`, `Esc` espera unos 100 ms; teclas de función (F1–F12) pueden insertar parte de su
  secuencia; con caracteres de ancho doble (chino, japonés) el cursor depende de la terminal.
- `note` edita hasta 1 MiB; `cat`/`less` leen en trozos de 64 KiB.
- `inspectFS fcb` y `directories` se cortan (con aviso) si la respuesta superara 8 MiB.
- Las contraseñas leídas por JLine pasan por un `String` que no se puede borrar de memoria.
- Las fechas se muestran en la zona horaria del equipo del runtime.
- No implementado por alcance: hard links, links a directorios, `mkdir -p`, borrar cuentas,
  ACL, cifrado, varias particiones, scripts o tuberías en la shell.
