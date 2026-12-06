# Virtual File System · FS-F12

Con Java 25, extraiga el ZIP y abra PowerShell en la carpeta extraída.

```powershell
. .\setup.ps1
java myFileSystem
java myFileSystem miDiscoDuro.fs
java myFileSystem "discos de clase/mi disco.fs"
```

El setup configura el classpath y añade `--enable-native-access=ALL-UNNAMED` a `JDK_JAVA_OPTIONS` para JLine FFM. Los cambios duran la sesión y se heredan en sus procesos Java. El launcher puede anunciar estas opciones por stderr.

Sin argumentos abre la shell sin disco (`myFS [unmounted]>`), donde están `format`, `help`, `clear` y `exit`. `format` pide archivo, volumen, capacidad, bloque y contraseña de root, muestra el layout y solo crea el disco si se confirma con `S`; al terminar inicia sesión como root. Con un disco existente lo monta y pide usuario y contraseña (3 intentos); un disco inexistente es un error y nunca se formatea. Montado están además `whoami`, `pwd`, `cd`, `su`, `passwd`, `useradd`, `groupadd`, `mkdir`, `touch`, `ls [-R]`, `rm [-R]` (con `*` y `?`), `mv`, `whereis`, `ln`, `chmod`, `chown [-R]`, `chgrp [-R]`, `cat`, `less` (flechas, PgUp/PgDn, Home/End, `q` para salir), `viewFilesOpen`, `note` (edita un archivo existente; `Ctrl+X` y luego `S` guarda, `N` descarta, `Esc` sigue editando), `infoFS` (uso del disco), `viewFCB ruta` (FCB y cadena de índices) e `inspectFS vista` (solo root: `mbr`, `superblock`, `bitmap`, `block`, `fcb`, `file`, `directories`, `users`, `groups`, `sessions`, `runtime`, `integrity`); use `help [comando]` para la sintaxis. La guía completa de comandos y pruebas está en el README del repositorio. Varias terminales pueden abrir el mismo disco con sesiones independientes; al salir la última, el disco se libera.

Las contraseñas solo se ocultan en una terminal real (Windows Terminal, PowerShell, CMD). En la consola de un IDE o con entrada redirigida, JLine usa una terminal básica y lo escrito puede verse; `Ctrl+C` cancela la línea y `Ctrl+D` equivale a `exit`.

Desde la carpeta extraída, en CMD use `set "CLASSPATH=.;lib/*"` y `set "JDK_JAVA_OPTIONS=%JDK_JAVA_OPTIONS% --enable-native-access=ALL-UNNAMED"`. En Linux use `export CLASSPATH=".:lib/*"` y `export JDK_JAVA_OPTIONS="${JDK_JAVA_OPTIONS:+$JDK_JAVA_OPTIONS }--enable-native-access=ALL-UNNAMED"`.

## Compatibilidad registrada

En Windows Terminal con PowerShell y Java 25, la prueba manual de JLine 3.30.6 identificó FFM `NativeWinSysTerminal`, tipo `windows-vtp`. Se observaron color ANSI, UTF-8, entrada de contraseña sin contenido visible, lectura raw de `q` (0x71), `Ctrl+X` (0x18), las cuatro flechas y resize de 223×38 a 223×43. Tanto la salida normal como la excepción intencional devolvieron el control a PowerShell. El estado posterior del eco, del cursor y de los colores no se registró por separado.

El IT comprueba que la JVM auxiliar responde tras la salida normal del cliente. El usuario también reportó una prueba satisfactoria tras cerrar físicamente la terminal inicial, usando la misma ruta del archivo de estado.
