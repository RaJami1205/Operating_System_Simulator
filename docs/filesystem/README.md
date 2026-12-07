# Virtual File System — Documentación (Proyecto III)

Sistema de archivos virtual en consola sobre un disco binario `.fs`, con usuarios, permisos y
varias terminales conectadas al mismo disco. Es una aplicación independiente del simulador
JavaFX del mismo repositorio (paquete `io.github.rajami1205.filesystem`).

| Documento | Contenido |
|---|---|
| Este archivo | Requisitos, instalación y formas de ejecutarlo |
| [Comandos](../../README.md#️-proyecto-iii--virtual-file-system) | Referencia de los comandos, en el README principal |
| [disco.md](disco.md) | Formato binario del disco, byte por byte |
| [arquitectura.md](arquitectura.md) | Capas, runtime, protocolo IPC y seguridad |
| [pruebas.md](pruebas.md) | Pruebas automáticas, aceptación manual y limitaciones |
| [demo.md](demo.md) | Guion reproducible de la demostración |

## Requisitos

- Java 25 (Eclipse Temurin) en el `PATH`.
- Windows Terminal con PowerShell (terminal principal). CMD y Linux también funcionan.
- Para compilar desde el código: el Maven Wrapper del repositorio (no hace falta instalar Maven).

## Generar la distribución

```powershell
.\mvnw.cmd --batch-mode --no-transfer-progress clean verify
```

Produce `target/filesystem.zip`: el launcher `myFileSystem.class`, las clases del paquete
`filesystem`, `lib/` con JLine, `setup.ps1`, `README.md` y la licencia de JLine. No incluye el
simulador JavaFX, discos ni archivos de runtime.

## Ejecutar desde el ZIP

Extraiga el ZIP, abra PowerShell **en la carpeta extraída** y configure la sesión:

```powershell
. .\setup.ps1
java myFileSystem                  # shell sin disco: format, help, clear, exit
java myFileSystem miDiscoDuro.fs   # monta un disco existente y pide usuario y contraseña
```

`setup.ps1` solo modifica la sesión actual: define `CLASSPATH` y agrega
`--enable-native-access=ALL-UNNAMED` a `JDK_JAVA_OPTIONS` (JLine usa FFM para la consola).

Sin `setup.ps1`:

```powershell
java --enable-native-access=ALL-UNNAMED -cp ".;lib/*" myFileSystem miDiscoDuro.fs   # Windows
java --enable-native-access=ALL-UNNAMED -cp ".:lib/*" myFileSystem miDiscoDuro.fs   # Linux
```

En CMD: `set "CLASSPATH=.;lib/*"` y
`set "JDK_JAVA_OPTIONS=%JDK_JAVA_OPTIONS% --enable-native-access=ALL-UNNAMED"`.

## Reglas de arranque

- Sin argumentos: shell sin disco (`myFS [unmounted]>`). `format` crea un disco nuevo con un
  asistente y entra como root.
- Con un disco existente: lo monta (o se conecta al runtime que ya lo tiene abierto) y pide
  login, con 3 intentos.
- Un disco que no existe es un error; nunca se formatea solo. Más de un argumento es un error
  de uso.
- Varias terminales pueden abrir el mismo disco: cada una tiene su propia sesión. Al salir la
  última, el runtime guarda, borra `<disco>.runtime` y libera el disco.

## Compatibilidad

- **Windows Terminal + PowerShell**: terminal principal; contraseñas ocultas, colores, flechas,
  `Ctrl+X` y `q` en modo raw.
- **Consola de un IDE o entrada redirigida**: JLine usa una terminal básica. La entrada interactiva de contraseñas se cancela si el eco no se puede controlar; `less` y `note` usan su modo por líneas (ver README principal) y no hay colores. En
  Windows, para texto no ASCII con entrada redirigida agregue
  `-Dstdin.encoding=UTF-8 -Dstdout.encoding=UTF-8`.
