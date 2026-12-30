# BtPrinter

Print from Android to a Bluetooth ESC/POS receipt printer. Built for the Adesso NuPrint 320.

- `btprinter/`: the reusable library. It has no third-party dependencies.
- `app/`: a sample app that uses it.

## Reuse it in another app

1. Copy the `btprinter` folder into your project.
2. Add `include(":btprinter")` to `settings.gradle.kts`.
3. Add `implementation(project(":btprinter"))` to your app's dependencies.

The library's manifest already declares the Bluetooth permissions. Your app still has to ask the user for them (example 1).
The project uses Android Gradle Plugin 9, which has Kotlin built in. On version 8, also apply the Kotlin Android plugin in `btprinter/build.gradle.kts`.

## Examples

### 1. Ask for permission

```kotlin
if (!BtPermissions.granted(this)) requestPermissions(BtPermissions.required, 1)
```

### 2. Find printers

```kotlin
val scanner = PrinterScanner(context)
scanner.start(
    onFound = { p -> println("${p.name} (${p.shortId}) ${p.rssi} dBm") },
    onDone = { error -> println(error ?: "Finished") },
)
```

With multiple identical printers in the same room, sort by `p.rssi` descending (closest first) and show `p.shortId` (the last 4 hex characters of the unique Bluetooth MAC address). Once set up, `PrinterManager` reconnects strictly by MAC address so phones never collide.

### 3. Connect once, then automatically

Keep one `PrinterManager` in your Application class:

```kotlin
class MyApp : Application() {
    lateinit var printer: PrinterManager
    override fun onCreate() {
        super.onCreate()
        printer = PrinterManager(this).apply { start() } // connects to the saved printer, if any
    }
}
```

Call this once, when the user picks a printer:

```kotlin
printer.setUp(found.name, found.address)                         // Bluetooth LE, no PIN
printer.setUp(found.name, found.address, ConnectionType.CLASSIC) // classic Bluetooth (SPP)
```

From then on it connects when the app opens and after every drop. It waits 1, 2, 4, 8, then 10 seconds between
tries and never gives up. It also reconnects when Bluetooth is switched back on.
Call `printer.start()` in your activity's `onStart()` too, to skip a countdown when the user returns.

### 4. Show the connection stage

```kotlin
printer.onStateChanged = { s ->
    when (s) {
        PrinterState.NotSetUp -> show("Choose a printer")
        is PrinterState.Connecting -> show("Connecting...")
        is PrinterState.Connected -> show(s.status?.problem ?: "Connected to ${s.printer.name}") // out of paper, cover open
        is PrinterState.Waiting -> show(s.problem.message) // s.retryAt = time of the next try
    }
}
```

### 5. Print a receipt

```kotlin
val data = EscPos(width = 48) // 48 characters for 80 mm paper, 32 for 58 mm
    .align(EscPos.Align.CENTER).size(2, 2).line("MY STORE").size()
    .align(EscPos.Align.LEFT)
    .row("2 x Coffee", "$9.00")
    .divider()
    .bold(true).row("TOTAL", "$9.00").bold(false)
    .qr("ORDER-123")
    .feed()
    .build()

printer.print(data) { stage ->
    when (stage) {
        PrintStage.WaitingForPrinter -> show("Prints when the printer is back")
        is PrintStage.Sending -> showProgress(stage.sent, stage.total)
        PrintStage.Done -> show("Sent")
        is PrintStage.Failed -> show(stage.message)
    }
}
```

- If the printer is offline, the job waits up to 60 seconds (`waitMs`), then fails.
- Cover and paper are checked before and after each job.
- A job that breaks off halfway is not repeated by itself, because that could print it twice.
- `Done` means the printer took the data and reported no problem. It cannot prove the paper came out.
- **Hardware status on the NuPrint 320:** standard `DLE EOT 1–4` always return `00`, so `PrinterManager` also queries the
  printer's extended registers (`DLE EOT 5`, `8`, `9`) for real-time **out-of-paper**, **cover-open**, **battery bars (0–4)**,
  and **charging** state *before* anything prints. For other printers that return all `00`s, the timing fallback in
  `PrinterStatus.kt` still applies.

### 6. Animated receipt

Copy `ReceiptPrinterView.kt` and `ReceiptBitmap.kt` from the sample app. `MainActivity.print()` shows how to connect
it to a job: `add(receipt)`, then `progress()`, `finish {}` or `fail()`.

### 7. Use the connection without PrinterManager

Every call blocks, so run this on a background thread.

```kotlin
BlePrinterTransport(context, device).use { t ->
    t.connect()
    t.write(EscPos().line("Hello").feed().build())
}
```

### 8. Another BLE printer with different UUIDs

```kotlin
BlePrinterTransport(context, device, serviceUuid = ..., writeUuid = ..., notifyUuid = ...)
```

`PrinterScanner` only lists printers that advertise service `18F0`, so change its filter too.

## NuPrint 320 Bluetooth details

| | UUID |
|---|---|
| BLE print service | `18F0` |
| Send data | `2AF1` |
| Replies | `2AF0` |
| Classic serial port (SPP) | `00001101-0000-1000-8000-00805F9B34FB` |

### Extended hardware status registers (reverse-engineered)

Standard `DLE EOT 1–4` (`10 04 01..04`) always return `0x00` on the NuPrint 320. Real sensor and power status are exposed on extended `DLE EOT` registers:

| Command | Hex | Decoded bits |
|---|---|---|
| `DLE EOT 5` | `10 04 05` | Base `0x3x`: bit 0 (`0x01`) = paper present (`0` = out), bit 1 (`0x02`) = cover open, bit 3 (`0x08`) = charger plugged in |
| `DLE EOT 8` | `10 04 08` | Base `0x92`: bit 2 (`0x04`) = out of paper, bit 3 (`0x08`) = cover open |
| `DLE EOT 9` | `10 04 09` | Battery level in bars (`0`–`4`, matching the printer's LCD) |

## Build and install

```
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"
./gradlew :app:assembleDebug :btprinter:testDebugUnitTest
adb install -r app/build/outputs/apk/debug/app-debug.apk
```
