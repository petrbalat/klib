# Kontrola zdraví spravovaných procesů (health check)

**Status**: Implementováno
**Modul**: `spring-boot-process`
**Autor**: Petr Balat
**Datum**: 2026-11-10 (revize 2026-12-04)
**Související**: CDC `client/` (`mpv` v VIDEO/AUDIO/IMAGE/RTSP/MIXED_MODE/DIRECTORY, `chromium` v HTML/RSS/ALERT_BROADCAST)

---

## Přehled

### Stručný popis
Watchdog `DefaultManagedProcess` dříve poznal jen to, že proces **skončil**. Tento feature přidává volitelnou kontrolu zdraví
a `beforeStart` hook: aplikace k procesu připojí sondu, watchdog ji pravidelně volá mimo své vlákno a proces, který opakovaně
neodpovídá, nepostupuje nebo ohlásí deterministické selhání (`ProbeResult.Fatal`), ukončí a restartuje stejnou cestou jako po pádu.
Součástí jsou obecné sondy bez spolupráce aplikace (`responds`, `progresses`, `fileActivity`, `outputActivity`) a integrační testy
v `dockerTest` se skutečným Chromium i `mpv`.

### Motivace
- Chromium po pádu rendereru („Aw, Snap!“) nebo zaseknutém JavaScriptu dál žije — obrazovka stojí, watchdog nic nevidí.
- Přehrávač (`mpv`) se zamrzlým streamem/obrazem, proces zablokovaný na mrtvém síťovém mountu nebo v deadlocku je pro watchdog zdravý.
- LibreOffice zaseknutý při startu na dialogu se hlásí jako `Running`, i když nikdy nic nezobrazí.
- Před restartem Chromia / `mpv` / LibreOffice je potřeba uklidit pozůstatky po pádu (`DevToolsActivePort`, IPC socket, `.~lock.*`),
  což dříve šlo jen před prvním startem.
- Kiosk nikdo ručně neopraví; bez detekce zůstane obsah stát do konce plánu.

### Cíle
- Detekce zatuhnutí u dlouho běžících procesů i u segmentů cyklu, se zabitím a restartem přes stávající `RestartPolicy`.
- Rozlišení příčiny restartu (`ExitCause`: `Exited`, `LaunchFailed`, `Unhealthy`) ve stavu, událostech a metrikách.
- Signál „proces je připraven“ (první úspěšná sonda → `ProcessHealth.Healthy`), s častějším sondováním při startu (`startupEvery`).
- `beforeStart { }` na `CommonProcessBuilder` volané před prvním startem i každým restartem.
- Stavová `RunProbe : AutoCloseable` pro sdílené spojení (WebSocket, Unix socket) s deterministickým úklidem v `finally`.
- Bez health checku se chování knihovny nemění.

### Mimo rozsah
- Sondy pro konkrétní aplikace (CDP pro Chromium, IPC pro `mpv`) — patří do konzumenta (CDC `client/`), klib dodá mechanismus
  (testy v klib obsahují vlastní testovací sondy bez nových závislostí).
- Kontrola **obsahu** (stránka zobrazuje chybu sítě, černý obraz u zdravého procesu).
- `runProcess` — má vlastní `timeout`.
- Nové vlastnosti `klib.process.*` — parametry kontroly se liší podle sondy, výchozí hodnoty jsou v kódu.
- `cpuActivity` — v první verzi vyřazena (na RPi s `--hwdec=drm,v4l2m2m` má video nízké CPU a zamrzlý JS v Chromiu má 100 % CPU).

---

## Analýza

### Jak to funguje v jádru (`HEAD e427ef3`)
- `DefaultManagedProcess.Run.watch` čeká na `proc.onExit().await()` wrapperu `unshare` (`DefaultManagedProcess.kt`).
  Wrapper končí s hlavním příkazem (PID 2 v namespace; `tini -g` předá jeho kód).
- `Launched.awaitStarted` při startu jen ověří, že `tini` má potomka (do 5 s).
- `SegmentCyclePlayer.playSegment` zkrátí segment jen při `GaveUp`, tedy opět při konci procesu.
- `isAlive` = žije wrapper.
- Veřejné API je sjednoceno v `cz.petrbalat.klib.process`, implementace (`DefaultManagedProcess`, `DefaultProcessGroup`, `ProcessSpec`,
  `SegmentCyclePlayer`) jsou `internal`.

### Nálezy

| # | Nález | Dopad |
|---|---|---|
| H1 | `Running` znamená „forknuto“, ne „připraveno“ | start zaseknutý na dialogu vypadá jako zdravý běh; konzument nemá na co navázat akce po startu |
| H2 | Smrt nebo zamrznutí pomocného procesu v namespace není vidět (renderer, GPU proces) | „Aw, Snap!“ do konce plánu |
| H3 | JVM nemá k procesu kanál — stdin je zavřený, výstup jde přes OS redirect | kontrola musí jít bokem: soubor, socket, localhost TCP/HTTP/WS |
| H4 | Exit kód po zabití je 137/143 | zabití kvůli zatuhnutí by bez dalšího pole nešlo odlišit od OOM killeru |
| H5 | Segmenty cyklu se ze zatuhnutí léčí samy, nejpozději po délce segmentu | priorita je u dlouho běžících procesů; u segmentů jde o zkrácení černé pauzy |

K H3: namespace odděluje jen PID, mount a user. Síť je sdílená (localhost TCP — CDP), souborový strom je stejný
(Unix socket — mpv IPC) a `ProcessHandle.descendants()` z JVM vidí celý strom namespace.

### Varianty

| Varianta | Pro | Proti |
|---|---|---|
| A) Sonda ve watchdogu klib: nezdravý proces watchdog zabije a pokračuje běžnou cestou restartu | jedno místo; platí pro `ManagedProcess`, skupiny i segmenty; počítadlo restartů, události a metriky zůstávají jednotné | změna jádra knihovny |
| B) Konzument si proces hlídá sám a volá `stop()` + `start()` | bez změny klib | druhá vrstva restartů mimo `RestartPolicy`; každý konzument řeší souběh se `stop()` znovu; segmenty to neumí |
| C) Jen obecné heuristiky v klib (CPU, výstup), bez sond aplikace | nulová práce pro konzumenta | „Aw, Snap!“ ani zaseknutou stránku nepozná; falešné poplachy u statického obsahu |

Doporučení: **A**, s obecnými sondami (`responds`, `progresses`, `fileActivity`, `outputActivity`) jako hotovými stavebními kameny.

### Jak poznat zatuhnutí

Univerzální způsob neexistuje. Sondy jsou dvou druhů a obě se převedou na stejné rozhraní vracející `ProbeResult`:

| Druh | Otázka | Příklady |
|---|---|---|
| odpovídá (`responds`) | „Reaguje proces na dotaz?“ | CDP `Runtime.evaluate("1")`, `Inspector.targetCrashed` (`Fatal`) |
| postupuje (`progresses`) | „Změnilo se něco od minulé kontroly?“ | `time-pos` z mpv IPC, velikost/mtime logu (`fileActivity` / `outputActivity`) |

---

## Specifikace

### Dotčené soubory (`spring-boot-process/src/main/kotlin/cz/petrbalat/klib/process/`)

| Soubor | Změna |
|---|---|
| `HealthCheck.kt` (nový) | `HealthCheck`, `HealthProbe`, `RunProbe`, `ProbeResult`, `ProcessRun`, `ProcessHealth`, `ExitCause` |
| `HealthProbes.kt` (nový) | `responds`, `progresses`, `fileActivity`, `outputActivity`, `OutputActivityProbe` |
| `internal/HealthTracker.kt` (nový) | internal počítání prahů, bez procesů a času (vzor `RestartBudget`) |
| `ProcessGroups.kt` | `ManagedProcess.health`, `ExitCause` v `GiveUp`, `ProcessState.Restarting`, `ProcessState.GaveUp`, `ProcessRestartedEvent` |
| `internal/ProcessSpec.kt` | `health: HealthCheck? = null`, `beforeStart: (() -> Unit)? = null` |
| `ProcessDsl.kt` | `CommonProcessBuilder.health`, `beforeStart { }`, `healthCheck(…)` — platí pro proces skupiny i segment |
| `internal/DefaultManagedProcess.kt` | monitor ve watchdogu přes `select`, `health: StateFlow<ProcessHealth>`, `beforeStart`, `resetIfStable` jen nad zdravým časem |
| `internal/DefaultProcessGroup.kt` | předání `s.cause` do `GiveUp` |
| `internal/SegmentCyclePlayer.kt` | text logu podle `GaveUp.cause` |
| `autoconfigure/ProcessEventPublisher.kt` | předání `restarting.cause` do `ProcessRestartedEvent` |
| `autoconfigure/MicrometerProcessMetrics.kt` | tag `cause` u `klib.process.restarts` i `klib.process.gave_up` |

### Veřejné API

```kotlin
enum class ExitCause(val tag: String) {
    Exited("exited"),
    LaunchFailed("launch_failed"),
    Unhealthy("unhealthy"),
}

sealed interface ProbeResult {
    data object Healthy : ProbeResult
    data class Unhealthy(val reason: String? = null) : ProbeResult
    /** Deterministické selhání (Aw, Snap!, mpv idle) — zabít hned bez čekání na [HealthCheck.failures]. */
    data class Fatal(val reason: String) : ProbeResult
}

/** Kontrola zdraví procesu — součást interního `ProcessSpec`; null = jen hlídání konce procesu jako dosud. */
class HealthCheck(
    val probe: HealthProbe,
    /** prodleva mezi sondami po rozběhu (od konce jedné do začátku další) */
    val every: Duration = 10.seconds,
    /** sonda bez výsledku do limitu = neúspěch */
    val timeout: Duration = 5.seconds,
    /** neúspěchů v řadě → proces je nezdravý */
    val failures: Int = 3,
    /**
     * Rozběh: do prvního úspěchu se neúspěchy nepočítají (kromě [ProbeResult.Fatal]).
     * Bez úspěchu do [startup] od startu je proces nezdravý.
     * [Duration.ZERO] = počítá se hned od 1. sondy podle [failures], [Duration.INFINITE] = bez limitu rozběhu.
     */
    val startup: Duration = 30.seconds,
    /** prodleva mezi sondami během rozběhu (do prvního úspěchu) — zrychluje signál připravenosti */
    val startupEvery: Duration = minOf(every, 1.seconds),
)

/** Pro každý běh procesu (i po restartu) vzniká nová [RunProbe] — smí držet stav běhu a spojení. */
fun interface HealthProbe {
    fun attach(run: ProcessRun): RunProbe
}

fun interface RunProbe : AutoCloseable {
    /** Výjimka nebo překročení [HealthCheck.timeout] se vyhodnotí jako [ProbeResult.Unhealthy]. */
    suspend fun check(): ProbeResult
    override fun close() {}
}

/** Jeden běh procesu, jak ho vidí sonda (`ProcessSpec` zůstává `internal`). */
class ProcessRun internal constructor(
    val name: String,
    val logFile: File?,
    /** wrapper `unshare`; strom namespace = `process.descendants()` */
    val process: ProcessHandle,
    val restarts: Int,
    private val startedAt: TimeMark = TimeSource.Monotonic.markNow(),
) {
    val pid: Long
    val uptime: Duration
}

sealed interface ProcessHealth {
    /** bez health checku, před startem, mezi restarty, po zastavení */
    data object Unchecked : ProcessHealth
    /** běží, sonda ještě neuspěla */
    data object Starting : ProcessHealth
    data object Healthy : ProcessHealth
    /** neúspěchy v řadě, zatím pod prahem */
    data class Failing(val failures: Int, val reason: String? = null) : ProcessHealth
}
```

Validace v `HealthCheck.init`: `every` kladné a konečné, `timeout` kladné a konečné, `failures >= 1`, `startup >= 0`, `startupEvery` kladné a konečné.
`HealthCheck` není data class (nese lambdu); `toString` vypíše jen parametry.

Změny stávajících typů v `ProcessGroups.kt` — nové parametry jsou poslední a mají výchozí hodnotu, zdrojová kompatibilita zůstává:

```kotlin
data class GiveUp(val name: String, val restarts: Int, val logFile: File? = null, val cause: ExitCause = ExitCause.Exited)

sealed interface ProcessState {
    …
    data class Restarting(val restarts: Int, val exitCode: Int?, val cause: ExitCause = ExitCause.Exited) : ProcessState
    data class GaveUp(val restarts: Int, val cause: ExitCause = ExitCause.Exited) : ProcessState
}

class ProcessRestartedEvent(
    val owner: String,
    val groupId: String,
    val name: String,
    val restarts: Int,
    val exitCode: Int?,
    val cause: ExitCause = ExitCause.Exited,
)

interface ManagedProcess {
    …
    val health: StateFlow<ProcessHealth>
}
```

`exitCode` zůstává skutečný kód wrapperu: `Exited` → kód procesu, `LaunchFailed` → null (jako dnes), `Unhealthy` → kód
po zabití (143 / 137).

### Hotové sondy (`HealthProbes.kt`)

```kotlin
/** „odpovídá“ — bez stavu */
fun responds(check: suspend (ProcessRun) -> Boolean): HealthProbe

/** „postupuje“ — vzorek se musí lišit od předchozího nenulového vzorku téhož běhu; první nenulový vzorek je úspěch, null neúspěch bez přepsání posledního vzorku */
fun progresses(sample: suspend (ProcessRun) -> Any?): HealthProbe

/** soubor se od minulé sondy změnil (délka nebo nanosekundový mtime); zkrácení při rotaci je také změna, chybějící soubor neúspěch */
fun fileActivity(file: File): HealthProbe

/** `fileActivity` nad logem procesu (`ProcessRun.logFile`); bez `logTo` / `logToFile` → `IllegalStateException` při sestavení specu */
fun outputActivity(): HealthProbe
```

### DSL (`CommonProcessBuilder` — proces skupiny i `segment { }`)

```kotlin
var health: HealthCheck? = null

/** Úklid nebo příprava před každým spuštěním procesu (i před každým restartem). */
fun beforeStart(block: () -> Unit)

fun healthCheck(
    probe: HealthProbe,
    every: Duration = 10.seconds,
    timeout: Duration = 5.seconds,
    failures: Int = 3,
    startup: Duration = 30.seconds,
    startupEvery: Duration = minOf(every, 1.seconds),
)

/** zkratka pro `healthCheck(responds(check), …)` */
fun healthCheck(
    every: Duration = 10.seconds,
    timeout: Duration = 5.seconds,
    failures: Int = 3,
    startup: Duration = 30.seconds,
    startupEvery: Duration = minOf(every, 1.seconds),
    check: suspend (ProcessRun) -> Boolean,
)
```

### Chování watchdogu

Monitor je dítě korutiny `awaitEnd` ve watchdogu a žije jen po dobu jednoho běhu procesu. Monitor proces **nikdy sám nezabíjí** —
při selhání jen dokončí `unhealthySignal: CompletableDeferred<String>` a skončí; o `terminate` se stará výhradně `awaitEnd` po `select`
(odpadá race condition mezi zabitím z monitoru a předčasným probuzením `onExit()`):

```kotlin
// Run.awaitEnd
val decided = select<ExitCause> {
    exitDeferred.onAwait { ExitCause.Exited }
    unhealthySignal.onAwait { reason ->
        logger.warn("Process {} ({}) is unhealthy ({}) — terminating", spec.name, started.process.pid(), reason)
        ExitCause.Unhealthy
    }
}
monitor.cancelAndJoin()
if (decided == ExitCause.Unhealthy) {
    started.terminate(spec.gracefulStop)
}
exitDeferred.await()
```

1. Před startem běhu: `spec.beforeStart?.invoke()`.
2. Start běhu (`launchProcess`): těsně **před** `setState(Running)` se synchronně nastaví `_health = Starting` (resp. `Unchecked`, není-li `health`).
3. Smyčka monitoru: `delay(nextDelay)` (`startupEvery` v rozběhu, pak `every`) → sonda na sdíleném `virtualThreadDispatcher` s limitem `timeout` → `HealthTracker.record(result, uptime)` → zápis do `health`.
4. Výsledek `Decision.Unhealthy(reason)`: dokončí `unhealthySignal`, `awaitEnd` zruší a počká na `monitor` (`finally` zavolá `probe.close()`), pak zavolá `started.terminate(spec.gracefulStop)` a `exitDeferred.await()`.
5. Watchdog pokračuje stávající cestou: `budget.resetIfStable(stableDuration)` (jen je-li běh `everHealthy`, z nejdelšího souvislého zdravého úseku) → `budget.next()` → `_health = Unchecked` → `Restarting(restarts, exitCode, cause = Unhealthy)` → `delay` → `relaunch` (`beforeStart` + start). S vyčerpaným limitem nebo `RestartPolicy.NEVER` → `_health = Unchecked`, `GaveUp(restarts, cause = Unhealthy)`.
6. `Stopped` → `_health = Unchecked`.

`HealthTracker` (`internal`, čistá logika):

| Vstup | Stav před | Výsledek |
|---|---|---|
| `Healthy` | cokoli | `Healthy`, řada neúspěchů = 0, rozběh končí |
| `Fatal` | cokoli | `Decision.Unhealthy(reason)` ihned |
| `Unhealthy` | zatím žádný úspěch, `startup > 0`, `uptime < startup` | `Starting` (nepočítá se) |
| `Unhealthy` | zatím žádný úspěch, `startup > 0`, `uptime >= startup` | `Decision.Unhealthy` — nerozběhl se |
| `Unhealthy` | už byl úspěch nebo `startup == 0`, řada + 1 < `failures` | `Failing(řada, reason)` |
| `Unhealthy` | už byl úspěch nebo `startup == 0`, řada + 1 >= `failures` | `Decision.Unhealthy` — opakovaně selhal |

### Pravidla pro sondy

- Sonda běží na sdíleném `virtualThreadDispatcher` **mimo strukturu watchdogu** (stejně jako `detachedScope` v `SegmentCyclePlayer`) — nikdy
  pod zámkem `DefaultManagedProcess` / `DefaultProcessGroup` a nikdy na vlákně watchdogu.
- Po `timeout` se čekání přeruší, úloha sondy se zruší a výsledek je `ProbeResult.Unhealthy`. Blokující sonda, která na zrušení nereaguje,
  doběhne stranou; dokud běží, **nová se nespustí** a každý interval je `Unhealthy("previous probe still blocked")`. Log WARN jednou za sérii.
- Výjimka ze sondy nebo z `attach` je neúspěch, watchdog kvůli ní neskončí. `CancellationException` se znovu vyhodí (po zachycení
  `TimeoutCancellationException` vždy `currentCoroutineContext().ensureActive()`).
- V `finally` monitoru se vždy volá `probe.close()` (odblokuje a uklidí otevřené sokety/klienty).
- `stop()` a zrušení scope monitor zruší; `stop()` na blokující sondu z `virtualThreadDispatcher` nečeká, ale `probe.close()` doběhne.
- Mezi restarty a po `GaveUp` / `Stopped` se sonda nevolá.

### Ukončení nezdravého procesu

`terminate(spec.gracefulStop)`: SIGTERM vnitřnímu `tini`, po lhůtě SIGKILL wrapperu a tím celého namespace.
Chromium s mrtvým rendererem SIGTERM zpracuje a uklidí profil; úplně zamrzlý proces ho nezpracuje a restart se
zpozdí o `gracefulStop`.

### Stav, události, metriky

- `health` je **samostatný** `StateFlow`, ne součást `ProcessState`. Přepnutí `Healthy` ↔ `Failing` tak nevolá `onStateChange`.
- `health.first { it == ProcessHealth.Healthy }` je signál „proces je připraven“ (H1).
- Skupina a registr: `Restarting.cause` a `GiveUp.cause` projdou stávajícími háčky (`onRestarting`, `onGaveUp`, `ProcessGroupsListener`).
- `ProcessRestartedEvent.cause`; nová událost nevzniká.
- Micrometer: `klib.process.restarts` i `klib.process.gave_up` mají tag `cause` (`exited` / `launch_failed` / `unhealthy`),
  předregistrovaný pro všechny tři hodnoty `ExitCause`.
- Logy anglicky: `Starting → Healthy` a `Failing → Healthy` INFO, neúspěch po rozběhu WARN, neúspěch během rozběhu DEBUG.

### Segmenty cyklu

`health` i `beforeStart` cestují ve `ProcessSpec`; `playSegment` dělá `spec.copy(restart = RestartPolicy.NEVER)`, kontrola tedy zůstane.
Nezdravý segment → `GaveUp(cause = Unhealthy)` → stávající větev „skončil dřív“ → `probe.close()` v `finally` → další segment
(nejdřív po `minSegment`). Mění se jen text logu podle `cause`.

---

## Testy

Styl beze změny: skutečné procesy, reálný čas, krátké intervaly (`every = 100 ms`, `startupEvery = 50 ms`, `timeout = 200 ms`,
`gracefulStop = 150 ms`), čekání přes `StateFlow.await { }`.

### Bez procesů (běží všude, i na hostu)

- **`HealthTrackerTest`**: řada neúspěchů, `Fatal` (v `Starting` i `Healthy`), rozběh před/po `startup`, `startup = ZERO`, `startup = INFINITE`, validace parametrů `HealthCheck`.
- **`HealthProbesTest`**: `responds`, `progresses` (včetně `null` bez přepsání posledního vzorku, izolace mezi `attach`), `fileActivity` (růst, beze změny, zkrácení, chybějící, znovu vytvořený).
- **`ProcessDslTest`**: `healthCheck` (obě přetížení), `beforeStart`, `outputActivity()` před/po `logTo`/`logToFile` a selhání bez logu.

### Mechanika watchdogu — `ManagedProcessHealthTest` (`@RequiresPidNamespace`, `dockerTest`)

- zdravý proces se nerestartuje (`Running(0)`, `Healthy`)
- nezdravý proces zabit a restartován (`Restarting(1, cause = Unhealthy)`), starý strom (`forker.sh`) uklizený
- ojedinělý neúspěch pod prahem nezabije (`Failing(1)` → `Healthy`)
- neúspěchy během rozběhu před `startup` nezabijí, `startupEvery` zajistí rychlé `Healthy`
- nevyběhnutí do `startup` → restart (`cause = Unhealthy`)
- `ProbeResult.Fatal` → okamžitý restart bez čekání na `failures` (v `Starting` i `Healthy`)
- visící sonda ignorující zrušení → timeout jako neúspěch, nejvýš 1 pokus souběžně, `stop()` hned, neblokuje další běh
- výjimka ze sondy a z `attach` → watchdog přežije a po prahu restartuje
- `stop()` během sondy → `Stopped`, `health = Unchecked`, bez další sondy
- `RestartPolicy.NEVER` + nezdravý → `GaveUp(cause = Unhealthy)`, `onStateChange` jednou, namespace uklizený
- `ignore-term.sh` + nezdravý → eskalace na SIGKILL, pak restart
- `RunProbe.close()` voláno při pádu, `Unhealthy`, `stop()` i `GaveUp`
- `beforeStart` voláno před prvním startem i před každým restartem
- `resetIfStable` při nedosažení `Healthy` (`startup >= stableRun`) nevynuluje budget; po dostatečně dlouhém `Healthy` úseku ano
- pád procesu s health checkem → `cause = Exited`; rychlý exit po `Unhealthy` → vždy `cause = Unhealthy`
- přechody `health`: `Unchecked → Starting → Healthy → Failing(1) → Unchecked → Starting → Healthy → Unchecked`
- skutečné zamrznutí `heartbeat.sh` (`kill -STOP`) + `outputActivity()` → eskalace na SIGKILL → restart do `Healthy`

### Skupina, cyklus, autokonfigurace (`dockerTest`)

- **`ProcessGroupTest`**: `onRestarting`, `onGaveUp` a `ProcessGroupListener` dostanou `cause = Unhealthy`.
- **`SegmentCyclePlayerTest`**: zamrzlý segment skončí před svou délkou (po `minSegment`), pokračuje další segment, `RunProbe.close()` se zavolá.
- **`ProcessAutoConfigurationTest`**: `ProcessRestartedEvent.cause`, `ProcessGaveUpEvent.giveUp.cause`, Micrometer tag `cause` na `restarts` i `gave_up`.

### Skutečné Chromium a mpv (`@RequiresDockerTestImage`)

- **`ChromiumProcessTest`** (sonda přes pure-JDK `HttpClient` + `WebSocket`, `Runtime.evaluate("1")` a `Inspector.targetCrashed`):
  - zamrzlý browser (`kill -STOP`) → eskalace na SIGKILL → `beforeStart` smaže `DevToolsActivePort` → restart do `Healthy`;
  - zabitý renderer (`kill -9` = „Aw, Snap!“) při živém browseru → restart do `Healthy`;
  - zamrzlý renderer (`kill -STOP`) při živém browseru → `Runtime.evaluate` timeout → restart do `Healthy`.
- **`MpvProcessTest`** (`mpv` přidán do `src/dockerTest/Dockerfile`, čistý JDK `UnixDomainSocketAddress` + neblokující `SocketChannel`):
  - zdravé přehrávání (`time-pos` přes `progresses`) → `Healthy`, bez restartu;
  - pauza přes IPC (živé `mpv`, `time-pos` stojí) → `Restarting(cause = Unhealthy)` → čistý SIGTERM → `beforeStart` smaže socket → restart do `Healthy`;
  - zamrzlé `mpv` (`kill -STOP`) → IPC timeout → eskalace na SIGKILL → restart do `Healthy`.

---

## Implementační poznámky

- Monitor musí zachytit všechny výjimky sondy i `attach`; neošetřená by zrušila `coroutineScope` běhu a watchdog by skončil stavem `Stopped`.
- `ProcessSpec` je data class a `health` / `beforeStart` nesou lambdy — rovnost specu se u nich řídí identitou instancí.
- `ProcessSpec.toString` vypíše parametry kontroly, ne lambdu `beforeStart`.
- Wrapper, který neskončí ani po SIGKILL, watchdog dál čeká na jeho konec.
- Zpětná kompatibilita: bez `health` se nespouští žádná korutina navíc a `Restarting` / `GaveUp` mají `cause = Exited` nebo `LaunchFailed`.

---

## Rozhodnutí (uzavřené otázky)

- **Lhůta při zabití nezdravého procesu**: používá se `spec.gracefulStop` (Chromium uklidí profil na SIGTERM, u zamrzlého je 5 s akceptovatelné).
- **`cpuActivity` v první verzi**: nezařazovat (nefunguje spolehlivě pro HW dekódované video v `mpv` ani zacyklený JS v Chromiu).
- **Výchozí hodnoty v `klib.process.health.*`**: ne, parametry jsou specifické pro konkrétní sondu.
- **Sondy na socket v klib**: ne, holý TCP/Unix `connect()` projde i u procesu zastaveného `SIGSTOP` — konzument používá aplikační sondy (CDP, IPC).
- **Stav zdraví ve skupině / událost při `Failing`**: ne, stačí `ManagedProcess.health` a `cause` u restartu / vzdání se.
- **Návaznost na restart budget**: nečekat na vnější politiku backoffu; rovnou počítat `resetIfStable` jen z `Healthy` času běhu.

---

## Historie změn

### 2026-12-04
- Revize návrhu po refaktoringu API (`e427ef3`) a pro potřeby CDC (`mpv` + `chromium`): `ProcessRun` bez `ProcessSpec`,
  `ProbeResult` (`Healthy`/`Unhealthy`/`Fatal`), `RunProbe : AutoCloseable`, `beforeStart { }`, `startupEvery`, deterministický
  `select` ve watchdogu, `resetIfStable` jen nad `Healthy` dobou, vyřazení `cpuActivity`, povinné `dockerTest` testy na Chromium
  renderer a `mpv` IPC.

### 2026-11-10
- Vytvoření dokumentu z analýzy `spring-boot-process` (čtení kódu, bez spuštění testů)
