<div align="center">

# 🖥️ Operating System Simulator

### Simulador educativo Multi-CPU de planificación de procesos y administración de memoria

Aplicación de escritorio desarrollada en **Java 25 + JavaFX** para explorar visualmente
**CPU Scheduling**, procesos, PCB, **Memory Management**, **Virtual Memory**,
**Context Switching**, interrupciones, I/O y estadísticas de una minicomputadora simulada.

<br>

![Java](https://img.shields.io/badge/JAVA-25-2F80ED?style=for-the-badge&logo=openjdk&logoColor=white)
![JavaFX](https://img.shields.io/badge/JAVAFX-25-00B4D8?style=for-the-badge)
![JUnit 5](https://img.shields.io/badge/JUnit%205-Testing-25A162?style=for-the-badge&logo=junit5&logoColor=white)
![Maven](https://img.shields.io/badge/MAVEN-WRAPPER-C71A36?style=for-the-badge&logo=apachemaven&logoColor=white)

<br>

</div>

---

<div align="center">

![Operating System Simulator Dashboard](docs/assets/Dashboard.png)

</div>

---

## 📋 Contenido

- [🎓 Información académica](#-información-académica)
- [🚀 Descripción del proyecto](#-descripción-del-proyecto)
- [✨ Características principales](#-características-principales)
- [📐 Diagrama de Paquetes](#-diagrama-de-paquetes)
- [🏗️ Arquitectura](#️-arquitectura)
- [🧠 Modelo del sistema operativo](#-modelo-del-sistema-operativo)
- [⚙️ Instruction Set](#️-instruction-set)
- [📊 Statistics](#-statistics)
- [🛡️ Protection & Security](#️-protection--security)
- [🎨 Principios de diseño](#-principios-de-diseño)
- [🛠️ Tecnologías](#️-tecnologías)
- [📦 Requisitos](#-requisitos)
- [💻 Instalación y ejecución](#-instalación-y-ejecución)
- [🖥️ Uso general](#️-uso-general)
- [🗂️ Proyecto III — Virtual File System](#️-proyecto-iii--virtual-file-system)
- [🧪 Testing y validación](#-testing-y-validación)
- [🌿 GitFlow y DevOps](#-gitflow-y-devops)
- [✅ Objetivos alcanzados](#-objetivos-alcanzados)
- [ℹ️ Decisiones y consideraciones](#️-decisiones-y-consideraciones)

---

# 🎓 Información académica

| Información | Detalle |
|---|---|
| **Institución** | Tecnológico de Costa Rica |
| **Curso** | Principios de Sistemas Operativos |
| **Proyecto I** | Gestor de Multiprocesos — base funcional y arquitectura |
| **Proyecto II** | Multi-CPU, CPU Scheduling, Memory Management y Statistics |
| **Proyecto III** | Virtual File System en consola (ver [sección](#️-proyecto-iii--virtual-file-system)) |
| **Estudiante** | Raúl Alfaro Rodríguez — 2023060456 |
| **Estudiante** | Diego Araya Ureña — 2023071310 |
| **Estado** | Proyectos I, II y III implementados |

> [!NOTE]
> Este es un **simulador académico**: no implementa un Kernel real ni administra el hardware o
> los procesos del equipo anfitrión. Se conserva la información académica del README original.

---

# 🚀 Descripción del proyecto

**Operating System Simulator** permite cargar múltiples programas en un mini lenguaje
ensamblador `.asm`, configurar sus tiempos de llegada y observar cómo un Sistema Operativo
simulado los admite, planifica, ejecuta y libera sus recursos.

```text
Archivo(s) .asm
       ↓
   ASM Parser
       ↓
  Program Image → Secondary Storage
       ↓
     Job List ← Arrival Time editable después de Load
       ↓
Admission / CPU Affinity
       ↓
  Process + PCB (Kernel)
       ↓
Ready Queues por CPU
       ↓
Scheduling Policy seleccionada
       ↓
    Dispatcher
       ↓
 CPU 1 ... CPU N  (N = 1..5)
       ↓
 Execution Engine
       ↓
Memory / Paging / I/O / Statistics
```

La GUI permite inspeccionar **CPU Status, Current Instruction, Workload, Process/PCB,
Memory View, Secondary Storage, Scheduling Timeline/Gantt y Statistics** mediante vistas
y snapshots del estado simulado.

---

# ✨ Características principales

### 🧩 Multiprocess & Multi-CPU Runtime

- **1–5 CPU** configurables, con **5 procesos admitidos por CPU** (hasta 25 en total).
- Job List, Process Table, Ready Queues locales y **Fixed CPU Affinity**.
- Workload con **Arrival Time** y admisión basada en el reloj lógico.
- **10 Scheduling Algorithms**, incluyendo políticas preemptive y non-preemptive.
- Dispatcher, **Context Switching**, guardado y restauración de `CpuContext`.
- Simulación **Step / Automatic / Pause / Resume / Reset**.
- `SimulationClock` global y coordinación determinista de cada **Global Step**.
- Preemption transaccional: consistencia de CPU owner, PCB, Kernel y ReadyQueue.

### 🧠 PCB / BCP

Cada proceso conserva, entre otros datos:

```text
PID / Process State / CPU Affinity
Logical PC / Physical PC / IR
AC / AX / BX / CX / DX / Flags
Stack / Open Files / Priority
Base / Limit / Accounting
Kernel PCB Address / Context
```

El PCB canónico se sincroniza con su representación de **28 celdas en Kernel Memory**.
El **Logical PC inicia en 4096**; la dirección física se deriva del mecanismo de memoria
configurado. La suspensión o relocalización no cambia la identidad del proceso.

### 💾 Main Memory

```text
┌────────────────────────────┐
│       KERNEL MEMORY        │
├────────────────────────────┤
│        USER MEMORY         │
└────────────────────────────┘
```

- Memoria principal y región Kernel configurables; **default: Main 256 / Kernel 140**.
- Separación y protección entre Kernel/User, validación de rangos y handles canónicos.
- **Dynamic Allocation:** First Fit, Next Fit y Best Fit.
- **Fixed Partitioning:** particiones Equal y Unequal.
- **Paging:** Page Tables, Frames y traducción de direcciones lógicas a físicas.
- Liberación y reutilización de memoria, con visualización de ocupación y estado.

### 💿 Secondary Storage

```text
┌────────────────────────────┐
│         FILE_INDEX         │
├────────────────────────────┤
│        PROGRAM_DATA        │
├────────────────────────────┤
│       VIRTUAL_MEMORY       │
└────────────────────────────┘
```

```text
Secondary Storage : 512 (default)
Virtual Memory    :  64 (default)
```

Almacena las imágenes ASM, recursos del filesystem simulado y datos de respaldo
necesarios para los mecanismos de residencia y Virtual Memory.

### 🔄 Virtual Memory, Demand Paging & CLOCK

- **Fully Resident Paging:** las páginas necesarias están residentes antes de ejecutar.
- **Demand Paging:** carga de páginas bajo demanda, Page Faults y solicitudes pendientes.
- **CLOCK / Second-Chance:** selección de Frames para reemplazo y recuperación.
- **Backing Store**, Page Tables y sincronización de residencia/estado del proceso.
- Mecanismos de **swapping** y estados suspendidos del modelo original.
- Page Fault, Page-In y Context Switching no añaden por sí solos ticks de instrucción.

### ⏱️ CPU Scheduling

| Algorithm | Modalidad o criterio principal |
|---|---|
| **FCFS** | First Come, First Served |
| **SPN** | Shortest Process Next |
| **SRT** | Shortest Remaining Time |
| **RR** | Round Robin, Quantum configurable |
| **HRRN** | Highest Response Ratio Next |
| **Priority** | Prioridades y Aging |
| **Lottery** | Tickets y selección pseudoaleatoria controlada |
| **Guaranteed** | Fairness según servicio recibido |
| **Selfish RR** | Prioridades dinámicas NEW / ACCEPTED |
| **MLFQ** | Multilevel Feedback Queue configurable |

**MLFQ** admite **2–5 niveles**, Quantum de **1–10 instrucciones por nivel** y default
`[1,2,4]`. Cada CPU dispone de una instancia local de su Scheduling Policy; la
configuración compartida es inmutable.

### 🖥️ JavaFX Dashboard & Visualización

- Configuración de CPU, Scheduling Policy y parámetros, memoria y modalidad de asignación.
- **Browse / Load Programs** múltiple, Workload y Arrival editable para Jobs `PENDING`
  mientras la sesión permanece en `PROGRAM_LOADED`.
- Paneles de CPU, registros, procesos, PCB, memoria y Secondary Storage.
- **Gantt/Timeline** de ejecución por CPU y panel de estadísticas por sesión.
- Vistas derivadas de snapshots, separadas de la lógica de Model/Application.

### 🖥️ Simulated Screen

`INT 10H` envía a la pantalla simulada el valor numérico de `DX`.

### 📁 Simulated Filesystem

`INT 21H` conserva los servicios del filesystem educativo:

| Service | Operación |
|---|---|
| `3CH` | Create |
| `3DH` | Open |
| `4DH` | Read |
| `40H` | Write |
| `41H` | Delete |

> [!IMPORTANT]
> Las system calls trabajan sobre recursos **simulados**. No modifican archivos reales
> del equipo anfitrión. **`INT 09H` y el antiguo simulated keyboard fueron retirados**
> del proyecto; el ASM Parser ya no acepta esa interrupción.

---

# 📐 Diagrama de Paquetes

El **Package Diagram** conserva la organización general por capas y sus dependencias
principales. Es una referencia visual de la estructura del proyecto; los componentes
agregados para Scheduling, Paging y Statistics se describen en las secciones siguientes.

<div align="center">

![Package Diagram](docs/assets/package_Diagram.png)

</div>

---

# 🏗️ Arquitectura

**Layered Architecture** con principios `MVC` en Presentation:

```text
┌─────────────────────────────────────────┐
│              PRESENTATION               │
│       JavaFX · FXML · CSS · MVC         │
└───────────────────┬─────────────────────┘
                    │
                    ▼
┌─────────────────────────────────────────┐
│              APPLICATION                │
│ Orchestration · Admission · Runtime     │
│ CPU Topology · Dispatcher · Statistics  │
└───────────────────┬─────────────────────┘
                    │
                    ▼
┌─────────────────────────────────────────┐
│                 MODEL                   │
│ PCB · Processes · Scheduling · Memory   │
│ Paging · CPU · Instructions · Storage   │
└─────────────────────────────────────────┘
                    ▲
                    │
┌─────────────────────────────────────────┐
│            INFRASTRUCTURE               │
│         ASM Import / Adapters           │
└─────────────────────────────────────────┘
```

### Presentation

JavaFX Controllers, FXML/CSS, interacción del usuario y rendering de snapshots.
No ejecuta directamente Scheduling ni administra estructuras internas del Model.

### Application

`SimulatorOrchestrator`, lifecycle, program submission, Admission,
`MultiprocessRuntime`, CPU Topology, Dispatcher y consolidación de estadísticas.

### Model

CPU, registers, instructions, procesos, PCB, Scheduling Policies, configuración,
Memory Allocation, Paging, Virtual Memory, storage y filesystem simulado.

### Infrastructure

Lectura, importación y parsing de programas `.asm`, mediante adapters separados del dominio.

---

# 🧠 Modelo del sistema operativo

## Process States

```text
NEW → READY → RUNNING → TERMINATED
         ↑        │
         └────────┘  Preemption / Quantum

BLOCKED / READY_SUSPENDED / BLOCKED_SUSPENDED
```

Los procesos pueden esperar por **capacidad, memoria, páginas o eventos simulados**.
El estado de un Job (`PENDING`, `ADMITTED`, etc.) no equivale necesariamente al
estado de ejecución de su proceso.

## Scheduling

El Scheduler se selecciona antes de `Initialize` y se instancia por CPU. Las políticas
conservan sus reglas específicas de selección, desempate, Quantum, Aging y Preemption.

```text
           Global SimulationClock
                     │
          Multi-CPU Scheduling Point
              ┌──────┴──────┐
              ▼             ▼
          CPU 1 Queue   CPU N Queue
              │             │
        Local Policy   Local Policy
              └──────┬──────┘
                     ▼
             Global Step Commit
```

Los arreglos de colas son locales a cada CPU. El Runtime conserva la **Fixed CPU
Affinity** y la semántica transaccional cuando ocurre una Preemption fallida.

## Context Switching

```text
Physical CPU ── save ──→ PCB CpuContext
Physical CPU ← restore ── PCB CpuContext
```

Se preservan registros, flags, Logical PC y contexto del proceso. El PCB físico
se sincroniza con Kernel Memory y no se publica una expulsión incompleta.

## CPU Tick Model

```text
1 Global Step = 1 segundo lógico
1 CPU activa  = máximo 1 instrucción completada por Step
1 instrucción = 1 CPU tick
Automatic     = aproximadamente 1 Step / segundo real
```

Cada CPU puede ejecutar una instrucción en el mismo Global Step; el tiempo global
avanza **una sola vez**. Las transiciones administrativas (admisión, dispatch,
context switch, Page Fault y CLOCK) no tienen un coste de ticks adicional por sí mismas.

---

# ⚙️ Instruction Set

Mini lenguaje `.asm` con registers, operaciones aritméticas, control de flujo,
stack e interrupciones. **Todas las instrucciones ejecutables consumen 1 tick**, sin
pesos diferenciados por opcode.

| Instruction | Descripción | Ticks |
|---|---|---:|
| `MOV R1, R2` | Transferencia entre registers | 1 |
| `MOV R, N` | Immediate hacia register | 1 |
| `LOAD R` | `AC ← R` | 1 |
| `STORE R` | `R ← AC` | 1 |
| `ADD R` | `AC ← AC + R` | 1 |
| `SUB R` | `AC ← AC - R` | 1 |
| `INC` / `INC R` | Incremento | 1 |
| `DEC` / `DEC R` | Decremento | 1 |
| `SWAP R1, R2` | Intercambio entre registers | 1 |
| `CMP R1, R2` | Comparación | 1 |
| `JMP displacement` | Salto relativo | 1 |
| `JE displacement` | Salto condicionado a Equal | 1 |
| `JNE displacement` | Salto condicionado a Not Equal | 1 |
| `PARAM v1, ...` | Parámetros del stack | 1 |
| `PUSH R` | Push al stack | 1 |
| `POP R` | Pop desde stack | 1 |
| `INT 10H` | Simulated Screen | 1 |
| `INT 20H` | Process Termination | 1 |
| `INT 21H` | Simulated Filesystem Services | 1 |

> [!NOTE]
> `INT 09H`, el teclado simulado y el antiguo Binary Decoder no forman parte del
> alcance vigente. Los saltos trabajan sobre Logical PC y su traducción física.

---

# 📊 Statistics

El dashboard presenta métricas de ejecución lógica, por CPU y por proceso,
además de resultados acumulados de sesiones completadas.

| Métrica | Definición |
|---|---|
| **Arrival** | Tiempo lógico de llegada configurado para el Job |
| **Start / First Dispatch** | Primer instante de ejecución asignada |
| **Finish** | Instante de finalización |
| **Turnaround** | `Finish - Arrival` |
| **Response** | `First Dispatch - Arrival` |
| **Waiting** | `Turnaround - CPU Service` |
| **Tr/Ts** | `Turnaround / Declared Burst` |
| **CPU Busy / Idle** | Ticks de actividad e inactividad por CPU |
| **Utilization** | Proporción de tiempo lógico con CPU ocupada |

```text
Logical Time (SimulationClock)
             ≠
Wall-Clock Time (Instant / Duration)
```

`Pause`, la interacción manual o el tiempo real del anfitrión no añaden ticks de CPU.
Las métricas lógicas se basan en los eventos confirmados del Runtime. El historial
de estadísticas puede mantenerse entre ejecuciones reiniciadas, según el contrato
de la sesión.

---

# 🛡️ Protection & Security

La protección se aplica a los **recursos simulados**:

- aislamiento Kernel/User y validación de límites de memoria;
- handles de Allocation y protección frente a referencias obsoletas;
- validación y sincronización del PCB físico de 28 celdas;
- Process Isolation, CPU Affinity y lifecycle guards;
- rollback de Preemption ante fallos recuperables;
- validación de Page Tables, Frames y Backing Store;
- separación de regiones de Secondary Storage y filesystem simulado.

---

# 🎨 Principios de diseño

- Object-Oriented Programming y Separation of Concerns.
- High Cohesion, Low Coupling y Encapsulation.
- Defensive Programming y type safety.
- SOLID pragmático y Dependency Injection manual.
- Immutable domain configuration y snapshots.
- Scheduling Policies independientes mediante Factory/Strategy.
- Deterministic testing, prevalidación y transiciones con rollback local.
- Presentation desacoplada del Runtime y del Model.

---

# 🛠️ Tecnologías

| Tecnología | Uso |
|---|---|
| **Java 25** | Lenguaje principal y lógica del simulador |
| **JavaFX 25** | Desktop GUI |
| **FXML / JavaFX CSS** | Layout y diseño visual |
| **Maven / Maven Wrapper** | Build, dependencias y ejecución reproducible |
| **JUnit 5** | Automated Unit y Integration Tests |
| **PlantUML** | Package Diagram y diagramas UML |
| **Git / GitHub** | Version control, Issues y Pull Requests |
| **GitHub Actions** | Continuous Integration |

---

# 📦 Requisitos

- **Git**.
- **Eclipse Temurin OpenJDK 25** o distribución compatible.
- Windows, Linux o macOS con entorno gráfico compatible con JavaFX.
- Maven global **no es necesario**: se utiliza Maven Wrapper.

Verificar Java:

```powershell
java --version
```

---

# 💻 Instalación y ejecución

## 1. Clonar el repositorio

```powershell
git clone https://github.com/RaJami1205/Operating_System_Simulator.git
cd Operating_System_Simulator
```

## 2. Ejecutar tests

Windows:

```powershell
.\mvnw.cmd test
```

Linux / macOS:

```bash
./mvnw test
```

## 3. Validación completa

Windows:

```powershell
.\mvnw.cmd --batch-mode --no-transfer-progress verify
```

Linux / macOS:

```bash
./mvnw --batch-mode --no-transfer-progress verify
```

## 4. Ejecutar la aplicación

Windows:

```powershell
.\mvnw.cmd javafx:run
```

Linux / macOS:

```bash
./mvnw javafx:run
```

---

# 🖥️ Uso general

Flujo típico del Proyecto II:

```text
 1. Configurar CPU count (1..5) y Memory / Storage
 2. Elegir Memory Allocation Mode y Paging (si aplica)
 3. Seleccionar Scheduling Algorithm y sus parámetros
 4. Initialize
 5. Browse y seleccionar uno o varios archivos .asm
 6. Load Programs (Job List en estado PENDING)
 7. Editar Arrival (s) en Workload antes de Start
 8. Start y ejecutar con Step o Automatic
 9. Pause / Resume, cuando corresponda
10. Observar CPU, Ready Queues, PCB, Paging y Timeline
11. Revisar Completed Processes y Statistics
12. Reset para configurar otra sesión
```

Ejemplo básico de programa `.asm`:

```asm
MOV AX, 10
MOV BX, 5
LOAD AX
ADD BX
MOV DX, 25
INT 10H
INT 20H
```

> [!TIP]
> La edición de Arrival después de Load solo está permitida cuando la sesión se
> encuentra en `PROGRAM_LOADED` y el Job sigue `PENDING`. Una vez admitido o
> iniciada la ejecución, ese tiempo deja de ser editable.

---

# 🗂️ Proyecto III — Virtual File System

Sistema de archivos virtual en consola: un disco binario `.fs` con MBR, Superblock, bitmap,
tablas de usuarios/grupos/FCB y asignación indexada; usuarios, permisos y varias terminales
conectadas al mismo disco. Es una aplicación **independiente** del simulador JavaFX
(paquete `io.github.rajami1205.filesystem`) y no usa JavaFX.

| Feature | Estado | Comandos |
|---|---|---|
| FS-F01–F06 | ✅ integrado | base: disco, asignación, directorios, seguridad, runtime |
| FS-F07 | ✅ integrado (PR #90) | `format` `help` `clear` `exit` `whoami` `pwd` `cd` `su` `passwd` `useradd` `groupadd` |
| FS-F08 | ✅ integrado (PR #91) | `mkdir` `touch` `ls` `rm` `mv` `whereis` |
| FS-F09 | ✅ integrado (PR #92) | `ln` `chmod` `chown` `chgrp` |
| FS-F10 | ✅ integrado (PR #93) | `cat` `less` `viewFilesOpen` |
| FS-F11 | ✅ integrado (PR #94) | `note` |
| FS-F12 | ✅ integrado (PR #95) | `infoFS` `viewFCB` `inspectFS` |
| FS-F13 | 🔄 en rama `feature/fs-final-integration` | documentación, CI Windows, prueba desde el ZIP |

Documentación técnica en [docs/filesystem](docs/filesystem/README.md): instalación,
[formato del disco](docs/filesystem/disco.md), [arquitectura y runtime](docs/filesystem/arquitectura.md),
[pruebas y limitaciones](docs/filesystem/pruebas.md) y [guion de demo](docs/filesystem/demo.md).

## Generar la distribución

```powershell
.\mvnw.cmd --batch-mode --no-transfer-progress verify
Expand-Archive target\filesystem.zip C:\REPOS\FileSystem_Demo -Force
cd C:\REPOS\FileSystem_Demo
```

> [!TIP]
> Extraiga fuera del repositorio: ahí se crean los discos `.fs` y el archivo temporal
> `<disco>.fs.runtime`, que nunca deben subirse a Git. `-Force` actualiza el programa sin
> borrar los discos existentes. `ii .` abre la carpeta en el Explorador.

## Formas de ejecutarlo

Todas se ejecutan desde la carpeta extraída (la que contiene `myFileSystem.class` y `lib\`).

**1. PowerShell con el script de configuración** (forma literal del enunciado):

```powershell
. .\setup.ps1                              # classpath + acceso nativo, solo para esta sesión
java myFileSystem                          # sin disco: permite format
java myFileSystem miDiscoDuro.fs           # monta un disco existente y pide login
java myFileSystem "discos de clase/mi disco.fs"   # rutas con espacios entre comillas
```

**2. PowerShell sin script** (todo en una línea):

```powershell
java --enable-native-access=ALL-UNNAMED -cp ".;lib/*" myFileSystem miDiscoDuro.fs
```

**3. CMD:**

```bat
set "CLASSPATH=.;lib/*"
set "JDK_JAVA_OPTIONS=%JDK_JAVA_OPTIONS% --enable-native-access=ALL-UNNAMED"
java myFileSystem miDiscoDuro.fs
```

**4. Linux:**

```bash
export CLASSPATH=".:lib/*"
export JDK_JAVA_OPTIONS="${JDK_JAVA_OPTIONS:+$JDK_JAVA_OPTIONS }--enable-native-access=ALL-UNNAMED"
java myFileSystem miDiscoDuro.fs
```

| Argumentos | Comportamiento |
|---|---|
| ninguno | Shell sin disco (`myFS [unmounted]>`): solo `format`, `help`, `clear`, `exit` |
| disco existente | Monta el disco, pide usuario y contraseña (3 intentos) |
| disco inexistente | Error; **nunca** se formatea automáticamente |
| más de uno | Error de uso |

> [!NOTE]
> Las contraseñas solo se ocultan en una terminal real (Windows Terminal, PowerShell, CMD).
> En la consola de un IDE pueden verse. `Ctrl+C` cancela la línea y `Ctrl+D` equivale a `exit`.

## Primer uso: crear un disco

```text
myFS [unmounted]> format
Archivo del disco: prueba.fs
Nombre del volumen: Prueba
Capacidad en MiB (1-1024) [10]:            ← Enter = valor por defecto
Tamaño de bloque (512/1024/2048/4096) [512]:
Asignación: INDEXED
Contraseña de root: ****
Confirmar contraseña: ****
Vista previa del layout ...                ← bloques de MBR, Superblock, Bitmap, tablas y datos
¿Formatear? (S/N): s
Disco formateado. Sesión iniciada como root.
root@Prueba:/root#
```

Si se responde `N`, las contraseñas no coinciden o un valor es inválido, **no se crea nada**.
`format` nunca sobrescribe un archivo existente. El árbol inicial es `/`, `/root` (HOME de
root) y `/user` (HOMEs de los usuarios).

## Comandos

El prompt es `usuario@volumen:/ruta$` (`#` si es root). `help` lista los comandos disponibles
y `help <comando>` muestra su sintaxis.

### Sesión e identidad (FS-F07)

| Comando | Quién | Qué hace | Ejemplos |
|---|---|---|---|
| `format` | sin disco | Wizard que crea y formatea un disco nuevo | `format` |
| `help [comando]` | todos | Ayuda generada desde el registro de comandos | `help`, `help rm` |
| `clear` | todos | Limpia la pantalla | `clear` |
| `exit` | todos | Cierra la sesión; la última terminal libera el disco | `exit` |
| `whoami` | todos | Usuario, nombre completo, UID, grupo y HOME | `whoami` |
| `pwd` | todos | Directorio actual | `pwd` |
| `cd ruta` | todos (x) | Cambia de directorio | `cd /user/ana`, `cd ..`, `cd docs` |
| `su [usuario]` | todos | Cambia de usuario (root por defecto); pide la contraseña del destino | `su`, `su ana` |
| `passwd [usuario]` | todos / root | Propia: pide la actual. Root puede resetear la de otro | `passwd`, `passwd ana` |
| `useradd usuario [--group grupo]` | root | Crea usuario + HOME `/user/<usuario>` | `useradd ana`, `useradd beto --group dev` |
| `groupadd grupo` | root | Crea un grupo | `groupadd dev` |

### Archivos y directorios (FS-F08)

| Comando | Permiso necesario | Qué hace | Ejemplos |
|---|---|---|---|
| `mkdir ruta [ruta ...]` | w+x en el padre | Crea directorios; **todos o ninguno**. Sin `-p` | `mkdir docs`, `mkdir a a/b`, `mkdir "mis fotos"` |
| `touch ruta` | w+x en el padre | Crea un archivo vacío; error si ya existe | `touch notas.txt`, `touch docs/a.txt` |
| `ls [-R] [ruta]` | r+x | Tabla: tipo, permisos, dueño, grupo, tamaño, fecha. `-R` recorre el árbol | `ls`, `ls /user`, `ls -R /` |
| `rm [-R] ruta_o_patrón` | w+x en el padre | Borra archivo o directorio vacío; `-R` borra el subárbol. `*` y `?` en el último nombre | `rm a.txt`, `rm -R docs`, `rm "*.txt"`, `rm "a?.log"` |
| `mv origen destino` | w+x en ambos padres | Renombra o mueve; **nunca sobrescribe**. Si el destino es un directorio, entra con su nombre | `mv a.txt b.txt`, `mv b.txt docs`, `mv docs /user/ana/old` |
| `whereis nombre [ruta]` | r+x | Busca un nombre exacto desde la ruta (o el directorio actual) | `whereis a.txt`, `whereis a.txt /` |

### Links y permisos (FS-F09)

| Comando | Quién | Qué hace | Ejemplos |
|---|---|---|---|
| `ln destino link` | w+x en el directorio del link, r en el destino | Crea un link simbólico a un **archivo**. Un destino relativo se interpreta **desde el directorio del link** | `ln a.txt atajo`, `ln /user/ana/docs/a.txt docs/ref` |
| `chmod modo ruta` | dueño o root | Cambia permisos: exactamente 2 dígitos octales (dueño, grupo). Sigue links | `chmod 75 docs`, `chmod 64 notas.txt`, `chmod 70 .` |
| `chown [-R] usuario ruta` | solo root | Cambia el dueño (no el grupo). No sigue links; `-R` incluye todo el subárbol | `chown beto a.txt`, `chown -R ana /user/ana/docs` |
| `chgrp [-R] grupo ruta` | root, o el dueño hacia uno de sus grupos | Cambia el grupo. No sigue links; con `-R` el dueño debe serlo de todo | `chgrp dev a.txt`, `chgrp -R users docs` |

Cómo se comportan los links:

- `ls` muestra el link mismo con su destino: `l  ... atajo -> a.txt`.
- `chmod`, `cat`, `less` y `note` **siguen** el link y actúan sobre el archivo destino.
- `rm`, `mv`, `chown`, `chgrp` y `whereis` actúan sobre el **link**; borrar un link nunca borra el destino.
- `cd` a un link es "tipo inválido": los links solo apuntan a archivos, nunca a directorios.
- Si el destino se borra o renombra, el link queda **colgante** ("el link apunta a un recurso que
  ya no existe") pero se puede listar, mover y borrar. Más de 40 links encadenados o un ciclo
  dan "demasiados links encadenados".
- Al seguir un link se revisan los permisos de **quien lo usa** sobre toda la ruta del destino;
  el modo `77` del link es solo informativo.

### Lectura y archivos abiertos (FS-F10)

| Comando | Quién | Qué hace | Ejemplos |
|---|---|---|---|
| `cat ruta` | r en el archivo, x en la ruta | Muestra el archivo completo como texto UTF-8. Lo abre en modo lectura y lo cierra al terminar, también si falla | `cat notas.txt`, `cat /user/ana/docs/atajo` |
| `less ruta` | r en el archivo, x en la ruta | Lector a pantalla completa: `↑` `↓` línea, `PgUp` `PgDn` página, `Home` `End`, `q` sale. El archivo queda abierto hasta `q` | `less notas.txt` |
| `viewFilesOpen` | todos (detalle: root) | Cantidad de archivos abiertos y de handles en **todas** las terminales. Root ve además sesión, usuario, modo, hora y ruta actual de cada uno | `viewFilesOpen` |

Cómo funcionan:

- Varias terminales pueden leer el mismo archivo a la vez (varios `READ`). Una escritura
  (`WRITE`, la de `note`) excluye a todos: se rechaza de inmediato con *el recurso
  está abierto por una sesión*, sin esperar.
- Mientras un archivo está abierto, `rm` lo rechaza (incluso para root); `mv` sí funciona y
  el lector sigue leyendo el mismo archivo con su nombre nuevo.
- `less` pide el archivo en bloques de 64 KiB a medida que se avanza, y **cada bloque vuelve a
  revisar los permisos**: si el dueño quita la lectura, `less` muestra *acceso denegado* y solo
  permite salir con `q`.
- `cat` de un directorio es *tipo inválido*; de un link colgante, *el link apunta a un recurso
  que ya no existe*. Los bytes UTF-8 inválidos se muestran como `�` y los caracteres de
  control se neutralizan; el contenido guardado no cambia.
- Si la terminal se cierra o se cae con un archivo abierto, el runtime libera su handle.
- En la consola de un IDE (terminal básica) `less` funciona por líneas: Enter avanza una página
  y `q` + Enter sale.

### Editor de texto (FS-F11)

| Comando | Quién | Qué hace | Ejemplos |
|---|---|---|---|
| `note ruta` | r **y** w en el archivo, x en la ruta | Edita un archivo **existente** como texto UTF-8 (hasta 1 MiB). No crea archivos: primero `touch` | `note notas.txt`, `note docs/atajo` |

Teclas (terminal real):

| Tecla | Acción |
|---|---|
| letras, acentos, emoji | Insertan texto en el cursor |
| `Enter` | Nueva línea |
| `Backspace` / `Supr` | Borra antes / en el cursor (al inicio o al final de una línea, une líneas) |
| `←` `→` `↑` `↓` | Mueven el cursor |
| `Home` / `End` | Inicio / fin de la línea |
| `PgUp` / `PgDn` | Una pantalla arriba / abajo |
| `Tab` | Inserta 4 espacios |
| `Ctrl+X` | Salir. Sin cambios sale directo; con cambios pregunta: `S` guarda, `N` descarta, `Esc` sigue editando |

Cómo funciona:

- El texto se edita **solo en la memoria de esa terminal**; nada se escribe en el disco hasta
  `Ctrl+X` → `S`, que reemplaza el archivo completo en una sola operación atómica (reutiliza
  sus bloques, pide más si crece y libera los que sobran).
- Mientras `note` está abierto, el archivo tiene un handle `WRITE` exclusivo: ningún `cat`,
  `less` ni otro `note` puede abrirlo (*el recurso está abierto por una sesión*) y `rm` lo
  rechaza. `viewFilesOpen` lo muestra con modo `WRITE`.
- El guardado va al **mismo archivo** que se abrió: si alguien lo mueve con `mv` o re-apunta
  el link usado para abrirlo, se sigue guardando en el original. Al guardar se vuelven a
  revisar los permisos (w) sobre su ruta actual.
- Si el guardado falla (sin espacio, permiso quitado, error de disco revertido) el archivo
  **no cambia**, la barra lo explica y el texto sigue en el editor: se puede reintentar,
  seguir editando o descartar. Si se pierde la conexión al guardar, el resultado es
  *desconocido*: se avisa y no se reintenta solo.
- Ctrl+C no sale (la barra recuerda usar Ctrl+X). Si la terminal se cierra con el editor
  abierto, los cambios sin guardar se pierden y el runtime libera el handle.
- Los caracteres de control del archivo se muestran como `?`, pero se guardan sin cambios si
  no se editan. Las líneas largas no se parten: la vista se desplaza a lo ancho.
- En la consola de un IDE (terminal básica) no hay teclas especiales: `note` muestra el
  contenido y lo que se escriba **reemplaza todo el archivo**; una línea con solo `:x`
  termina y luego `S` guarda, `N` descarta o Enter sigue escribiendo.

### Visualización del disco (FS-F12)

| Comando | Quién | Qué muestra |
|---|---|---|
| `infoFS` | cualquier usuario | Volumen (nombre, UUID, capacidad, bloque), espacio por categoría (reservados, índices, datos de directorios/archivos/links, libres) en bloques, bytes y %, una barra de uso, tamaño lógico vs asignado, overhead de índices, fragmentación interna, ocupación de las tablas FCB/usuarios/grupos y sesiones/archivos abiertos |
| `viewFCB ruta` | r en el recurso (para un link, r en su directorio) | El FCB: ID, ruta, tipo, permisos, dueño, grupo, fechas, padre, primer índice, si está abierto; espacio lógico/asignado/fragmentación; la cadena índice → bloques de datos. **No sigue** el link final: muestra el FCB del link |
| `inspectFS vista` | solo root, solo lectura | Las estructuras internas (tabla de abajo) |

| Vista de `inspectFS` | Qué muestra |
|---|---|
| `mbr` | Campos del MBR con su offset y el hex de los bytes 0–511 |
| `superblock` | Campos del superbloque (geometría, regiones, UUID, volumen, estado) y el hex de su cabecera |
| `bitmap [start] [count]` | Mapa de bloques, una letra por bloque (`M` metadatos, `I` índice, `D` datos de directorio, `F` datos de archivo, `L` datos de link, `.` libre), 64 por fila. Por defecto 1024 bloques desde 0; máximo 16384 |
| `block id` | Región, rol, bit del bitmap, FCB dueño y el hex del bloque. Un bloque libre no muestra contenido; en la tabla de usuarios la sal y el hash salen en cero |
| `fcb` | Todos los FCB activos |
| `file ruta` | El recorrido completo: entrada de directorio → FCB → índices → bloques de datos → bit del bitmap de cada bloque |
| `directories [ruta]` | Árbol de directorios desde la ruta (`/` por defecto) con sus entradas y bloques |
| `users` / `groups` | Usuarios (grupos, HOME, creación; nunca sal ni hash) y grupos con sus miembros |
| `sessions` / `runtime` | Conexiones (estado, usuario, directorio actual, handles) y el runtime (estado, PID, puerto, disco; nunca el secreto) |
| `integrity` | Ejecuta de nuevo las validaciones reales del disco (estructura, bloques, jerarquía, identidades) y dice OK o el fallo |

- Todo sale de las estructuras reales del disco en el momento del comando; nada se escribe.
- Las tablas se ajustan al ancho de la terminal (las celdas largas terminan en `~`); con menos
  de 80 columnas el hex usa 8 bytes por fila y el mapa 32 bloques. Si la respuesta superaría
  8 MiB se corta y se avisa.

Reglas generales:

- **Rutas**: absolutas desde `/` o relativas al directorio actual; `.` y `..` permitidos.
  Máximo 4096 bytes por ruta y 255 por nombre. Los nombres con espacios van entre comillas.
- **Nombres de usuario/grupo**: solo minúsculas, dígitos, `_` y `-`, hasta 32 caracteres
  (`^[a-z_][a-z0-9_-]{0,31}$`). El nombre completo sí admite mayúsculas, espacios y Unicode.
- **Permisos**: dos dígitos octales, dueño y grupo (r=4, w=2, x=1). `70` = `rwx---`.
  Si eres el dueño se usa el primer dígito, si no, el del grupo; root no tiene restricciones
  de permisos. Por defecto: directorios y HOMEs `70`, archivos `60`, `/` y `/user` `75`,
  links `77`. Los grupos de un usuario normal son su grupo primario y `users`.
- **Protegidos**: `/`, `/root`, `/user` y los HOMEs no se pueden borrar, mover ni renombrar.
  Su dueño no se puede cambiar; el grupo de `/`, `/root` y `/user` tampoco (el de un HOME sí).
  Sus permisos sí se pueden cambiar con `chmod`.
- `chmod`, `chown` y `chgrp` no cambian la fecha de modificación (solo cambian metadatos).
- `rm` rechaza recursos abiertos por cualquier terminal y directorios que sean el directorio
  actual de alguna sesión. Todas las operaciones son atómicas: si fallan, no cambia nada.

## Varias terminales

```powershell
# Terminal A
java myFileSystem prueba.fs        # inicia el runtime (si no existe) y pide login
# Terminal B (misma carpeta)
java myFileSystem prueba.fs        # se conecta al mismo runtime, sesión independiente
```

Cada terminal tiene su propio usuario y directorio actual. Mientras haya al menos una
conectada existe `prueba.fs.runtime` junto al disco (binario, contiene un secreto: no se
comparte). Al hacer `exit` en la última, el runtime guarda, borra ese archivo y libera el disco.

## Cómo probarlo

**Automático** (desde la raíz del repositorio):

```powershell
.\mvnw.cmd "-Dtest=OperationalFileSystemTest,RuntimeServerTest,CommandLineTest,PagerTest,EditorTest,ReportViewTest" test   # unitarias del FS
.\mvnw.cmd --batch-mode --no-transfer-progress "-Dit.test=RuntimeIT" verify            # JVMs reales
.\mvnw.cmd --batch-mode --no-transfer-progress verify                                  # suite completa
```

**Manual** (dos terminales, desde la distribución extraída):

1. A: `java myFileSystem` → `format` → `useradd ana` → `useradd beto`.
2. B: `java myFileSystem prueba.fs` → login como `ana` → `mkdir docs fotos` → `touch docs/a.txt` → `ls -R`.
3. B: `mkdir x` → `cd x`. A (root): `rm -R /user/ana/x` → *el directorio es el directorio actual de una sesión*.
4. A: `rm /user/ana` → *recurso protegido*. B (ana): `ls -R /` → `/root` aparece *sin acceso*.
5. B: `touch a1.txt` `touch a2.txt` `touch b.txt` → `rm "a?.txt"` → queda solo `b.txt`.
6. B: `mkdir p p/q` → `cd p/q`. A: `mv /user/ana/p /user/ana/r`. B: `pwd` → `/user/ana/r/q`.
7. B: `whereis a.txt /` → encuentra `/user/ana/docs/a.txt` y avisa de los subárboles sin acceso.
8. B (ana): `cd /user/ana/docs` → `ln a.txt atajo` → `ls` muestra `atajo -> a.txt`. `ln docs/a.txt otro` → *no existe* (relativo al directorio del link).
9. B (ana): `chmod 75 /user/ana` → `chmod 75 /user/ana/docs` → `chmod 64 atajo` → `ls` muestra `a.txt` con `rw-r-- 64` y el link sigue en `77`.
10. A: `su beto` → `ln /user/ana/docs/a.txt /user/beto/ref` funciona (r por el grupo `users`). `chmod 60 /user/ana/docs/a.txt` → *acceso denegado* (no es el dueño).
11. A: `su` (root) → `groupadd dev` → `chgrp dev /user/ana` funciona; `chgrp dev /user` → *recurso protegido*; `chown -R beto /user/ana` → *recurso protegido*; `chown beto /user/ana/docs/atajo` cambia solo el link.
12. B (ana): `rm a.txt` → `ls` sigue mostrando `atajo`; `chmod 60 atajo` → *el link apunta a un recurso que ya no existe*.
13. B (ana): `cd /user/ana` → `touch nota.txt` → `cat nota.txt` → *(archivo vacío)*. `cat docs` → *tipo inválido*.
14. A (root): `chgrp users /user/ana` (en el paso 11 quedó en `dev` y beto no podría entrar). B (ana): `chmod 64 nota.txt` → `less nota.txt` (queda abierto).
15. A (root): `viewFilesOpen` → `Archivos abiertos: 1  (handles: 1)` y la fila de ana con `READ`. `rm /user/ana/nota.txt` → *el recurso está abierto por una sesión*.
16. Terminal C: `java myFileSystem prueba.fs` como `beto` → `less /user/ana/nota.txt` (dos lectores a la vez). A: `viewFilesOpen` → `1 (handles: 2)`.
17. `q` en B y en C. C (beto): `viewFilesOpen` muestra solo los totales. A: `viewFilesOpen` → `0 (handles: 0)` y `rm /user/ana/nota.txt` funciona.
18. B (ana): `note carta.txt` → *no existe* (`note` no crea). `touch carta.txt` → `note carta.txt` → escribir `hola`, Enter, `ñandú 😀` → `Ctrl+X` → la barra pregunta → `S` → *Guardado*. `cat carta.txt` muestra las dos líneas.
19. B: `note carta.txt` (queda abierto). A (root): `cat /user/ana/carta.txt` → *el recurso está abierto por una sesión*; `viewFilesOpen` → la fila de ana con `WRITE`; `rm /user/ana/carta.txt` → rechazado.
20. B: escribir algo → `Ctrl+X` → `Esc` (sigue editando) → `Ctrl+X` → `N` → *Cambios descartados*. `cat carta.txt` sin cambios. `note carta.txt` → `Ctrl+X` sin tocar nada → *Sin cambios*.
21. B: `note carta.txt` y escribir algo. A (root): `chmod 40 /user/ana/carta.txt`. B: `Ctrl+X` → `S` → la barra dice *No se guardó: acceso denegado* y el texto sigue ahí. A: `chmod 60 /user/ana/carta.txt`. B: `Ctrl+X` → `S` → *Guardado*.
22. B: `note carta.txt`, escribir algo y **cerrar la ventana** de B. A: `viewFilesOpen` → `0 (handles: 0)` en unos segundos; `cat /user/ana/carta.txt` muestra lo último guardado.
23. B (ana): `infoFS` → los bloques de cada categoría suman el total; `Datos de archivos` crece tras guardar `carta.txt`. `viewFCB carta.txt` → tamaño lógico, bloques, fragmentación y la cadena de índices.
24. B: `less carta.txt` (queda abierto). A (root): `viewFCB /user/ana/carta.txt` → *Abierto: sí, 1 lectura(s)*. `q` en B. C (beto): `viewFCB /user/ana/carta.txt` → *acceso denegado* si el archivo está en `60`; `viewFCB /user/ana/docs/atajo` muestra el FCB del link.
25. A (root): `inspectFS file /user/ana/carta.txt` → entrada → FCB → índice → datos → bits `1 ocupado`. Con el número de un bloque de datos: `inspectFS block <n>` → el hex muestra el texto de la carta.
26. A: `inspectFS bitmap` y `inspectFS bitmap 140 200` → letras `M I D F L .`. `inspectFS block <un bloque .>` → *libre: no se muestra contenido residual*.
27. A: `inspectFS block <inicio de la tabla de usuarios>` (sale en `inspectFS superblock`) → nombres visibles, sal y hash en cero. `inspectFS users`, `groups`, `sessions` (B y C conectados), `runtime` (sin secreto), `mbr`, `fcb`, `directories /user`.
28. A: `inspectFS integrity` → todo `OK`. B (ana): `inspectFS mbr` → *acceso denegado*.
29. `exit` en todas → `prueba.fs.runtime` desaparece. Volver a montar, `ls -R /user/ana` y `cat /user/ana/carta.txt`: todo persiste.

---

# 🧪 Testing y validación

Validaciones automatizadas **reportadas** en el desarrollo del Proyecto II:

| Referencia | Tests | Resultado |
|---|---:|---|
| **Última baseline integrada en `dev` confirmada (A03)** | **1279** | BUILD SUCCESS · 0 failures/errors/skipped |
| **Implementación A04 en `fix/a04-scheduling-numeric-safety`** | **1289** | BUILD SUCCESS · 0 failures/errors/skipped |
| **Proyecto III (FS-F12, incluye las de Proyectos I y II)** | **1454** (1430 Surefire + 24 Failsafe) | BUILD SUCCESS · 0 failures/errors/skipped |

> [!NOTE]
> A04 superó su implementación y Final Diff Audit, pero **su merge hacia `dev` no está
> confirmado en este registro**. Por ello, el total de 1289 no se presenta como
> baseline integrada de `dev` hasta verificar ese merge y su CI.

La cobertura abarca:

- CPU, registers, ASM Parser, Instruction Set y PCB/Context Switching;
- Multi-CPU, Workload Arrivals y diez Scheduling Algorithms;
- Quantum, Preemption transaccional y criterios numéricos extremos;
- Dynamic/Fixed Memory Allocation y protección Kernel/User;
- Paging, Demand Paging, Page Faults y CLOCK;
- Admission, SimulationClock, estadísticas y Timeline;
- JavaFX Controllers, snapshots y configuración de Scheduling/Memory.

Las suites JavaFX se han ejecutado en un entorno gráfico. En el CI Ubuntu actual,
las pruebas que requieren `DISPLAY` pueden omitirse si no hay servidor gráfico;
la habilitación explícita de **Xvfb** sigue siendo una mejora de QA pendiente.

---

# 🌿 GitFlow y DevOps

El desarrollo utiliza branches protegidas de integración y release:

```text
main
  ↑
dev
  ↑
feature/*   fix/*
```

### `main`

Versiones estables y aprobadas. No se desarrolla directamente en esta branch.

### `dev`

Branch de integración de features y fixes previamente revisados.

### `feature/*` y `fix/*`

Branches aisladas para funcionalidades y correcciones, respectivamente.

```text
feature/* o fix/*
       │
       │ Pull Request + Review + CI
       ▼
      dev
       │
       │ Validación de release
       ▼
      main
```

## 🔀 Pull Requests

Se integran mediante PRs revisados; los commits, pushes y merges se realizan
manualmente y se respetan los Rulesets de `dev` y `main`.

## 🤖 Continuous Integration

Los Pull Requests hacia `dev` y `main` ejecutan el required check:

```text
Maven Build & Test
GitHub Actions · Ubuntu · Eclipse Temurin 25
./mvnw --batch-mode --no-transfer-progress verify
```

Además corre el job `Windows compatibility` (Windows · Temurin 25 · `mvnw.cmd verify`),
que valida el sistema de archivos y sus procesos reales en Windows.

> [!IMPORTANT]
> Un CI verde confirma las pruebas que realmente se ejecutaron. Las suites de
> JavaFX que dependen de `DISPLAY` requieren configuración gráfica adicional
> en el runner para garantizar su ejecución en Linux.

---

# ✅ Objetivos alcanzados

### Proyecto I — Base del simulador

- ✅ ASM Parser, Execution Engine, registers, PCB y Context Switching.
- ✅ Main Memory, Secondary Storage, filesystem e interrupciones simuladas vigentes.
- ✅ Job List, Admission, lifecycle, snapshots y JavaFX dashboard.

### Proyecto II — Multi-CPU, Scheduling y Memory Management

- ✅ 1–5 CPU, capacidad por CPU, Fixed CPU Affinity y Global SimulationClock.
- ✅ Una instrucción por CPU y Global Step; Logical PC canónico desde 4096.
- ✅ Arrival Time, Workload múltiple y edición posterior a Load (A01).
- ✅ Diez CPU Scheduling Algorithms: FCFS, SPN, SRT, RR, HRRN, Priority,
  Lottery, Guaranteed, Selfish RR y MLFQ.
- ✅ MLFQ con Queue Levels y Quantum configurables (A03).
- ✅ Dynamic Allocation (First/Next/Best Fit) y Fixed Partitioning (Equal/Unequal).
- ✅ Fully Resident Paging, Demand Paging y CLOCK / Second-Chance.
- ✅ Preemption transaccional y rollback local coherente (A02).
- ✅ Statistics, resultados acumulados y visualizaciones CPU/Memory/Timeline.
- ✅ Numeric Safety de SRT, HRRN, Guaranteed y Selfish RR implementada y
  verificada en la rama de A04; **integración en `dev` por confirmar**.


# ℹ️ Decisiones y consideraciones

### Virtual Memory

Se conservan los mecanismos de residencia/suspensión del proyecto original
junto con Paging, Demand Paging y reemplazo CLOCK del Proyecto II.

### Scheduling

Las diez políticas son seleccionables; **no se reemplaza FCFS por un Scheduler
global único**. Cada CPU administra su Ready Queue y su política local.

### Swap

`swapOut()` y `swapIn()` representan operaciones del modelo de residencia;
no realizan swapping sobre la memoria física del sistema anfitrión.

### Step

```text
1 Step = 1 segundo lógico global
1 CPU = máximo 1 instrucción por Step
```

No existen pesos distintos por instrucción. Un Page Fault o Context Switch no
representa por sí solo un tick adicional de CPU.

### Statistics

El tiempo lógico de simulación y el `Wall-Clock Time` son métricas distintas.
Turnaround, Response, Waiting y Tr/Ts se derivan de eventos lógicos y del Burst.

### Host filesystem

Las system calls simuladas no escriben en el filesystem real del anfitrión.

### Funcionalidades retiradas

No se mantiene el antiguo **Binary Decoder** ni `INT 09H` / Simulated Keyboard.
Fueron retirados del alcance académico vigente.

---

<div align="center">

## 🎓 Operating System Simulator · Proyectos I, II y III

**Principios de Sistemas Operativos**

**Tecnológico de Costa Rica**

**Raúl Alfaro Rodríguez · Diego Araya Ureña**

<br>

Desarrollado con ☕ Java · JavaFX · Maven · JUnit · PlantUML · GitHub Actions

</div>
