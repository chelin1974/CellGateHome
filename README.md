# CellGateHome

Puts a CellGate **Watchman** gate — and its camera — into Apple Home, and serves a small web
dashboard. Open the gate with Siri or from the Home app, see whether it's open or closed, view
the latest camera picture, and read the recent activity.

```
CellGate cloud  ←  this bridge  →  Apple Home / Siri
                        └───────→  Gate Board (browser)  →  Prometheus → Grafana
```

The bridge signs in to your CellGate account the same way the web portal
([user.zapopen.com](https://user.zapopen.com)) does, reads your gate's state, and triggers it on
command. It speaks the HomeKit Accessory Protocol directly via
[HAP-Java](https://github.com/hap-java/HAP-Java), like its sibling projects
[SpanHome](https://github.com/chelin1974/SpanHome) and
[DaikinHome](https://github.com/chelin1974/DaikinHome).

> **CellGate doesn't publish this interface.** It was worked out from the portal's own requests,
> so CellGate could change it and break the bridge. The bridge only ever touches your own
> account's devices. See [How it talks to CellGate](#how-it-talks-to-cellgate).

<p align="center">
  <img src="docs/images/gate-board.png" width="520" alt="Gate Board: the gate with its open/closed state and an Open button, the latest camera picture, and a table of recent activity">
</p>
<sub>Screenshot uses sample data.</sub>

## What shows up in Home

| In Home | What it is |
| --- | --- |
| A **gate** accessory (a garage-door tile, the closest HomeKit type) | Open / Closed from the unit's gate-status sensor; tap to open. Works with Siri and automations. |
| A **doorbell** per gate | Rings when someone is at the gate, so Home pushes a "Front gate" notification to every phone. On by default; see [The doorbell](#the-doorbell). |

The gate only **opens** on command — CellGate decides when it closes (its own hold timer, or a
close from the keypad or app), so a "close" from Home is ignored and the tile snaps back. A
**camera** tile is planned (stage 2); for now the camera lives on the dashboard.

### The doorbell

CellGate has no real doorbell button in its data, but every time someone uses the gate the unit
takes a camera snapshot and writes it to the activity log (`Internal Camera Response Picture`). The
bridge watches that log and, on each new snapshot, rings a HomeKit **Doorbell** — which is what
makes Apple Home send the notification. It fires once per visit, and **not** when you open the gate
remotely from the app (that leaves no snapshot), so it means "someone is physically at the gate."

- Turn it off with `"doorbell": false`.
- Change what rings it with `doorbellRingEvents` — a list of case-insensitive substrings matched
  against each log entry's description (default `["Response Picture"]`). If your gate logs a
  distinct call-button entry, add its text here; the bridge logs each entry it rings on at `debug`.
- A restart never replays history: the first poll only records what's already there as a baseline.

## Requirements

- **Java 27**: `brew install openjdk@27` on a Mac, `sudo apt install openjdk-27-jre-headless`
  on Debian or Ubuntu. Maven to build. The build targets 27, so an older JDK will not compile
  it; note that 27 is a six-month release rather than an LTS, superseded by 28 in March 2027.
- **A CellGate Watchman** (checked against the Watchman EVO / WTM-S2 single-family unit) and the
  email and password you use with the CellGate app or user.zapopen.com.
- **A machine that stays on**, on the same network as your Home hub (Apple TV or HomePod).
  HomeKit finds the bridge over Bonjour.

## Getting started

**1. Build.**

```bash
mvn package
```

That produces two jars:

| Jar | What it is |
| --- | --- |
| `cli/target/cellgate-home.jar` (~9 MB) | the plain runnable jar: HomeKit, the gate dashboard on its own small HTTP server, no Spring. This is what launchd and systemd run. |
| `web/target/cellgate-home-web.jar` (~29 MB) | the same bridge inside Spring Boot: the dashboard served by Tomcat, a REST API, and actuator health with liveness and readiness groups. This is what the container runs. |

Both read the same `cellgate.config.json` and write the same files, so you can swap between
them - but run only one at a time, since they would both advertise the same HomeKit bridge and
both write the same pairing state.

**2. Configure.** Copy the example and fill in your CellGate login:

```bash
cp cellgate.config.example.json cellgate.config.json
chmod 600 cellgate.config.json
$EDITOR cellgate.config.json
```

**3. Check it can see your gate.**

```bash
java -jar cli/target/cellgate-home.jar --config cellgate.config.json --list
```

```
Front gate (WTM-S2) WTM-EVO, serial 0C:11:...
  port 01  Gate Status            status sensor — Closed
  port 01  Watchman Gate          GATE (openable) — Gate Closed
  port 11  Internal Camera        camera (take picture)
```

**4. Start it and pair.**

```bash
java -jar cli/target/cellgate-home.jar --config cellgate.config.json
```

It runs in that terminal until you press **Ctrl+C**, and prints the dashboard address and a
HomeKit setup code. In the Home app: **+ → Add Accessory → More options… → CellGate**, enter the
code, and accept the "uncertified accessory" warning.

Once it works, stop it and set it up as a service, below, so it keeps running without a terminal.

## Running it as a service

The steps mirror [SpanHome's](https://github.com/chelin1974/SpanHome#running-it-as-a-service).

### macOS (launchd)

```bash
JAVA="$(which java)"
DIR="$(pwd)"
cat > ~/Library/LaunchAgents/io.github.chelin1974.cellgatehome.plist <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key><string>io.github.chelin1974.cellgatehome</string>
  <key>ProgramArguments</key>
  <array>
    <string>$JAVA</string><string>-jar</string><string>$DIR/cli/target/cellgate-home.jar</string>
    <string>--config</string><string>$DIR/cellgate.config.json</string>
  </array>
  <key>WorkingDirectory</key><string>$DIR</string>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><true/>
  <key>StandardOutPath</key><string>$HOME/Library/Logs/cellgate-home.log</string>
  <key>StandardErrorPath</key><string>$HOME/Library/Logs/cellgate-home.log</string>
</dict>
</plist>
EOF
launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/io.github.chelin1974.cellgatehome.plist
tail -f ~/Library/Logs/cellgate-home.log   # setup code and dashboard address
```

| To | Run |
| --- | --- |
| Restart (after a config change or `mvn package`) | `launchctl kickstart -k gui/$(id -u)/io.github.chelin1974.cellgatehome` |
| Stop and remove | `launchctl bootout gui/$(id -u)/io.github.chelin1974.cellgatehome` |
| Read the log | `tail -50 ~/Library/Logs/cellgate-home.log` |

### Linux (systemd)

`cellgate-home.service` in this repo is the unit file; it runs as a dedicated `cellgate` user
from `/opt/cellgate-home`.

```bash
sudo apt install openjdk-27-jre-headless
sudo useradd --system --home-dir /opt/cellgate-home --shell /usr/sbin/nologin cellgate
sudo mkdir -p /opt/cellgate-home
sudo cp cli/target/cellgate-home.jar cellgate.config.json /opt/cellgate-home/
sudo cp cellgate-home.state.json /opt/cellgate-home/ 2>/dev/null || true   # if already paired
sudo chown -R cellgate: /opt/cellgate-home && sudo chmod 700 /opt/cellgate-home
sudo cp cellgate-home.service /etc/systemd/system/
sudo systemctl daemon-reload && sudo systemctl enable --now cellgate-home
journalctl -u cellgate-home -f
```

Open HomeKit's port, Bonjour, and the dashboard on the firewall if the machine runs one:

```bash
sudo ufw allow 51829/tcp   # HomeKit (the "port" setting)
sudo ufw allow 5353/udp    # Bonjour
sudo ufw allow 8090/tcp    # Gate Board (the "dashboardPort" setting)
```

## Docker and Kubernetes

A `Dockerfile` builds the bridge, `compose.yaml` runs it under plain Docker, and
`deploy/k8s/` holds Kubernetes manifests. Images are published to
`ghcr.io/chelin1974/cellgate-home` by `.github/workflows/image.yml` for amd64 and arm64.

```bash
mkdir -p data
# -n never overwrites an existing config. The config lives in ./data alongside everything the
# bridge writes, which is the one directory compose mounts.
cp -n cellgate.config.k8s.example.json data/cellgate.config.json
docker compose up -d
kubectl apply -k deploy/k8s                 # then create the Secret - see deploy/k8s/README.md
```

### The pairing state is shared with the host

`compose.yaml` bind-mounts `./data` at `/data`, and the config's `storagePath` should read
`/data/cellgate-home.state.json`, so the pairing state is an ordinary file you can see, back
up and reuse. It used to be a named Docker volume, which meant a bridge you had already added
to the Home app from the command line looked brand new to the container, and you were asked to
pair it a second time.

**If you paired outside Docker and want the container to keep that pairing**, move the state
file in before the first `docker compose up`:

```bash
mkdir -p data
mv cellgate-home.state.json data/
```

**If you already had the container paired on the old named volume**, copy it out rather than
starting over:

```bash
docker compose down
mkdir -p data
docker run --rm -v cellgate-home_cellgate-state:/from -v "$PWD/data":/to \
  alpine cp /from/cellgate-home.state.json /to/
docker compose up -d
docker volume rm cellgate-home_cellgate-state   # once you have checked it still pairs
```

Only ever run **one** of them at a time. Two bridges sharing this file both advertise the same
HomeKit identity and both write the same state, which shows up as accessories flapping to "No
Response".

On a Linux host the container runs as UID 10001 and the bind-mounted directory has to be
writable by it, or the bridge reports `Permission denied` on that path:

```bash
mkdir -p data && sudo chown 10001:10001 data
```

Docker Desktop on a Mac maps ownership for you, so this is not needed there.

**One thing decides the shape of all of it: HomeKit needs mDNS multicast on your LAN, and
a container on a bridge or overlay network cannot do multicast.** Discovery and resolution
are multicast to `224.0.0.251:5353` on the local link; without it the Home app never finds
the bridge, and a bridge that was already paired stops resolving and shows every accessory
as "No Response".

The bridge checks every minute that it still answers Bonjour queries for itself. If it stops,
it first advertises again on the machine's current address; if that keeps failing it exits
with status 70, so Docker, systemd or Kubernetes starts it afresh. Look for `HomeKit
advertisement is dead` in the log.

So both run on the host's network — `network_mode: host` under Docker, `hostNetwork: true`
in Kubernetes. That in turn means:

- The container's ports are the host's ports: `8090` for the dashboard, `51829` for HomeKit.
  (The Daikin bridge uses `8080` and `51826`, so the two can share a node.)
- In Kubernetes the pod must be pinned to a node that is physically on the same LAN as your
  Apple TV or HomePod, which is what the `homekit=true` `nodeSelector` is for. mDNS does not
  cross subnets, so **a cloud cluster cannot host this at all** — it needs a node at home.
- Docker Desktop on macOS and Windows does not give a container the real LAN, so host
  networking does not help there. Run it on a Linux box on your network.

Three more things that are easy to get wrong:

- **The pairing state must be on a volume**, and `storagePath` in the config must point at
  it. `cellgate-home.state.json` holds the bridge's HomeKit identity and every paired
  controller's key; lose it and you re-pair everything.
- **One replica, `strategy: Recreate`.** Two of these would fight over the HomeKit port,
  poll the same CellGate account, and ring the doorbell twice for one visitor.
- **The config file holds your CellGate password**, so it is mounted in from a Secret rather
  than baked into the image. Never commit a filled-in copy.

One failure gets special handling. JmDNS — the mDNS responder HomeKit depends on — can die
under a running bridge, and when it does it never comes back: the bridge keeps serving the
dashboard while being invisible to Apple Home. The bridge now watches for that, through the
library's own `cannotRecoverFromIOError` callback and a periodic check that multicast still
works, and turns `GET /healthz` into a 503 with the reason. The process then exits 70 so
whatever supervises it restarts a bridge that cannot repair itself. The dashboard keeps
serving throughout, so the reason stays readable.

`deploy/k8s/README.md` has the full walkthrough, including what a CellGate outage looks like
from Kubernetes.

## Gate Board dashboard

The bridge serves a dashboard on your home network: the gate's state with an **Open** button, the
latest camera picture with a **Take picture** button, and the recent activity log.

Open `http://<this-machine>.local:8090` from any phone or computer on your Wi-Fi; the exact
address is in the startup log. In Safari on iPhone, **Share → Add to Home Screen** makes it open
like an app.

- **Opening the gate** and **taking a picture** need the household passcode you set as
  `dashboardPasscode`. Each device asks once and remembers it. Without a passcode the dashboard is
  view-only. Five wrong passcodes lock a device out for five minutes.
- **Home network only.** The dashboard answers private, link-local and loopback addresses and
  refuses everything else. It has no HTTPS; use it on networks you trust.
- `"dashboardPort": 0` turns it off.
- **`GET /snapshot.jpg`** returns the latest stored still as a plain JPEG (no passcode, LAN-only
  like the other image routes). Add `?port=<id>` to pick a specific camera. See below.

## A camera tile in Apple Home (optional, via Homebridge)

HAP-Java has no camera support and the Watchman only takes on-demand stills, so this bridge can't
publish a HomeKit camera itself. But `GET /snapshot.jpg` exposes the latest still as a plain image,
and [Homebridge](https://homebridge.io) with
[homebridge-camera-ffmpeg](https://github.com/Sunoo/homebridge-camera-ffmpeg) can present a
still-image source as a HomeKit camera. Point it at the dashboard:

```json
{
  "platform": "Camera-ffmpeg",
  "cameras": [
    {
      "name": "Front Gate",
      "videoConfig": {
        "source": "-loop 1 -i http://<this-machine>.local:8090/snapshot.jpg",
        "stillImageSource": "-i http://<this-machine>.local:8090/snapshot.jpg",
        "maxFPS": 2,
        "maxWidth": 1280
      }
    }
  ]
}
```

It shows the **most recent** picture (refreshed when a picture is taken), not smooth live video —
an on-demand still with a few seconds of latency. Tap **Take picture** on the dashboard, or trigger
the camera from an automation, to refresh it.

## History with Prometheus (OpenTelemetry)

Set `prometheusUrl` to a Prometheus 3 started with `--web.enable-otlp-receiver`, and the bridge
sends the gate state every 60 seconds as OpenTelemetry metrics.

This repository ships its own stack rather than borrowing another bridge's: `prometheus.yml`,
and Grafana provisioning plus a dashboard under `grafana/`. Nothing is shared with the
DaikinHome or SpanHome bridges, so this one runs with or without them, and its Grafana shows
only this gate.

```bash
docker compose --profile metrics up -d    # bridge + its own Prometheus and Grafana
```

Then set `"prometheusUrl": "http://localhost:9092"` below and open Grafana on
<http://localhost:3002>. This bridge's ports are its own, so its stack runs alongside either
of the others; SpanHome and DaikinHome serve theirs on the same pair, so run only one of those
two:

| Bridge | Prometheus | Grafana |
| --- | --- | --- |
| SpanHome | 9090 | 3000 |
| DaikinHome | 9090 | 3000 |
| CellGateHome | 9092 | 3002 |

```json
"prometheusUrl": "http://localhost:9092"
```

| In Prometheus | What it is | Labels |
| --- | --- | --- |
| `cellgate_gate_open` | 1 while the gate is open, 0 while closed | `gate`, `location` |

```promql
max_over_time(cellgate_gate_open[24h])                       # was the gate open at all today
sum_over_time(cellgate_gate_open[7d]) * 60 / 3600            # roughly how many hours open this week
```

## Configuration

`cellgate.config.json`, next to the jar or passed with `--config`. Restart the bridge after
changing it.

| Setting | Default | Notes |
| --- | --- | --- |
| `email`, `password` | — | Required. Your CellGate app / user.zapopen.com login. |
| `bridgeName` | `CellGate` | Shown while pairing. |
| `port` | `51829` | HomeKit port. Different from SpanHome's and DaikinHome's, so all three can run on one machine. |
| `dashboardPort` | `8090` | Gate Board port. `0` turns it off. |
| `dashboardPasscode` | none | Household passcode for opening the gate and taking pictures from the dashboard. |
| `assumeOpenSeconds` | `60` | How long a gate keeps reporting open after it is triggered - by this bridge, a keypad code, the app or a remote - when nothing measures its position. Hold-open schedules are followed until released. `0` turns all of it off. A measured state always wins. |
| `watchAfterOpenSeconds` | `120` | After an open, read the portal every 5s for this long rather than waiting for the next poll. `0` turns it off; capped at 600. |
| `doorbell` | `true` | Publish a HomeKit doorbell that rings on gate activity. See [The doorbell](#the-doorbell). |
| `doorbellRingEvents` | `["Response Picture"]` | Case-insensitive substrings of a log entry's description that ring the doorbell. |
| `prometheusUrl` | none | Prometheus 3 base URL. Turns on metrics export. |
| `otlpEndpoint` | `<prometheusUrl>/api/v1/otlp/v1/metrics` | Where OTLP metrics go, if not straight to Prometheus. |
| `metricsIntervalSeconds` | `60` | Seconds between metric pushes. |
| `pollIntervalSeconds` | `20` | How often the gate state is re-read from CellGate. |
| `bindAddress` | chosen automatically | LAN IP to advertise on. Set it if the Home app can't find the bridge. |
| `storagePath` | next to the config | HomeKit pairing state. Back it up. |

## Files to keep

| File | Holds | If lost |
| --- | --- | --- |
| `cellgate-home.state.json` | HomeKit pairing and the setup code | The accessory goes "No Response"; remove and re-add the bridge. |
| `cellgate-home.accessories.json` | A stable HomeKit ID per gate | The gate's room and automations are reset. |
| `cellgate-home.layout.json` | HomeKit's configuration number | Nothing: rebuilt on the next start. |

All of these, and your config, are in `.gitignore`. The config holds your CellGate password, so
keep it owner-only.

## How it talks to CellGate

There is no published CellGate API. The bridge reproduces what the TrueCloud Connect portal does:

- It signs in with your email and password (`AccountKit/userlogin`), keeps the session token and
  key the portal returns, and signs in again when the session expires.
- Request bodies and query strings are encrypted with an RSA public key that ships in the
  portal's own JavaScript (see `cellgate/CellGateCrypto`). Replies are plain JSON.
- It reads your units (`Dashboard/getModules`), opens the gate
  (`EVOhttp/EVOWTMMomentaryActuationRequest`), takes a picture (`EVOhttp/EVOWTMtakePicture`), and
  reads the activity log and camera images.
- Every call is described in [`openapi.yaml`](openapi.yaml), with how sure each part is, and
  the client is generated from it at build time.

Because none of this is documented, CellGate may change it at any time. The bridge only acts on
your own account's devices, with your own credentials.

## Known gaps

- **Camera is on the dashboard, not yet in Home.** HAP-Java has no camera support, and the
  Watchman only takes stills; a HomeKit camera tile (snapshot-based, with ffmpeg) is stage 2. The
  doorbell is the stand-in: Home notifies you when someone's at the gate even though the picture
  itself still lives on the dashboard.
- **The doorbell infers "someone's here" from the camera snapshot** the gate logs on each use,
  because CellGate exposes no real call-button event. If your gate does log one, name it in
  `doorbellRingEvents`.
- **Open only.** The gate's own timer or the keypad/app closes it.
- **A real Open/Closed state needs a contact wired to the gate-status input.** CellGate
  provisions that input on every Watchman whether or not anything is connected to it, so it
  appears in `--list` with a name and sensible labels but reports no state - the portal sends
  no `LastStateTypeID` for it. Nothing else on the unit substitutes: the gate port is an
  *output* driven by a momentary relay pulse, so its "Gate Closed" text is the relay's state
  and not the gate's, and the activity log records commands rather than positions.

  Opening a gate also starts a short burst of polling - every 5s for `watchAfterOpenSeconds`
  - because the moments around an opening are the only time a working sensor would have
  anything to report, and an ordinary poll of 20s or more is likely to miss it. If a reading
  ever does arrive, the log says so once, by name, and that gate's state is measured from
  then on.

  Without a contact, the bridge reports what it does know - that something just opened the
  gate - and goes back to Unknown afterwards. It learns that from its own triggers and from
  the activity log, so openings from a keypad code, the CellGate app or a remote count too:

  | Log entry on the gate port | Assumed open |
  | --- | --- |
  | `Trigger Gate` (every accepted code is followed by one) | for `assumeOpenSeconds` from when it was logged |
  | `Gate Opened (hold for N hours)` (a hold-open schedule) | until N hours later, or until `Gate Closed` |
  | `Gate Closed` | ends the assumption |

  Times are taken from the log, so a hold that started before a restart comes back as open.
  The dashboard labels all of this **Assumed open** rather than Open, so an assumption is never
  shown as a measurement. Apple Home has no "unknown", so its tile reads Closed once the
  window lapses.
- **Checked against the Watchman EVO.** Other CellGate hardware may use different endpoints.

## Development

```bash
mvn test
```

The CellGate client is generated from [`openapi.yaml`](openapi.yaml) into
`core/target/generated-sources` on every build, so change the API there, not in Java. Two
generators run, because neither does both halves: Spring's makes the models as Java records
(`useRecords`), and the native Java client generator makes the API classes over Java's own
`HttpClient`. Both use Jackson 3, like the rest of the build. What a generator cannot do -
encrypting each call's plaintext, the session headers, signing in again - is
`cellgate/CellGateClient`, on top.

| Path | What it does |
| --- | --- |
| `cellgate/CellGateCrypto` | The portal's request encryption (RSA, chunked). **Pure.** |
| `cellgate/Watchman` | Model of a unit and its ports, parsed from `getModules`. **Pure.** |
| `openapi.yaml` | The portal API: every call, its plaintext, and how sure each part is. The client is generated from it |
| `cellgate/portal` (generated) | API classes and model records, built from `openapi.yaml` |
| `cellgate/CellGateClient` | The generated client plus encryption, session headers and signing in again |
| `homekit/GateAccessory` | A gate as a HomeKit garage-door accessory |
| `homekit/GateDoorbell` | A gate's HomeKit doorbell (programmable-switch); `ring()` fires the Home notification |
| `homekit/DoorbellWatcher` | Turns new activity-log entries into doorbell rings (priming, matching, de-dup). **Pure.** |
| `homekit/GateActivityWatcher` | Turns gate-port activity-log entries (triggers, holds, releases) into assumed-open windows |
| `web/DashboardServer` | The Gate Board page, its API, passcode and home-network checks |
| `web/DashboardModel` | What the dashboard shows and does |
| `metrics/CellGateMetrics` | Gate state to an OTLP metrics request (pure) |
| `CellGateHomeBridge` | Sign-in, discovery, polling, wiring gates to accessories |

## License

MIT
