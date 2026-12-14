# PC Pulse v2.5

Software system for remote PC monitoring and control from an Android smartphone over a local network.

## Download & Quick Start

1. Download **[PC_Pulse.exe](https://github.com/EgorDushenkov/PC-Pulse-v2.5/releases/download/v2.5.1/PC_Pulse.exe)** on your Windows PC, run it (recommended as Administrator for full hardware telemetry), and allow local network access.
2. Download **[PC_Pulse.apk](https://github.com/EgorDushenkov/PC-Pulse-v2.5/releases/download/v2.5.1/PC_Pulse.apk)** on your Android smartphone and install it.
3. Open the mobile app, tap **"+"** to add a device (automatic UDP network discovery is supported), and enter the one-time 6-digit PIN shown in the PC app window.

## Key Features

- **Real-time PC Monitoring:** CPU, GPU, RAM, network traffic, cooling fans, storage usage, and top resource-heavy processes.
- **App & Media Control:** Windows media player control, per-app volume mixer, custom launch shortcuts (apps, scripts, websites, hotkeys), process termination, and quick actions (screenshot, mic mute, sleep, shutdown).
- **Interface Builder & Home Screen Widgets:** Customizable dashboard layout and interactive Android home screen widgets.
- **Additional Tools:** Built-in touchpad & remote keyboard, two-way file manager, voice control, and gesture controls.
- **Reliability:** Multi-language architecture (Kotlin + Java 17 + Python 3 + C# telemetry library) with priority-split polling, Supervisor auto-restart, and Watchdog shutdown protection.

## Notes

1. Run the PC agent as Administrator to read all hardware sensors (CPU/GPU temperatures, fan speeds).
2. Home screen widgets can be added via standard Android widget menu (`Long press home screen → Widgets → PC Pulse`).
3. Refreshing the one-time PIN does not disconnect already paired devices — it only prevents new devices from pairing with the old code.
4. For lowest latency, keep both devices on the same local Wi-Fi network without VPN.

---

## Инструкция (RU)

1. Скачать **[PC_Pulse.exe](https://github.com/EgorDushenkov/PC-Pulse-v2.5/releases/download/v2.5.1/PC_Pulse.exe)** на ПК, запустить (желательно от имени администратора) и выдать запрашиваемые разрешения.
2. Скачать **[PC_Pulse.apk](https://github.com/EgorDushenkov/PC-Pulse-v2.5/releases/download/v2.5.1/PC_Pulse.apk)** на смартфон и установить приложение.
3. В приложении на смартфоне нажать **«+»** (доступен автоматический поиск ПК в локальной сети по UDP) и ввести одноразовый 6-значный PIN-код из окна приложения на ПК.
