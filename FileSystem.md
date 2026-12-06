<div align="center">

# 🗂️ Virtual File System

### Proyecto III · Operating System Simulator

**Sistema de archivos virtual, persistente, multiusuario y multicliente en terminal**

Una aplicación educativa desarrollada en **Java 25 + JLine** para explorar la administración
real de bloques, Indexed Allocation, File Control Blocks, jerarquías de directorios,
permisos, sesiones concurrentes y persistencia sobre un Virtual Disk binario.

![Java 25](https://img.shields.io/badge/JAVA-25-2F80ED?style=for-the-badge&logo=openjdk&logoColor=white)
![JLine](https://img.shields.io/badge/JLINE-3.30.6-00B4D8?style=for-the-badge)
![Maven](https://img.shields.io/badge/MAVEN-WRAPPER-C71A36?style=for-the-badge&logo=apachemaven&logoColor=white)
![JUnit 5](https://img.shields.io/badge/JUNIT%205-TESTING-25A162?style=for-the-badge&logo=junit5&logoColor=white)
![GitHub Actions](https://img.shields.io/badge/GITHUB_ACTIONS-CI-2088FF?style=for-the-badge&logo=githubactions&logoColor=white)

![Allocation](https://img.shields.io/badge/Allocation-Indexed-805AD5?style=flat-square)
![Storage](https://img.shields.io/badge/Storage-Binary%20.fs-0D9488?style=flat-square)
![Roadmap](https://img.shields.io/badge/Roadmap-13%2F13%20implementadas-238636?style=flat-square)
![Tests](https://img.shields.io/badge/Local%20baseline-1458%20tests%20PASS-238636?style=flat-square)

[Operating System Simulator](README.md) · [Documentación técnica](docs/filesystem/README.md) · [Guion de demostración](docs/filesystem/demo.md)

</div>

---

## Contenido

- [Información académica](#información-académica)
- [Descripción y alcance](#descripción-y-alcance)
- [Características principales](#características-principales)
- [Arquitectura de software](#arquitectura-de-software)
- [Virtual Disk y Binary Layout](#virtual-disk-y-binary-layout)
- [Indexed Allocation y FCB](#indexed-allocation-y-fcb)
- [Jerarquía, identidad y seguridad](#jerarquía-identidad-y-seguridad)
- [Runtime, IPC y concurrencia](#runtime-ipc-y-concurrencia)
- [CLI y experiencia de usuario](#cli-y-experiencia-de-usuario)
- [Tecnologías y requisitos](#tecnologías-y-requisitos)
- [Instalación y ejecución](#instalación-y-ejecución)
- [Primer uso y demostración](#primer-uso-y-demostración)
- [Referencia de comandos](#referencia-de-comandos)
- [Reader y Text Editor](#reader-y-text-editor)
- [Inspección del File System](#inspección-del-file-system)
- [Roadmap y objetivos alcanzados](#roadmap-y-objetivos-alcanzados)
- [Testing y validación](#testing-y-validación)
- [GitFlow y Continuous Integration](#gitflow-y-continuous-integration)
- [Decisiones y limitaciones](#decisiones-y-limitaciones)
- [Documentación complementaria](#documentación-complementaria)

---

## Información académica

| Información | Detalle |
|---|---|
| **Institución** | Tecnológico de Costa Rica |
| **Curso** | Principios de Sistemas Operativos |
| **Proyecto** | III — Virtual File System |
| **Estudiantes** | Raúl Alfaro Rodríguez · Diego Araya Ureña |
| **Lenguaje** | Java 25 |
| **Interfaz** | CLI/TUI en terminal nativa |
| **Estrategia de almacenamiento** | Chained Indexed Allocation |
| **Estado** | Desarrollo funcional completado e integrado en `dev`; 13 Features implementadas |

> [!NOTE]
> El Proyecto III comparte repositorio y configuración Maven con los Proyectos I y II,
> pero es una aplicación independiente del simulador de CPU y memoria. No utiliza JavaFX
> para su interfaz ni depende de las estructuras internas de `osimulator`.

## Descripción y alcance

Virtual File System permite crear, formatear y montar discos virtuales representados por
archivos binarios `.fs`. El usuario interactúa mediante comandos de terminal semejantes a
los de un sistema de archivos convencional, mientras la aplicación administra sus propias
estructuras persistentes, permisos, recursos abiertos y sesiones.

El objetivo académico no consiste únicamente en simular una lista de archivos: consiste en
**representar cómo se organizan, asignan, protegen y recuperan los datos dentro de un disco**,
con información verificable desde la propia consola.

```text
Crear o montar un Virtual Disk (.fs)
                 │
                 ▼
        Format / Authentication
                 │
                 ▼
      Session + Command Execution
                 │
                 ▼
        Directory Entry → FCB
                 │
                 ▼
       Index Blocks → Data Blocks
                 │
                 ▼
     Allocation Bitmap + Persistence
```

Los archivos y directorios virtuales residen dentro de la imagen `.fs`, no en carpetas
independientes del sistema anfitrión. El programa sí utiliza el filesystem anfitrión para
almacenar la imagen y los metadatos transitorios de discovery del Runtime.

## Características principales

| Componente | Funcionalidad |
|---|---|
| **Virtual Disk** | Capacidad y Block Size configurables; MBR, Superblock, bitmap y tablas binarias. |
| **Storage Management** | Asignación indexada encadenada, reutilización de bloques, FCB y contabilidad física. |
| **Directory Management** | Árbol jerárquico, rutas absolutas y relativas, creación, búsqueda, movimiento y eliminación recursiva. |
| **Identity & Security** | Usuarios, grupos, HOME, autenticación y permisos Owner/Group. |
| **Symbolic Links** | Referencias a archivos, resolución de enlaces relativos y absolutos, detección de ciclos y enlaces colgantes. |
| **Multi-client Runtime** | Una autoridad operacional por disco físico; varias terminales con sesiones independientes. |
| **Open File Table** | Multiple Readers / Single Writer; protección frente a accesos incompatibles y eliminación de recursos abiertos. |
| **Interactive Tools** | Shell, Format Wizard, `cat`, `less` y editor `note` con guardado y descarte. |
| **Inspection** | `infoFS`, `viewFCB`, `viewFilesOpen` e `inspectFS` para visualizar información real del disco y del Runtime. |
| **Persistence** | Conservación de archivos, directorios, identidades y permisos al cerrar y remontar la imagen. |

---

## Arquitectura de software

### Layered Architecture

El código del Proyecto III se organiza en cuatro paquetes principales bajo
`io.github.rajami1205.filesystem`:

```mermaid
flowchart TD
    L[myFileSystem / Launcher] --> P[Presentation: Shell, Parser, Editor, Pager]
    P --> C[Application: RuntimeClient]
    C -->|IPC local autenticado| R[Application: RuntimeServer y RuntimeMain]
    R --> O[OperationalFileSystem]
    O --> S[IndexedStorage y DirectoryHierarchy]
    O --> M[Model: FCB, identidad, geometría y permisos]
    S --> I[Infrastructure: Binary Codecs e IndexedLayout]
    I --> D[(Virtual Disk .fs)]
```

*Diagrama conceptual del flujo de ejecución; no representa cada dependencia Java individual.*

| Layer | Responsabilidad |
|---|---|
| `presentation` | Interacción JLine, comandos, prompts, ayuda, Format Wizard, renderizado, reader y editor. |
| `application` | Coordinación de operaciones, autorización, sesiones, transporte IPC, OFT, storage y reportes. |
| `model` | Estructuras y contratos del dominio: geometría, FCB, identidad, permisos y otros datos del File System. |
| `infrastructure` | Representaciones binarias, codecs y mecanismos de layout y acceso a bloques. |

El cliente de terminal solicita operaciones a través de `RuntimeClient`. La autoridad de
almacenamiento permanece en el Runtime, que valida y ejecuta las operaciones sobre el disco
abierto. No se delega la seguridad a comprobaciones exclusivamente visuales de la CLI.

### Estructura del repositorio

```text
Operating_System_Simulator/
├── .github/workflows/          # Continuous Integration
├── docs/
│   └── filesystem/            # Documentación técnica y demostración
├── src/
│   ├── assembly/               # Thin Distribution
│   ├── main/java/
│   │   ├── myFileSystem.java   # Launcher del Proyecto III
│   │   └── io/github/rajami1205/
│   │       ├── filesystem/     # Proyecto III
│   │       │   ├── application/
│   │       │   ├── infrastructure/
│   │       │   ├── model/
│   │       │   └── presentation/
│   │       └── osimulator/     # Proyectos I y II (independientes)
│   └── test/java/              # Unit Tests e Integration Tests
├── FileSystem.md
├── README.md                   # Operating System Simulator
├── pom.xml
├── mvnw
└── mvnw.cmd
```

### Principios de diseño

- **Separation of Concerns**, Encapsulation, High Cohesion y Low Coupling.
- SOLID pragmático, KISS y YAGNI: reutilización de las autoridades existentes sin duplicar subsistemas.
- Defensive Programming, validación de formatos, límites de capacidad y tipos explícitos.
- Server-side Authorization: el Runtime verifica la identidad y permisos antes de operar.
- Coordinación de operaciones con prevalidación, commit, rollback y manejo explícito de resultados inciertos.
- Snapshots acotados, separación entre datos y presentación, y pruebas deterministas para condiciones de concurrencia.
- Documentación interna en español mediante encabezados de archivo y Javadoc, conservando la terminología técnica en inglés.

### Decisiones arquitectónicas (D01–D06)

| ID | Decisión | Resultado |
|---|---|---|
| D01 | Virtual Disk & Binary Layout | Imagen `.fs` v1, regiones explícitas y representación Little Endian. |
| D02 | Block & File Management | Bitmap global, FCB y Chained Indexed Allocation con transacciones. |
| D03 | Directory & Security | Jerarquía, identidades, permisos DAC Owner/Group y enlaces simbólicos. |
| D04 | Runtime & Concurrency | JVM central por disco, FileLock, IPC autenticado, sesiones y OFT. |
| D05 | Commands & Presentation | CLI/TUI nativa, JLine, comandos registrados, editor e inspección. |
| D06 | Build, Distribution & Testing | Maven único, ZIP independiente, Java 25 y pruebas automatizadas. |

---

## Virtual Disk y Binary Layout

### Configuración del disco

| Parámetro | Valor admitido |
|---|---|
| Archivo | `.fs` binario |
| Capacidad | 1 MiB a 1 GiB (1–1024 MiB) |
| Capacidad por defecto | 10 MiB |
| Sector lógico | 512 B |
| Block Size | 512, 1024, 2048 o 4096 B (default: 512 B) |
| Particiones | Una partición educativa |
| Allocation Strategy | INDEXED |
| Binary Format | Versión 1, Little Endian; texto UTF-8 |
| Identidad | Disk UUID |

```text
┌────────────────────────────────────┐
│ MBR                 Block 0        │
├────────────────────────────────────┤
│ Superblock          Block 1        │
├────────────────────────────────────┤
│ Allocation Bitmap                  │
├────────────────────────────────────┤
│ User Table                         │
├────────────────────────────────────┤
│ Group Table                        │
├────────────────────────────────────┤
│ File Control Block Table           │
├────────────────────────────────────┤
│ Dynamic Blocks                     │
│   Index / Directory / File / Link  │
│   Free Blocks                      │
└────────────────────────────────────┘
```

### Estructuras persistentes

- **MBR:** magic `OSFSIMG1`, versión, UUID, entrada de partición y firma `55 AA`.
- **Superblock:** magic `OSFSVOL1`, geometría, estrategia de asignación, regiones, volumen y estado de formato.
- **Allocation Bitmap:** un bit por bloque global; `0` libre y `1` ocupado. Los bloques reservados permanecen marcados como ocupados.
- **User / Group Tables:** 128 registros de usuario de 256 B y 64 registros de grupo de 128 B.
- **FCB Table:** registros de 128 B, con capacidad dependiente de la geometría (128–16 384 registros).
- **Dynamic Region:** bloques utilizados por índices y contenido de directorios, archivos y symbolic links.

El formateo crea una imagen nueva sin sobrescribir archivos existentes. El estado inicial es
`INCOMPLETE`; solo se publica `FORMATTED` al completar y validar las estructuras iniciales.
Un fallo de formato no implica que sea seguro reutilizar o borrar automáticamente una imagen residual.

<details>
<summary><strong>Ejemplo verificado: layout de 10 MiB con bloques de 512 B</strong></summary>

| Región | Bloques globales | Cantidad |
|---|---:|---:|
| MBR | 0 | 1 |
| Superblock | 1 | 1 |
| Bitmap | 2–6 | 5 |
| Users | 7–70 | 64 |
| Groups | 71–86 | 16 |
| FCB | 87–726 | 640 |
| Dynamic Region | 727–20 479 | 19 753 |
| **Total** | **0–20 479** | **20 480** |

Capacidad FCB: **2560**. Una vez creado el árbol inicial, `infoFS` reportó 729 bloques
ocupados (727 reservados, un índice y un bloque de directorio) y 19 751 libres.

```text
729 × 512 =    373 248 B utilizados
19751 × 512 = 10 112 512 B disponibles
             10 485 760 B totales
```

</details>

## Indexed Allocation y FCB

Cada recurso activo posee un **File Control Block (FCB)** que identifica su tipo,
propietario, grupo, permisos, padre, tamaño lógico, timestamps y primer Index Block.
Los nombres se conservan en las entradas de directorio, no como identidad física del FCB.

```mermaid
flowchart LR
    E[Directory Entry] --> F[FCB]
    F --> I1[Index Block 1]
    I1 --> D1[Data Block A]
    I1 --> D2[Data Block B]
    I1 -->|next| I2[Index Block 2]
    I2 --> D3[Data Block C]
```

Los índices utilizan una cabecera de 16 B y referencias de bloque de 4 B. Cuando un índice
no tiene capacidad suficiente, se encadena otro. Con un Block Size de 512 B, cada índice
admite hasta 124 referencias de datos. Un recurso vacío no requiere índices ni Data Blocks.

La dirección física de un bloque global se calcula como `blockId × blockSize`.

### Contabilidad de almacenamiento

```text
B = tamaño de bloque
S = tamaño lógico del recurso
R = (B - 16) / 4                 # referencias por Index Block
D = ceil(S / B)                  # Data Blocks
I = ceil(D / R)                  # Index Blocks

Allocated Bytes       = (D + I) × B
Index Overhead        = I × B
Internal Fragmentation = D × B - S
```

**Ejemplo de aceptación manual:** archivo de 30 B, bloque de 512 B, FCB 5.

| Concepto | Resultado |
|---|---:|
| Index Block | 735 |
| Data Block | 736 |
| Tamaño lógico | 30 B |
| Index Overhead | 512 B |
| Internal Fragmentation | 482 B |
| **Espacio asignado** | **1024 B** |

`viewFCB` permite comprobar estas relaciones directamente sobre el disco.

### Consistencia transaccional

Las operaciones persistentes reutilizan la autoridad de almacenamiento y sus transacciones.
El reemplazo de contenido conserva la identidad del FCB, reutiliza bloques cuando es posible,
reserva los adicionales y libera los que ya no se necesitan. Existe un presupuesto de staging
transaccional de 32 MiB; no se divide silenciosamente una operación atómica para eludirlo.

Ante fallos recuperables se restaura el estado anterior mediante rollback. Si la restauración
falla y no puede garantizarse el estado persistente, se aplica la semántica `FAULTED` y se
impiden operaciones normales. Esto no equivale a un Journal ni a recuperación tras pérdida de energía.

---

## Jerarquía, identidad y seguridad

### Directorios y rutas

```text
/                         FCB 0 · root:users · 75
├── root/                 FCB 1 · root:root  · 70
└── user/                 FCB 2 · root:users · 75
    ├── ana/              HOME de ana (ejemplo)
    └── beto/             HOME de beto (ejemplo)
```

El formato crea los tres directorios iniciales. Los HOME de usuarios ordinarios se crean
al registrar cada identidad. Se admiten rutas absolutas, relativas, `.` y `..`, nombres
Unicode y espacios entre comillas. El máximo es 255 bytes UTF-8 por nombre y 4096 por ruta.

Los directorios `/`, `/root`, `/user` y los HOME tienen protección frente a eliminación,
movimiento, renombrado y cambios de propietario. Sus modos pueden modificarse según DAC;
los grupos de las tres estructuras iniciales permanecen protegidos.

### Modelo de permisos

El File System usa **Discretionary Access Control (DAC)** con dos dígitos octales:
Owner y Group. No existe una tercera categoría `others`.

| Bit | Permiso | Archivo | Directorio |
|---|---|---|---|
| 4 | Read (`r`) | Leer contenido | Listar entradas |
| 2 | Write (`w`) | Modificar contenido | Modificar entradas (junto con `x`) |
| 1 | Execute (`x`) | Bit de metadata; no ejecuta archivos | Atravesar la ruta |

| Modo | Representación | Uso habitual |
|---|---|---|
| `60` | `rw----` | Archivo privado del dueño |
| `64` | `rw-r--` | Archivo legible por el grupo |
| `70` | `rwx---` | Directorio privado / HOME |
| `75` | `rwxr-x` | Directorio compartido para lectura y traversal |
| `77` | `rwxrwx` | Modo informativo del symbolic link |

Si el usuario es propietario, se aplica el primer dígito. Si no lo es, se evalúa su
pertenencia al grupo correspondiente. Los usuarios ordinarios pertenecen a su grupo
primario y a `users`. El usuario root tiene privilegios sobre DAC, pero **no puede
ignorar las restricciones de integridad, los recursos protegidos ni los conflictos OFT**.

### Autenticación y protección de datos

- Identidades persistentes con UID, GID, nombre completo y HOME.
- Password hashing PBKDF2-HMAC-SHA256, 600 000 iteraciones, salt aleatorio de 16 B y hash de 32 B.
- Entrada de contraseñas enmascarada o sin eco; si la consola interactiva no permite una entrada segura, se cancela antes de leer el secreto.
- Credenciales excluidas de la historia de comandos, argumentos de proceso y reportes.
- Autorización y revalidación en servidor, incluida la autorización sobre rutas y recursos abiertos.
- `inspectFS` restringido a root, con redacción de información sensible incluso en vistas de bloques.

### Symbolic Links

`ln` crea un recurso con su propio FCB que referencia un archivo regular mediante una ruta.
Un target relativo se interpreta desde el directorio del enlace. El enlace puede quedar
colgante si se elimina o renombra el destino, y volver a resolver si se restaura esa ruta.

- `cat`, `less`, `note` y `chmod` siguen el enlace final.
- `ls`, `rm`, `mv`, `whereis`, `chown`, `chgrp` y `viewFCB` operan sobre el enlace final como recurso propio.
- No se navega con `cd` a través de enlaces hacia directorios. No se implementan Hard Links.
- Se detectan ciclos y se limita la expansión a 40 enlaces. Los permisos se comprueban sobre la ruta y el destino real.

---

## Runtime, IPC y concurrencia

Una misma imagen activa posee un único Runtime operacional. Cada terminal utiliza su
propia JVM cliente, pero todas las operaciones persistentes sobre ese disco se coordinan
en el mismo proceso servidor.

```mermaid
flowchart TD
    A[Terminal A: root] -->|OSIP| R
    B[Terminal B: ana] -->|OSIP| R
    C[Terminal C: beto] -->|OSIP| R
    R[Runtime JVM: 127.0.0.1] --> S[Sessions y Open File Table]
    S --> O[OperationalFileSystem]
    O -->|Exclusive FileLock| D[(Virtual Disk .fs)]
    R -. discovery .-> T[Sidecar .fs.runtime]
```

### IPC y Runtime Lifecycle

| Mecanismo | Función |
|---|---|
| **FileLock** | Exclusión del owner por disco físico durante su vida operacional. |
| **OSRT v1** | Discovery Sidecar protegido, con identidad del disco, instancia y endpoint local. |
| **OSIP v1** | Frames binarios Big Endian, validación de mensajes, request IDs y respuestas correlacionadas. |
| **Mutual HMAC-SHA256** | Challenge-Response con nonces para autenticar ambos endpoints antes de transmitir credenciales. |
| **OSFB / OSFR** | Bootstrap privado del formato, sin contraseñas en argumentos ni archivos temporales. |
| **Coordination** | ReentrantLock justo, sesiones vinculadas a la conexión y preparación de respuestas fuera del I/O de red. |
| **Admission Control** | Hasta 32 conexiones admitidas por Runtime, incluidos handshakes pendientes. |

El Runtime escucha en `127.0.0.1`. Tiene un deadline de adquisición de 30 segundos y un
handshake de hasta 10 segundos. La gracia inicial de 10 segundos permite que se conecte
el primer cliente. Una vez admitidos clientes, la última desconexión activa el cierre
controlado, elimina el sidecar propio y libera el disco.

El formato utiliza una Reader JVM transitoria para desacoplar la lectura del acuse de
los Process Streams. El registro interno conserva hasta 32 reservas por JVM cliente
para readers pendientes o cuya terminación no se ha confirmado. Abandonar la espera no
autoriza terminar el Runtime candidato ni interrumpir su transacción.

### Open File Table (OFT)

La OFT es global al Runtime y volátil; no se guardan flags de apertura en el disco.
Cada handle se vincula a una sesión y a la identidad FCB del recurso.

| Estado del archivo | Nuevo READ | Nuevo WRITE | `rm` |
|---|:---:|:---:|:---:|
| Sin aperturas | Permitido* | Permitido* | Permitido* |
| Uno o más READ | Permitido* | Rechazado | Rechazado |
| WRITE exclusivo | Rechazado | Rechazado | Rechazado |

\* Sujeto a DAC y a las demás reglas del File System.

`cat` adquiere READ durante la lectura; `less` lo mantiene hasta `q` o el cierre de la
sesión; `note` adquiere WRITE exclusivo durante la edición. El conteo global de
`viewFilesOpen` representa FCB distintos: dos lectores del mismo archivo cuentan como uno.
Root puede consultar además el detalle de cada apertura. `mv` conserva la identidad del
recurso abierto. La desconexión libera los handles de la sesión correspondiente.

---

## CLI y experiencia de usuario

JLine permite interacción nativa mediante una Shell con prompts, historia, colores ANSI,
lectura por teclado y modos interactivos. Command Parser, Registry y Dispatcher separan
la entrada del usuario de la ejecución de operaciones autorizadas.

```text
myFS [unmounted]>       Shell sin disco
root@FinalFS:/root#      Sesión root
ana@FinalFS:/user/ana$   Sesión ordinaria
```

Los listados conservan una estructura jerárquica, distinguen tipos de recursos y se adaptan
al ancho disponible: **Compact** (< 80 columnas), **Standard** (80–119) y **Wide** (≥ 120).
Los resultados extensos se transportan por páginas acotadas; los listados utilizan un
presupuesto de 64 KiB de payload por página, manteniendo el límite OSIP de 8 MiB.
Las continuaciones obsoletas se rechazan ante cambios relevantes de jerarquía o permisos.

---

## Tecnologías y requisitos

| Tecnología / herramienta | Uso |
|---|---|
| **Java 25 / Eclipse Temurin** | Lenguaje principal, NIO, ProcessBuilder, concurrencia y criptografía. |
| **JLine 3.30.6** | Terminal nativa, LineReader, input seguro, ANSI y herramientas interactivas. |
| **Maven Wrapper** | Dependencias, compilación, verificación y distribución reproducible. |
| **JUnit 5** | Unit Tests y pruebas de contratos. |
| **Surefire / Failsafe** | Ejecución de suites unitarias y de integración. |
| **Git / GitHub** | Version control, branches y Pull Requests. |
| **GitHub Actions** | Continuous Integration en Ubuntu y Windows. |
| **IntelliJ IDEA** | Entorno de desarrollo utilizado durante el proyecto. |

### Requisitos para ejecutar

- JDK **25**, preferiblemente Eclipse Temurin, accesible mediante `java`.
- Terminal con soporte de entrada interactiva y control del eco (se recomienda Windows Terminal con PowerShell).
- Permiso de escritura en el directorio donde se almacenarán las imágenes `.fs` y sus sidecars.
- TCP loopback disponible para la comunicación entre JVM.

Para construir desde el código fuente también se requiere Git y acceso a las dependencias Maven
(si no están en caché). **No es necesario instalar Maven globalmente, JLine manualmente, una
base de datos, JavaFX para ejecutar el File System ni un servidor externo**. El ZIP incorpora
las clases y JARs necesarios para esta aplicación; JavaFX permanece como dependencia del otro proyecto.

Windows Terminal es el entorno de aceptación manual acreditado. Se incluyen instrucciones
para CMD y Linux; su experiencia interactiva completa depende de las capacidades de la terminal.

## Instalación y ejecución

### 1. Clonar el repositorio

```powershell
git clone https://github.com/RaJami1205/Operating_System_Simulator.git
cd Operating_System_Simulator
java --version
```

> [!IMPORTANT]
> Utiliza una branch que contenga el Proyecto III. Durante el cierre documental, el desarrollo
> funcional está integrado en `dev`; si `main` todavía no contiene el release, ejecuta
> `git switch dev` antes de construir. Una vez publicado el release, basta la branch estable.

### 2. Compilar, probar y generar la distribución

**Windows — PowerShell:**

```powershell
.\mvnw.cmd --batch-mode --no-transfer-progress clean verify
```

**Linux:**

```bash
./mvnw --batch-mode --no-transfer-progress clean verify
```

El artefacto generado es `target/filesystem.zip`. Se trata de una **Thin Distribution**:
contiene las clases compiladas, el launcher, los JARs de JLine en `lib/`, su licencia,
instrucciones de ejecución y el script `setup.ps1`.

### 3. Extraer la distribución fuera del repositorio

**Windows:**

```powershell
$dist = Join-Path $env:USERPROFILE "FileSystem_Demo"
Expand-Archive -Path .\target\filesystem.zip -DestinationPath $dist
Set-Location $dist
```

Elige una carpeta nueva para la primera extracción. Desde este directorio deben verse
`myFileSystem.class`, `lib/` y `setup.ps1`. No se necesita ejecutar Maven desde el ZIP.

**Linux:**

```bash
mkdir -p "$HOME/FileSystem_Demo"
unzip target/filesystem.zip -d "$HOME/FileSystem_Demo"
cd "$HOME/FileSystem_Demo"
```

`unzip` es una utilidad de extracción, no una dependencia del Runtime; puede utilizarse
cualquier extractor de ZIP equivalente.

### 4. Arrancar la aplicación

#### PowerShell (recomendado)

```powershell
. .\setup.ps1
java myFileSystem
```

El primer comando carga el script en la sesión actual, configurando `CLASSPATH` y Native
Access para JLine. Para abrir una imagen existente:

```powershell
java myFileSystem miDiscoDuro.fs
```

Si se abre una segunda terminal, vuelve a ejecutar `setup.ps1` desde la carpeta extraída.

<details>
<summary><strong>Alternativas: PowerShell sin script, CMD y Linux</strong></summary>

**PowerShell sin script:**

```powershell
java --enable-native-access=ALL-UNNAMED -cp ".;lib/*" myFileSystem
java --enable-native-access=ALL-UNNAMED -cp ".;lib/*" myFileSystem miDiscoDuro.fs
```

**CMD:**

```bat
set "CLASSPATH=.;lib/*"
set "JDK_JAVA_OPTIONS=%JDK_JAVA_OPTIONS% --enable-native-access=ALL-UNNAMED"
java myFileSystem
```

**Linux:**

```bash
export CLASSPATH=".:lib/*"
export JDK_JAVA_OPTIONS="${JDK_JAVA_OPTIONS:+$JDK_JAVA_OPTIONS }--enable-native-access=ALL-UNNAMED"
java myFileSystem
```

En CMD y Linux también se monta un disco existente con `java myFileSystem miDiscoDuro.fs`.
La configuración se mantiene en la sesión de terminal, no requiere privilegios de administrador.

</details>

| Invocación | Comportamiento |
|---|---|
| `java myFileSystem` | Shell sin disco: `format`, `help`, `clear`, `exit`. |
| `java myFileSystem miDiscoDuro.fs` | Monta la imagen existente y solicita autenticación. |
| `java myFileSystem "discos de clase/mi disco.fs"` | Monta una imagen con espacios en la ruta. |
| Ruta inexistente | Error; no se crea ni formatea implícitamente. |

> [!TIP]
> Si cierras la terminal o sales accidentalmente, no vuelvas a ejecutar `format` sobre la
> imagen. Monta el mismo archivo con `java myFileSystem nombre.fs` e inicia sesión.
> Conserva los discos de trabajo fuera del repositorio y nunca publiques sus sidecars `.fs.runtime`.

---

## Primer uso y demostración

### Formatear un Virtual Disk

Desde la Shell sin disco, escribe `format`. El wizard solicita el nombre de archivo,
volumen, capacidad, Block Size y contraseña inicial de root, muestra el layout y solicita
confirmación.

```text
myFS [unmounted]> format
Archivo del disco: miDiscoDuro.fs
Nombre del volumen: FinalFS
Capacidad en MiB (1-1024) [10]: 10
Tamaño de bloque (512/1024/2048/4096) [512]: 512
Asignación: INDEXED
Contraseña de root: ***
Confirmar contraseña: ***

Vista previa del layout ...
¿Formatear? (S/N): S
Disco formateado. Sesión iniciada como root.
root@FinalFS:/root#
```

Utiliza una contraseña de prueba elegida por ti. `N` cancela antes de crear el disco;
el wizard tampoco acepta una ruta de imagen ya existente.

### Crear y guardar un archivo

```text
mkdir documentos
cd documentos
touch prueba.txt
note prueba.txt
```

Escribe texto, incluyendo caracteres UTF-8 como `á`, `ñ` o `😀`. Pulsa `Ctrl+X` y
luego `S` para guardar. Al volver a la Shell:

```text
cat prueba.txt
viewFCB prueba.txt
infoFS
inspectFS integrity
```

### Conectar una segunda terminal

Desde la misma carpeta extraída, en una segunda ventana o pestaña de PowerShell:

```powershell
. .\setup.ps1
java myFileSystem miDiscoDuro.fs
```

Autentícate como root para una prueba sencilla de OFT.

| Terminal A | Terminal B | Resultado esperado |
|---|---|---|
| `less /root/documentos/prueba.txt` | `viewFilesOpen` | Un FCB abierto. |
| Mantener `less` activo | `note /root/documentos/prueba.txt` | Rechazo por conflicto de acceso. |
| Pulsar `q` | `note /root/documentos/prueba.txt` | Apertura permitida. |
| `exit` | Continuar utilizando la Shell | El Runtime sigue disponible. |
| — | Salir del editor y ejecutar `exit` | Cierre del último cliente y liberación del disco. |

### Comprobar persistencia

```powershell
java myFileSystem miDiscoDuro.fs
```

Después de autenticarte:

```text
cat /root/documentos/prueba.txt
inspectFS integrity
viewFilesOpen
```

El contenido previamente guardado debe conservarse, la integridad debe indicar `OK` y
el conteo de archivos abiertos debe ser cero en esta nueva sesión sin handles activos.

---

## Referencia de comandos

`help` muestra los comandos registrados y `help <comando>` presenta su sintaxis.
Los ejemplos presuponen las rutas, identidades y permisos correspondientes.

### Sistema, identidad y sesión

| Sintaxis | Función |
|---|---|
| `format` | Crear y formatear un disco nuevo desde el modo unmounted. |
| `help [comando]` | Consultar la ayuda general o específica. |
| `clear` | Limpiar la pantalla. |
| `exit` | Cerrar el cliente de manera controlada. |
| `useradd usuario [--group grupo]` | Root crea un usuario, sus credenciales y HOME. |
| `groupadd grupo` | Root crea un grupo. |
| `passwd [usuario]` | Cambiar la contraseña propia; root puede restablecer la de otro usuario. |
| `su [usuario]` | Cambiar identidad tras autenticar al usuario destino (root por defecto). |
| `whoami` | Consultar la identidad actual y su grupo primario. |
| `pwd` | Mostrar la ruta del Current Working Directory (CWD). |
| `cd ruta` | Cambiar de directorio, sujeto a traversal. |

### Archivos y directorios

| Sintaxis | Función |
|---|---|
| `mkdir ruta [ruta ...]` | Crear uno o varios directorios (operación atómica; sin `-p`). |
| `touch ruta` | Crear un archivo vacío; rechaza un recurso existente. |
| `ls [-R] [ruta]` | Listar recursos; `-R` muestra la jerarquía recursiva. |
| `rm [-R] ruta_o_patrón` | Eliminar recursos; `-R` permite eliminar un subárbol autorizado. |
| `mv origen destino` | Mover o renombrar sin sobrescribir el destino. |
| `whereis nombre [ruta]` | Buscar por nombre exacto desde el directorio indicado o CWD. |

`rm` admite los patrones `*` y `?` en el último segmento del nombre; por ejemplo,
`rm "a?.txt"`. No se eliminan recursos abiertos ni directorios que contengan el CWD
activo de una sesión. Las operaciones recursivas respetan DAC y recursos protegidos.

### Enlaces y permisos

| Sintaxis | Función |
|---|---|
| `ln destino link` | Crear un symbolic link a un archivo. |
| `chmod modo ruta` | Cambiar permisos Owner/Group; root o propietario. |
| `chown [-R] usuario ruta` | Root cambia propietario, opcionalmente de forma recursiva. |
| `chgrp [-R] grupo ruta` | Cambiar grupo; root o propietario hacia uno de sus grupos. |

Ejemplos: `ln prueba.txt atajo`, `chmod 64 prueba.txt`, `chgrp users prueba.txt`.

### Lectura, edición e inspección

| Sintaxis | Función |
|---|---|
| `cat ruta` | Mostrar texto UTF-8 y liberar el READ handle al terminar. |
| `less ruta` | Abrir el lector paginado interactivo. |
| `note ruta` | Editar un archivo existente con WRITE exclusivo. |
| `viewFilesOpen` | Consultar el total global de FCB abiertos; root recibe detalle. |
| `infoFS` | Mostrar geometría, utilización, contabilidad de bloques y tablas. |
| `viewFCB ruta` | Consultar FCB, identidad, metadata y asignación física del recurso. |
| `inspectFS subcomando` | Inspeccionar estructuras físicas, lógicas y Runtime (solo root). |

## Reader y Text Editor

### `less` — Interactive Reader

| Tecla | Acción |
|---|---|
| `↑` / `↓` | Avanzar o retroceder una línea |
| `PgUp` / `PgDn` | Navegar por páginas |
| `Home` / `End` | Ir al inicio o final |
| `q` | Cerrar y liberar el READ handle |

La lectura se realiza por bloques de hasta 64 KiB y vuelve a validar los permisos.
Al alcanzar el EOF del archivo, el reader permanece abierto hasta salir, incluso en archivos
vacíos o cortos. En modo por líneas se utiliza Enter para avanzar y `q` + Enter para salir.

### `note` — Interactive Text Editor

El editor permite modificar archivos de texto UTF-8 existentes, con un límite de **1 MiB
medido en bytes UTF-8**, aplicado durante la edición y al guardar. Requiere Read y Write.
Para un archivo nuevo, ejecuta `touch` antes de `note`.

| Tecla | Acción |
|---|---|
| Letras, acentos, emoji | Insertar contenido en el cursor |
| `Enter` | Nueva línea |
| `Backspace` / `Supr` | Eliminar caracteres |
| Flechas | Mover el cursor |
| `Home` / `End` | Inicio / fin de línea |
| `PgUp` / `PgDn` | Navegar por pantallas |
| `Tab` | Insertar cuatro espacios |
| `Ctrl+X` | Solicitar salida del editor |

```text
Ctrl+X
  ├── Sin cambios → salir
  └── Con cambios
        ├── S   → guardar y salir
        ├── N   → descartar y salir
        └── Esc → cancelar la salida y continuar editando
```

Los cambios permanecen en el buffer local hasta guardar. El guardado opera sobre el FCB
original y revalida el acceso; si falla de forma recuperable, el buffer se conserva para
continuar editando o descartar. Un resultado incierto por pérdida de conexión se comunica
sin replay automático. Cerrar el cliente puede perder los cambios no guardados.

En una terminal básica compatible, el modo por líneas permite reemplazar el contenido y
terminar mediante `:x`, seguido de `S`, `N` o Enter para seguir editando. No ofrece todas
las teclas de navegación de una terminal nativa.

---

## Inspección del File System

Los reportes se derivan del almacenamiento y del Runtime reales. No se generan datos
ficticios para la presentación.

| Comando | Información |
|---|---|
| `infoFS` | Capacidad, Block Size, total/ocupado/libre, utilización, bloques reservados, índices, datos por tipo y tablas activas. |
| `viewFCB ruta` | ID, tipo, permisos, dueño, grupo, timestamps, tamaño, estado abierto, índices, datos, overhead y fragmentación. |
| `viewFilesOpen` | Total de FCB abiertos; root puede consultar sesión, modo, UID, ruta original e instante por apertura. |

### `inspectFS` — inspección root-only

| Subcomando | Información |
|---|---|
| `inspectFS mbr` | MBR, identidad, partición, firma y representación binaria. |
| `inspectFS superblock` | Geometría, layout, estrategia y estado persistente. |
| `inspectFS bitmap [start] [count]` | Mapa de asignación de hasta 64 bloques por consulta. |
| `inspectFS block blockId` | Información de un bloque global, con redacción según el tipo. |
| `inspectFS fcb` | Registros FCB activos y sus relaciones. |
| `inspectFS file path` | Información del recurso y su metadata de asignación. |
| `inspectFS directories [path]` | Jerarquía de directorios. |
| `inspectFS users` | Identidades y HOME sin credenciales. |
| `inspectFS groups` | Grupos registrados. |
| `inspectFS sessions` | Sesiones admitidas y contexto de ejecución. |
| `inspectFS runtime` | Estado, conexiones y handles. |
| `inspectFS integrity` | Validaciones D01, D02 y D03. |

El mapa de bloques distingue `M` (metadata), `I` (index), `D` (directory data),
`F` (file data), `L` (link data) y bloques libres. Para consultar la región dinámica
del disco de ejemplo: `inspectFS bitmap 727 64`.

> [!IMPORTANT]
> Todos los subcomandos son read-only y se autorizan en el servidor. Se redactan secretos,
> hashes, salts y residuos de bloques libres antes de serializar las respuestas. No se incluye
> una herramienta de reparación automática de imágenes corruptas.

---

## Roadmap y objetivos alcanzados

**13/13 Features implementadas** en cuatro Milestones. La documentación final complementa
la implementación funcional y las correcciones de aceptación.

| Milestone | Feature | Entregable |
|---|---|---|
| M01 | FS-F01 — Foundation & Compatibility Spike | Launcher, JLine, distribución y aislamiento. |
| M01 | FS-F02 — Binary Virtual Disk & Bitmap | Geometría, cabeceras, bitmap y FileLock. |
| M01 | FS-F03 — Indexed Allocation & FCB | Index chains, FCB y transacciones. |
| M01 | FS-F04 — Directory Structure & Path Resolution | Directorios y resolución de rutas. |
| M01 | FS-F05 — Identity, Security & Format | Identidades, DAC, credenciales y formato. |
| M02 | FS-F06 — Runtime IPC & Sessions | Runtime centralizado, autenticación IPC, sesiones y OFT. |
| M02 | FS-F07 — CLI & Session Commands | Shell, comandos de identidad, wizard y login. |
| M02 | FS-F08 — Directory & File Operations | Creación, movimiento, búsqueda y eliminación. |
| M02 | FS-F09 — Symbolic Links & Permissions | Enlaces y administración de permisos. |
| M03 | FS-F10 — Open File Table & File Reading | Reader, `cat`, `less` y visibilidad OFT. |
| M03 | FS-F11 — Interactive Text Editor | `note`, buffer UTF-8 y guardado transaccional. |
| M03 | FS-F12 — Structured Inspection & Visualization | Reportes, trazabilidad física e integridad. |
| M04 | FS-F13 — Final QA, Distribution & Documentation | Build, distribución, pruebas y documentación. |

La fase final de aceptación corrigió siete hallazgos: `inspectFS`, reportes incompletos,
eco de credenciales, duración de `less` al EOF, límite del buffer de `note`, paginación
de listados y presentación adaptativa. Se verificó nuevamente la distribución extraída.

## Testing y validación

### Regression Baseline

Resultados registrados durante el desarrollo del Proyecto III (suite completa del repositorio,
incluidos los Proyectos I y II):

| Etapa | Tests aprobados |
|---|---:|
| FS-F01 | 1292 |
| FS-F02 | 1302 |
| FS-F03 | 1323 |
| FS-F04 | 1347 |
| FS-F05 | 1381 |
| FS-F06 | 1418 |
| FS-F13 antes de correcciones de aceptación | 1452 |
| **Final Acceptance Corrections** | **1458** |

Último `clean verify` funcional reportado en Windows:

| Suite | Tests | Failures | Errors | Skips |
|---|---:|---:|---:|---:|
| Surefire | 1433 | 0 | 0 | 0 |
| Failsafe | 25 | 0 | 0 | 0 |
| **Total** | **1458** | **0** | **0** | **0** |

**BUILD SUCCESS.** El incremento neto desde FS-F06 es de 40 pruebas. Los totales corresponden
a la suite global y no implican que todos los tests pertenezcan al File System. Este registro
corresponde a la verificación funcional previa a la documentación final.

### Cobertura principal

- Geometría, Binary Codecs, bitmap, índices y validación de imágenes.
- Identidades, DAC, rutas, symbolic links, operaciones recursivas y rollback.
- FileLock, discovery seguro, mutual HMAC, IPC, sesiones y cancelación de bootstrap.
- Open File Table, lectura, edición, límites UTF-8 y recuperación de capacidad.
- Reportes, redacción, integridad, paginación y presentación adaptativa.
- Integración real entre JVM, ejecución desde el ZIP e independencia compilada de `osimulator`.

### Ejecutar las pruebas

Desde la raíz del repositorio:

```powershell
# Unit Tests
.\mvnw.cmd test

# Integration Tests del Runtime (además de las unitarias que ejecute Maven)
.\mvnw.cmd --batch-mode --no-transfer-progress "-Dit.test=RuntimeIT" verify

# Verificación completa y distribución
.\mvnw.cmd --batch-mode --no-transfer-progress clean verify
```

En Linux se utiliza `./mvnw` en lugar de `.\mvnw.cmd`.

### Aceptación manual

Desde el ZIP extraído en Windows Terminal se comprobaron la cancelación y ejecución del
formato, el enmascaramiento de credenciales, la inspección MBR/Superblock/bitmap/FCB,
creación de recursos, guardado y descarte, persistencia UTF-8, integridad y acceso
concurrente de varias sesiones con conflictos OFT. La prueba de remontaje reportó
`D01 / D02 / D03: OK` y cero archivos abiertos.

Los tests de teclas simuladas y anchos controlados complementan esta evidencia; no sustituyen
la certificación visual exhaustiva de cada combinación de terminal, plataforma y redimensionamiento.

---

## GitFlow y Continuous Integration

```text
feature/* o fix/*
       │ Pull Request + Review + CI
       ▼
      dev
       │ Validación del release
       ▼
      main
```

- `dev`: integración de Features y correcciones.
- `main`: versiones estables aprobadas; no se desarrolla directamente sobre esta branch.
- `feature/*` y `fix/*`: branches aisladas, creadas desde la integración vigente.
- Commits convencionales (`feat:`, `fix:`, `docs:`, `test:`) con descripción en español.

GitHub Actions utiliza Java 25 y Maven Wrapper. El required check `Maven Build & Test`
ejecuta la verificación en Ubuntu; el workflow incorpora también `Windows compatibility`.
Consulta los checks del commit o PR correspondiente para conocer su resultado real: la
baseline local de Windows no acredita por sí sola una ejecución exitosa en Ubuntu.

## Decisiones y limitaciones

| Decisión | Alcance y consideración |
|---|---|
| Imagen binaria única | No se utiliza una base de datos ni una carpeta del host por cada archivo virtual. |
| Indexed Allocation | Se implementa la estrategia elegida; no se incluyen estrategias alternativas de asignación. |
| Autoridad centralizada | Una JVM Runtime por disco activo, no un filesystem distribuido ni un servicio remoto. |
| Seguridad educativa | DAC Owner/Group, hashing de credenciales y autenticación local; HMAC no cifra el transporte ni la imagen. |
| Consistencia | Rollback de operaciones y estado FAULTED; no hay Journal, reparación automática ni garantía de Crash Recovery. |
| Symbolic Links | Enlaces a archivos; sin Hard Links ni navegación mediante links hacia directorios. |
| Texto | `note` edita UTF-8 hasta 1 MiB; no es un editor binario general. |
| Terminal | Experiencia principal en Windows Terminal; fallback por líneas limitado y rechazo de entrada interactiva insegura. |
| Ownership | La terminación de procesos depende del sistema operativo; el registro acotado conserva los readers cuya salida no se confirma. |
| Separación de proyectos | El Virtual File System no reemplaza las system calls ni integra CPU Scheduling o Memory Management de los Proyectos I y II. |

---

## Documentación complementaria

| Documento | Contenido |
|---|---|
| [README principal](README.md) | Operating System Simulator, Proyectos I y II. |
| [Guía técnica del File System](docs/filesystem/README.md) | Instalación, ejecución y referencia complementaria. |
| [Formato del disco](docs/filesystem/disco.md) | Binary Layout y estructuras persistentes. |
| [Arquitectura y Runtime](docs/filesystem/arquitectura.md) | Diseño, responsabilidades e IPC. |
| [Pruebas y limitaciones](docs/filesystem/pruebas.md) | Validación y alcance de la implementación. |
| [Guion de demo](docs/filesystem/demo.md) | Escenarios reproducibles para la exposición académica. |

La documentación interna de los archivos Java y sus métodos complementa estas guías
con información específica sobre la implementación, sus contratos y responsabilidades.

---

<div align="center">

### Virtual File System · Proyecto III

**Principios de Sistemas Operativos — Tecnológico de Costa Rica**

Raúl Alfaro Rodríguez · Diego Araya Ureña

Java · JLine · Maven · JUnit · GitHub Actions

[Volver al Operating System Simulator](README.md) · [Repositorio](https://github.com/RaJami1205/Operating_System_Simulator)

</div>
