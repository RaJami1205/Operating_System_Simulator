# Guion de la demostración

Reproducible en unos 15 minutos con dos terminales (A y B) de Windows Terminal. Los comandos
completos y más casos están en el README principal (*Cómo probarlo*).

1. **Preparar**
   - Generar el ZIP con `.\mvnw.cmd clean verify` y extraer `target/filesystem.zip` en una
     carpeta nueva.
   - Abrir PowerShell en esa carpeta y ejecutar `. .\setup.ps1`.
2. **Formatear (A)**
   - `java myFileSystem` → `format`.
   - Responder: `demo.fs`, volumen `Demo`, `10`, `512`, contraseña de root dos veces.
   - Revisar la vista previa del layout y confirmar con `S`.
   - Ejecutar `infoFS` e `inspectFS superblock`.
3. **Identidades y árbol (A, root)**
   - `groupadd dev` → `useradd ana --group dev` → `useradd beto`.
   - `ls -R /`, `whoami`, `pwd`.
4. **Permisos (A)**
   - `su ana`:
     - `mkdir docs` → `touch docs/a.txt` → `chmod 75 /user/ana` → `chmod 75 docs`.
     - `chgrp dev docs/a.txt`.
   - `su beto`: `cat /user/ana/docs/a.txt` → *acceso denegado*.
   - `passwd`, luego `su` (vuelve a root).
5. **Editor y lectura (A)**
   - `note /user/ana/docs/a.txt`: escribir dos líneas con `ñ` y un emoji → `Ctrl+X` → `S`.
   - `cat` y `less` del archivo (`q` para salir).
   - `viewFCB /user/ana/docs/a.txt` e `infoFS`.
6. **Links (A)**
   - `ln /user/ana/docs/a.txt /user/ana/atajo` → `ls /user/ana` muestra `atajo -> ...`.
   - `cat /user/ana/atajo` sigue el link; `viewFCB /user/ana/atajo` muestra el FCB del link.
   - `mv /user/ana/docs/a.txt /user/ana/docs/b.txt` → `cat /user/ana/atajo` → *el link apunta a
     un recurso que ya no existe*.
   - Volver a `mv` para dejarlo como estaba.
7. **Segunda terminal (B)**
   - `java myFileSystem demo.fs` → login como `ana` → `pwd` muestra su HOME.
   - El directorio de A no cambia.
8. **Archivos abiertos**
   - B: `less docs/a.txt` (queda abierto).
   - A: `viewFilesOpen` muestra el handle `READ` de ana.
   - A: `note /user/ana/docs/a.txt` → *el recurso está abierto*.
   - A: `rm /user/ana/docs/a.txt` → rechazado.
   - B: `q`. A: `note` ahora abre con `WRITE`.
   - B: `cat docs/a.txt` → *en uso*. A: `Ctrl+X` para cerrar el editor.
9. **Inspección (A, root)**
   - `inspectFS file /user/ana/docs/a.txt`: entrada → FCB → índice → datos → bits del bitmap.
   - `inspectFS block <bloque de datos>`: el texto en hex.
   - `inspectFS bitmap 720 80`, `inspectFS users` (sin sal ni hash), `inspectFS sessions` y
     `inspectFS integrity` (todo OK).
10. **Cierre y persistencia**
    - Cerrar la ventana de B: A sigue funcionando y `viewFilesOpen` vuelve a 0.
    - `exit` en A: `demo.fs.runtime` desaparece.
    - `java myFileSystem demo.fs` → login → `cat /user/ana/docs/a.txt`: todo persiste.
