# Marstek Venus-A + Aninerel Inverter Telegram Monitor Bot

A Kotlin-based Telegram bot that monitors:

- an **Aninerel / Anenji hybrid inverter** (via its EyBond Wi-Fi dongle, locally over LAN) — grid outage/restore
  detection, notifications and outage statistics stored in SQLite;
- a **Marstek Venus-A** home battery via its Local UDP Open API — shown in `/status`.

Commands: `/status`, `/stats` (outage summary / statistics), `/menu` (button bar).
Optionally publishes the inverter data to **Home Assistant** over MQTT (see [Home Assistant (MQTT)](#home-assistant-mqtt)).

---

## Prerequisites

- Docker and Docker Compose installed
- Marstek Venus-A device with **Open API (UDP)** enabled in the Marstek app
- A **static IP address** assigned to the Venus-A on your LAN
- Aninerel/Anenji inverter with the EyBond "Wi-Fi Plug Pro" dongle, with a **DHCP reservation** for the dongle
- TCP port **8899** free on the host and reachable from the dongle (allow it in the host firewall)
- A Telegram bot token (created via BotFather)
- Your Telegram chat ID

---

## Setup

### 1. Enable Open API on the Marstek device

In the Marstek app, navigate to **Settings → Open API** and enable UDP access. Note the UDP port (default: `30000`).

### 2. Inverter dongle (no app changes needed)

The dongle never accepts incoming connections. Instead the bot opens a TCP server (port `8899`) and the dongle
connects **to the bot** after a UDP pairing command. The bot does this automatically on startup and whenever the
session is lost:

1. Waits up to 5 times (~6 s each) for the dongle to connect by itself (it remembers the bot after a previous pairing).
2. If it doesn't, sends the pairing command to `<dongle-ip>:58899` — the equivalent of
   `echo -n "set>server=<server-ip>:8899;" | nc -u -w2 <dongle-ip> 58899`.
   The server IP is detected automatically (the host's LAN address used to reach the dongle).
3. Probes 5 more times. If it still fails, a ⚠️ message is sent to Telegram and the bot retries every 60 s;
   a ✅ message is sent once the connection is back.

The local session runs **in parallel** with the SmartESS cloud — the vendor app keeps working.
Only one local client can be connected at a time, so don't run other local tools (probe script, HomeGrid app)
while the bot is running.

### 3. Create a Telegram bot

1. Open Telegram and search for `@BotFather`
2. Send `/newbot` and follow the prompts
3. Copy the token (format: `123456:ABC-xxxx`)

### 4. Get your Telegram chat ID

1. Send any message to your new bot
2. Visit `https://api.telegram.org/bot<YOUR_TOKEN>/getUpdates`
3. Find `"chat":{"id": XXXXXXX}` — that number is your chat ID

### 5. Configure the bot

```bash
cp config.yml.example config.yml
```

Edit `config.yml`:

```yaml
bot:
  tg-bot-token: "123456:ABC-your-bot-token"
  tg-chat-ids:
    - 123456789

timezone: "Europe/Kyiv"          # stats day boundaries and times (default Europe/Kyiv)

inverter:
  dongle-ip: "192.168.0.100"     # static IP of the EyBond dongle
  dongle-udp-port: 58899          # optional, default 58899
  tcp-port: 8899                  # optional, default 8899
  modbus-slave: 1                 # optional, default 1
  poll-interval-seconds: 10       # optional, default 10
  grid-voltage-threshold: 170     # optional; grid present when grid voltage >= this (V)

marstek:
  device-ip: "192.168.1.100"   # Static IP of your Venus-A
  udp-port: 30000               # UDP port from the Marstek app

database:
  db-path: "data/grid_state.db" # optional

mqtt:                           # optional, see "Home Assistant (MQTT)"
  enabled: true
  host: "192.168.1.10"
  username: "inverter-bot"
  password: "change-me"
```

> `config.yml` is gitignored — never commit it.

---

## Running

### Build and start

```bash
docker-compose up --build -d
```

### View logs

```bash
docker logs -f marstek-venus-bot
```

### Stop

```bash
docker-compose down
```

---

## Bot Commands

| Command | Description |
|---------|-------------|
| `/status` | Inverter (mode, grid, output, battery, PV, temps) + Marstek (battery, power) status |
| `/stats` | Inline menu: **Summary** / **Statistic** × **Today** / **7 days** / **Month** |
| `/menu` | Opens the bottom button bar: `📊 Status`, `📈 Stats` → `📋 Summary` / `📅 Statistic` → `Today` / `7 days` / `Month` (with `⬅️ Back`) |

### Stats

- Periods: **this day** = today 00:00 → now; **last 7 days** = today + 6 previous days; **last month** = today + 29 previous days
  (all in the configured timezone, starting no earlier than the first recorded data).
- **Summary**: `There were X hours Y minutes of outages during <period>. Time without outages: X hours Y minutes.`
  (plus `❔ No data: …` if there were gaps).
- **Statistic**: an infographic (1080×1080 PNG, rendered in memory with Java2D, never written to disk) followed by text:
  - **Today**: pie (outage vs presence) + 00:00–24:00 timeline; text lists `❌ Outage: HH:mm-HH:mm (Xh Ym)`,
    `⚡ Presence: …`, `❔ No data: …` (time when the bot was down or the inverter was unreachable).
  - **7 days**: 7 timelines (newest on top); text = totals with outage/presence % + per-day timeline (newest first).
  - **Month**: pie; text = `Outages from DD-Month-YYYY to DD-Month-YYYY`, totals, per-day outage/presence durations.

Preview the infographics with synthetic data (on demand, not part of `./gradlew test`):

```bash
./gradlew previewInfographics && open build/infographics
```

---

## Notifications

Notifications are based on **inverter** data (Marstek is no longer used for outage detection).
Grid presence = inverter grid voltage ≥ `grid-voltage-threshold`; a change must be seen in 2 consecutive polls.

| Event | Trigger |
|-------|---------|
| **Power outage** | Grid transitions from present → absent (with how long electricity was available) |
| **Grid restored** | Grid transitions from absent → present (with outage duration) |
| **Battery at X%** | Inverter battery SOC crosses a 10% threshold downward during an outage |
| **Inverter not responding** | Setup sequence (probe → pairing → probe) failed |
| **Inverter connection restored** | Session is back after the alert above |
| **Bot online** | Bot started (with offline duration) |

If the grid state changed while the bot was down, the transition is reported on the first polls after startup.

---

## Home Assistant (MQTT)

The bot is the only process that can read the inverter (the EyBond dongle allows one local client), so it
republishes the data to the MQTT broker Home Assistant uses, with **MQTT Discovery**: HA creates the device and its
entities automatically. Publish only — the bot subscribes to nothing except HA's birth topic.

### Setup

1. In HA: Mosquitto broker app + MQTT integration (discovery prefix `homeassistant`, the default).
2. Create an HA user / MQTT login for the bot.
3. Add to `config.yml` (all keys except `host` are optional; defaults shown):

```yaml
mqtt:
  enabled: true                    # default false
  host: "192.168.1.10"
  port: 1883
  username: "inverter-bot"
  password: "change-me"            # never logged; config.yml is gitignored
  client-id: "marstek-tg-bot"
  base-topic: "marstek-bot"
  discovery-prefix: "homeassistant"
  device-name: "Inverter"          # entity ids: binary_sensor.inverter_grid, sensor.inverter_battery, ...
  state-interval-seconds: 30
  stats-interval-seconds: 300
```

Without the `mqtt:` section (or with `enabled: false`) the bot behaves exactly as before. If the broker is down at
startup, the bot runs normally and keeps retrying every 30 s; after the first connect it reconnects automatically,
buffering up to 100 messages (events) while disconnected.

### Topics

| Topic | Retained | QoS | Content |
|---|---|---|---|
| `<base>/availability` | yes | 1 | `online` / `offline` (last will; `offline` on clean shutdown) |
| `<base>/inverter/availability` | yes | 1 | `online` while inverter data is fresh (< 60 s), else `offline` |
| `<base>/inverter/state` | yes | 0 | live state JSON, every `state-interval-seconds` and on grid transitions |
| `<base>/inverter/event` | no | 1 | event JSON (`event_type` + fields) |
| `<base>/stats` | yes | 0 | stats + forecast JSON, every `stats-interval-seconds` and on grid transitions |
| `<prefix>/device/marstek_tg_bot_inverter/config` | yes | 1 | device discovery |

On every (re)connect and whenever HA publishes `online` to `<prefix>/status`, discovery and the current state are
republished. Timestamps are ISO-8601 with offset in the configured `timezone`; unknown values are `null`
(the entity shows *unknown*).

Example state:

```json
{"ts":"2026-12-10T19:42:10+02:00","grid":"ON","battery_soc":78,"mode":"LINE","grid_voltage":229.8,
 "grid_frequency":50.0,"load_power":412,"pv_power":0,"battery_voltage":52.4,"battery_current":-7.9,
 "battery_power":-414,"inverter_temp":34,"dc_temp":31,"outage_since":null}
```

`battery_power` = V·I (negative = discharging); `load_power` is `null` when the inverter reports 0xFFFF (usual on grid).

### Entities (device "Inverter")

| Entity | Source | Notes |
|---|---|---|
| `binary_sensor.inverter_grid` | state | device class power, ON = grid present (debounced) |
| `sensor.inverter_battery` | state | % |
| `sensor.inverter_mode` | state | enum: POWER_ON, STANDBY, LINE, BATTERY, UNKNOWN |
| `sensor.inverter_grid_voltage`, `sensor.inverter_load_power`, `sensor.inverter_pv_power`, `sensor.inverter_battery_power` | state | V / W |
| `sensor.inverter_grid_frequency`, `..._battery_voltage`, `..._battery_current`, `..._inverter_temperature`, `..._dc_temperature` | state | diagnostic |
| `sensor.inverter_outage_since` | state | timestamp of the current outage start |
| `event.inverter_event` | event | available whenever the bot is online (also while the inverter is offline) |
| `sensor.inverter_outage_today`, `sensor.inverter_outages_today` | stats | minutes / count, reset at midnight |
| `sensor.inverter_outage_7_days`, `sensor.inverter_outage_30_days` | stats | minutes, same calendar-day windows as `/stats` |
| `sensor.inverter_no_data_today` | stats | minutes, diagnostic |
| `sensor.inverter_battery_runtime`, `sensor.inverter_battery_empty_at` | stats | forecast (same as "Smart forecast"); unknown on grid |

Live-state entities expire after 120 s without updates. All entities except the event become unavailable when
either the bot or the inverter is offline.

### Event types

| `event_type` | Fields |
|---|---|
| `outage` | `ts`, `since`, `soc`, `previous_duration_s` (how long the grid had been available; may be null) |
| `restore` | `ts`, `since`, `soc`, `previous_duration_s` (outage length; may be null) |
| `battery_threshold` | `ts`, `threshold` (e.g. 30), `soc` |
| `inverter_lost` | `ts` |
| `inverter_restored` | `ts` |
| `bot_online` | `ts`, `offline_duration_s` (null on first launch) |

Events are sent at exactly the same moments as the corresponding Telegram alerts.

Check with:

```bash
mosquitto_sub -h <broker> -u <user> -P <pass> -t 'marstek-bot/#' -t 'homeassistant/device/marstek_tg_bot_inverter/config' -v
```

---

## Architecture

```
src/main/kotlin/com/mthkr/
├── Main.kt                          ← Entry point / wiring
├── config/Config.kt                 ← YAML config parsing
├── marstek/
│   ├── MarstekClient.kt             ← Marstek UDP client (JSON-RPC)
│   └── MarstekModels.kt             ← Serialization models
├── inverter/
│   ├── EybondProtocol.kt            ← EyBond framing + Modbus RTU (CRC, read registers)
│   ├── InverterConnection.kt        ← TCP server, pairing, probing, serialized requests
│   └── InverterSnapshot.kt          ← Register 201..234 decoding
├── monitor/
│   ├── InverterMonitor.kt           ← Polling loop, outage detection, alerts
│   ├── MonitorListener.kt           ← Structured monitor events (used by HA)
│   └── GridState.kt
├── ha/
│   ├── HaMqttPublisher.kt           ← HA publishing schedule, events (MonitorListener)
│   ├── MqttConnection.kt            ← Paho MQTT client: last will, reconnect, buffer
│   ├── HaDiscovery.kt               ← Device discovery JSON (pure)
│   ├── HaPayloads.kt                ← State / stats / event JSON (pure)
│   └── HaTopics.kt
├── db/
│   ├── InverterStateRepository.kt   ← inverter_grid_intervals table (outage history)
│   └── BotOnlineRepository.kt       ← last-online timestamp
├── stats/
│   ├── Timeline.kt                  ← Builds outage/presence/no-data segments
│   ├── StatsService.kt              ← /stats texts + StatsReport read model
│   └── InfographicRenderer.kt       ← Java2D pie/timeline PNGs (in memory)
├── bot/BotHandler.kt                ← /status, /stats, /menu handlers + keyboards
└── notifications/Notifier.kt        ← Telegram message sender
```

### Database

SQLite file (`data/grid_state.db` by default). Inverter history lives in `inverter_grid_intervals`
(`state` CONNECTED/DISCONNECTED, `start_ts`, `end_ts` in epoch ms, `start_soc`). Each successful poll extends the
current interval; time not covered by any interval is reported as "No data". The legacy Marstek table
`grid_state_registry` is no longer written to.

---

## Notes

- Uses `network_mode: host` in Docker so the container can reach the devices on your LAN and the dongle can connect to TCP 8899
- Inverter protocol details: `.claude/aninerel/sources-and-findings/anenji-inverter-local-protocol.md` (local docs)
- Long polling is used (no webhook required)
- Only the configured `tg-chat-ids` receive notifications; all commands are restricted to those chats
- If the inverter is unreachable, the grid state is **not** changed — the period shows as "No data" in stats
