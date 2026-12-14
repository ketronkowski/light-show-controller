# Light Show Controller

Keep your [xLights](https://xlights.org/) show layout and your live [WLED](https://kno.wled.ge/) controllers honest with each other — from a browser, with an automatic safety net.

*Formerly xLights ⇄ WLED.*

<p>
  <a href="https://github.com/ketronkowski/light-show-controller/actions/workflows/ci.yml"><img alt="CI/CD" src="https://img.shields.io/github/actions/workflow/status/ketronkowski/light-show-controller/ci.yml?branch=main&label=CI%2FCD&logo=githubactions&logoColor=white"></a>
  <img alt="Kotlin" src="https://img.shields.io/badge/Kotlin-2.4.0-7F52FF?logo=kotlin&logoColor=white">
  <img alt="Spring Boot" src="https://img.shields.io/badge/Spring%20Boot-4.1.0-6DB33F?logo=springboot&logoColor=white">
  <img alt="Java" src="https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&logoColor=white">
  <img alt="Container" src="https://img.shields.io/badge/ghcr.io-light--show--controller-2496ED?logo=docker&logoColor=white">
  <img alt="Platforms" src="https://img.shields.io/badge/platform-arm64%20%7C%20amd64-informational">
  <a href="https://github.com/ketronkowski/light-show-controller/commits/main"><img alt="Last commit" src="https://img.shields.io/github/last-commit/ketronkowski/light-show-controller"></a>
  <img alt="Status" src="https://img.shields.io/badge/status-personal%20homelab%20project-lightgrey">
  <a href="CONTRIBUTING.md"><img alt="PRs Welcome" src="https://img.shields.io/badge/PRs-welcome-brightgreen"></a>
</p>

## Why this exists

Every light-show season starts the same way: xLights knows what segments each [QuinLED](https://quinled.info/)/WLED controller *should* have (names, pixel ranges, which ones are gap/"null" placeholders), and the WLED devices out in the yard have whatever segments they were last configured with — which drifts. IP addresses change on DHCP renewal, segment ranges get hand-edited on a device and never reconciled back, and there's no single place to ask "does what's programmed into the WLED controllers actually match what xLights thinks the layout is?"

This app answers that question, and can fix the drift for you:

- **Validate** — upload your xLights show's config, and it live-checks every controller against its actual WLED device: LED count, segment ranges, and which segments should be off ("null" models).
- **Fix** — push the corrected segment layout to a device in one click (or in bulk).
  After any segment change the board's boot preset is re-saved with the new segment bounds (keeping its own look), because WLED rebuilds default segments at every power-up and only a boot preset puts custom ones back. Turn off with `xlights.boot-preset-sync=false`.
- **Never lose a config again** — every fix is preceded by an automatic backup of that device's `cfg.json` and `presets.json` (network config + presets/playlists), because segment fixes used to be applied blind with no way to recover if something went wrong. Manual backup/restore is available any time, not just around fixes.
- **Start fresh** — "Clear All Controllers" resets every reachable WLED device to its own hardware-default segments and wipes all locally stored backups and the uploaded xLights config in one confirmed action, for when a season's layout is retired and you want a clean slate. There's no backup-before-wipe here — it's deliberately final.

It originally started life as a local-only Kotlin CLI you had to run on one specific Macbook. It's now a small web app that lives in the homelab Kubernetes cluster, reachable from any browser on the network — no terminal, no "which laptop has the right JAR" required.

## How it works

```mermaid
flowchart LR
    subgraph Browser
        UI[Static UI<br/>controllers.html / app.js]
    end

    subgraph "light-show-controller (single Spring Boot pod)"
        API[REST API<br/>Upload / Validate / Fix / Backup]
        Parser[XLightsConfigParser]
        Validator[ValidationService]
        Backup[WledBackupService]
        Client[WledApiClient]
        PVC[(PVC /data<br/>xLights config + WLED backups)]
    end

    WLED1[WLED controller 1]
    WLED2[WLED controller 2]
    WLEDn[WLED controller N]

    UI <-->|same-origin JSON| API
    API --> Parser
    API --> Validator
    API --> Backup
    Parser --> PVC
    Backup --> PVC
    Validator --> Client
    Backup --> Client
    Client <-->|HTTP JSON API| WLED1
    Client <-->|HTTP JSON API| WLED2
    Client <-->|HTTP JSON API| WLEDn
```

- **One container, no separate frontend build.** Spring MVC serves the REST API and a small vanilla-JS/HTML/CSS UI from the same origin (`src/main/resources/static/`) — no React/Vite pipeline, no CORS to configure.
- **Card or list view.** Controllers render as a card grid by default, or toggle to a compact table-style list when you've got more devices than comfortably fit as cards — both share the same selection state and bulk actions, and your choice persists across reloads via `localStorage`.
- **Browser-side folder access, not a file upload form.** The UI uses the [File System Access API](https://developer.mozilla.org/en-US/docs/Web/API/File_System_Access_API) to read `xlights_networks.xml` / `xlights_rgbeffects.xml` directly out of your xLights show folder and POSTs their contents as JSON — no multipart upload, and it only ever touches the two files it needs (not every rendered sequence/media file in the show directory).
- **Virtual threads instead of a reactive stack.** The outbound calls to WLED devices used to go through WebFlux's `WebClient`, but every call was immediately `.block()`-ed anyway — so it's plain Spring MVC + `RestClient`, with `spring.threads.virtual.enabled=true` keeping the parallel per-device fetches cheap.
- **A tiny PVC is the only state.** The uploaded xLights XML and every WLED backup (`cfg.json`/`presets.json`, a few KB each) live under one mounted volume — no database.

### Key packages

| Package | Responsibility |
|---|---|
| `xlights` | Parses `xlights_networks.xml` / `xlights_rgbeffects.xml` into domain objects |
| `wled` | Talks to the WLED JSON API (`WledApiClient`) and owns config/preset backup & restore (`WledBackupService`) |
| `validation` | Compares xLights' expected layout against live WLED state and applies fixes (`ValidationService`) |
| `web` | REST controllers: upload, validate/fix, backups |
| `domain` | Plain data classes shared across the above |
| `system` | Orchestrates the destructive "Clear All Controllers" reset (`SystemResetService`) |
| `measure` | Boundary finder: lights a port in measuring colors and stores the measured plan (`MeasureService`) |

### FPP show controllers

A controller that xLights lists with vendor or model `FPP` (or any non-WLED controller that answers FPP's `/api/system/info`) is treated as a show controller, not a WLED: the app only checks whether it can reach it (Reachable, Needs credentials, Credentials rejected or Unreachable). It has no segment sync, it can't be selected for Update/Backup/Restore, and its backup reads N/A.

### REST API

| Method | Path | Purpose |
|---|---|---|
| `POST` | `/api/upload` | Store an uploaded show's `xlights_networks.xml` / `xlights_rgbeffects.xml` |
| `GET` | `/api/upload/status` | Last upload's label + timestamp (404 if none yet) |
| `POST` | `/api/validate` | Live-check every controller against its WLED device |
| `POST` | `/api/fix` | Backup + patch only the segments that are out of sync |
| `POST` | `/api/fix-all` | Backup + fully rebuild a device's segments from xLights |
| `GET` | `/api/backups` | List backups (optionally `?controller=Octa1`) |
| `POST` | `/api/backups/{controller}` | Manual backup-now |
| `POST` | `/api/backups/{controller}/restore/{timestamp}` | Restore a backup and reboot the device |
| `POST` | `/api/measure/start` | Boundary finder: take over one port (`lor: 2`, measuring brightness) |
| `POST` | `/api/measure/paint` | Set that port's pixels from port-relative color ranges (`seg.i`) |
| `POST` | `/api/measure/stop` | Unfreeze the segment, restore brightness, accept live data again |
| `POST` | `/api/measure/xlights` | Preview (`?save=false`) or apply (`?save=true`) the saved measurements to the uploaded xLights layout |
| `GET` / `PUT` / `DELETE` | `/api/measure/plan` | Read, save, or rebuild from the uploaded xLights layout the measuring plan and results |
| `POST` | `/api/system/reset` | Factory reset: every reachable WLED device to hardware-default segments + delete all backups and the uploaded config (no backup taken first) |

### Boundary finder (`/measure.html`)

Window outlines and other chained props usually have a few spare pixels per string that need a null model in xLights. Counting them by eye is tedious, so the boundary finder lights one port from your phone while you stand in the yard:

For a window frame, first pick where its string **starts** (bottom right, bottom left, top left or top right) and which way it **runs** (counter-clockwise or clockwise, seen from the front). That sets the order of the sides; each side's count is kept when you change it. Windows default to bottom right, counter-clockwise.

Each model is then measured in steps, one thing at a time (red is always spare pixels, which become null models):

1. **Start**: move the flashing marker onto the first pixel of the frame itself.
2. **Pre-null**: if this model's own string has spare pixels before the frame, count them here. They are bright red with the first one flashing; dim red is the previous model's post-null. Usually 0. On the first model of a port, everything before the frame is its pre-null.
3. **Each side, in wiring order**: the side being measured is green with the marker on its last pixel. Move it until the marker sits on that corner. Sides already measured are blue.
4. **Post-null**: the spare pixels at the end of this model's own string are bright red, with the last one flashing; dim red is the next model's pre-null. Changing it moves the next model along. On the last model of a port, everything after the frame is its post-null.
5. **Review**: the whole frame alternates green and blue with the marker at each corner. **Save & next model** stores it and moves on.

The results give each model a **pre-null** (spares before the frame) and a **post-null** (spares after it), so the gap between two windows is split correctly between them. Left and right, and top and bottom, are measured separately because they don't always match; the page flags unequal pairs, since xLights' Window Frame model has a single count for both sides. Unsaved models later on the string move along with each change, and the results copy out as a Markdown table.

The marker flashes about once a second so a single pixel is easy to spot from the street. **Light only what I'm measuring** (on by default) turns everything else off: the start step shows only the spares before the model and its first side, and the spares after it only appear from the last side on. That keeps a corner where the string starts, ends and has spare pixels dangling (bottom right, on most of these windows) readable.

Left and right, and top and bottom, are measured separately because they don't always match. The page flags unequal pairs, since xLights' Window Frame model has a single count for both sides. Unsaved models later on the string move along with each change, and the results table (copyable as Markdown) lists each model's first pixel, side counts and nulls.

While it's lit the controller ignores live DDP data (`lor: 2`), so stop FPP playback first. **Done (restore)** unfreezes the segment, restores the brightness and turns live data back on; leaving the page does the same, and a reboot always does. Nothing is written to the controller's config or presets. The port can be one WLED segment or, as Fix leaves it, one per model: the finder paints across all of them, switches the null segments on while measuring and off again afterwards.

**Send to xLights** writes the saved measurements back into the layout. It lists the changes first: for every port with a saved model, each model's start channel, each Window Frame's top/side/bottom counts and start corner and direction, and the nulls in each gap resized, added (copied from an existing null) or removed so they match the measured spare pixels (the earlier model's post-null, then the later one's pre-null). **Write into show folder** (Chrome or Edge on the Mac, with xLights closed) checks the folder still holds the file last uploaded, saves it as `xlights_rgbeffects.before-boundary-finder-<time>.xml`, writes the new one and updates the app's copy; **Download file** is the fallback. Left and right sides that differ get the longer count, since a Window Frame has one side count. After that, upload the folder on the Controllers tab, then Refresh Status and Update Selected to push the segments to WLED, and re-render the sequences for FPP.

Saved measurements live in `/data/measure/plan.json`. **Start over from xLights** throws them away and builds a fresh plan from the xLights layout last uploaded on the Controllers tab: every WLED port that carries a Window Frame model, each model at its port-relative pixel (the port comes from the controller's live WLED outputs), frames with xLights' top/side/bottom counts and start corner and direction (bottom right, counter-clockwise when xLights doesn't say). Gaps (nulls) start as the earlier model's post-null. So after moving props or editing nulls in xLights, upload the show folder again first. With no upload, the bundled 2026 guesses (`src/main/resources/measure/default-plan.json`) are used.

## Running locally

Requires JDK 21 (the Gradle toolchain will provision one if you don't have it).

```bash
./gradlew bootJar
java -jar build/libs/light-show-controller.jar
```

Open `http://localhost:8080`. By default it stores uploaded config + backups under `/data`; override that for local testing:

```bash
XLIGHTS_DATA_DIR=/tmp/light-show-data java -jar build/libs/light-show-controller.jar
```

Run the test suite with `./gradlew test`. One test class, `OctaValidationIT`, talks to real WLED hardware and a real xLights show directory (`~/xlights/Christmas 2023`) — it's gated behind `@EnabledIf` and automatically skips itself (rather than failing) whenever that directory doesn't exist, which is exactly the case in CI.

## Building the container image

```bash
docker build -t light-show-controller:local .
```

The `Dockerfile` is a multi-stage build: the compile stage always runs on the build machine's *native* platform (via `--platform=$BUILDPLATFORM`) so Gradle never runs under slow QEMU emulation, and only the final ~180MB `eclipse-temurin:21-jre-alpine` runtime stage gets cross-built for the target platform. To build (and push) both architectures the way CI does:

```bash
docker buildx build --platform linux/amd64,linux/arm64 -t ghcr.io/ketronkowski/light-show-controller:local --push .
```

## Deploying to Kubernetes

This repo builds the image; the actual Kubernetes manifests (Deployment, PVC, Service, Traefik `IngressRoute`, cert-manager `Certificate`) live in a separate GitOps repo and are synced by ArgoCD — see `.github/workflows/ci.yml`'s `deploy` job, which patches that repo's `values.yaml` with the newly-built image tag on every push to `main`.

If you're standing this up on your own cluster, here's what it expects:

- **A `linux/arm64` (or `amd64`) node** — the published image is multi-arch, built and tested on a Raspberry Pi k3s cluster.
- **An RWO-capable `StorageClass`** for a small `PersistentVolumeClaim` (2Gi is comfortably more than enough — the uploaded xLights XML is a few hundred KB and each WLED backup is single-digit KB, so even years of per-fix backups across a handful of devices won't come close to filling it). The reference deployment uses [Longhorn](https://longhorn.io/).
- **A Traefik ingress controller** if you reuse the `IngressRoute` CRD as-is (swap in a standard `Ingress` otherwise) and **cert-manager** with a `ClusterIssuer` if you want the `Certificate` resource to provision TLS automatically.
- **Modest resources**: the reference deployment requests `100m` CPU / `256Mi` memory with a `512Mi` memory limit — this is a low-traffic, seasonal internal tool, not something that needs headroom for concurrent load.
- **Network reachability from the pod to your WLED devices'** LAN — the pod calls out to each device's `/json/*` HTTP API directly by IP/hostname (no `hostNetwork`, no mDNS discovery in-cluster), so make sure routing allows that.
- **`XLIGHTS_DATA_DIR`** environment variable pointing at the PVC's mount path (defaults to `/data`).
- **`FPP_USERNAME`** / **`FPP_PASSWORD`** (optional): HTTP basic credentials for a Falcon Player show controller whose UI password is enabled. `FPP_USERNAME` defaults to `admin`. Without them a password-protected FPP shows as "Needs credentials".

## CI/CD

Every push to `main` runs: **test** → **build & push** a multi-arch image to `ghcr.io/ketronkowski/light-show-controller` → **patch** the GitOps deploy repo's image tag, which ArgoCD then syncs automatically.

Every pull request also gets its own **live preview environment** — a build tagged `pr-<number>` is deployed to an isolated namespace on the homelab cluster and reachable at `https://light-show.lab.ri.tronkowski.net/pr-<number>/`, completely separate from production. The link is posted as a comment on the PR, updates automatically on every push, and is torn down automatically (namespace, deploy-repo files, everything) as soon as the PR is closed — merged or not.

`main` is a protected branch — every change, including the maintainer's own, goes through a pull request with passing CI before it merges.

## Releases

Versioned releases are cut automatically by [release-please](https://github.com/googleapis/release-please) from [Conventional Commit](CONTRIBUTING.md#commit--pr-title-convention) PR titles — see the [Releases page](https://github.com/ketronkowski/light-show-controller/releases) and [CHANGELOG.md](CHANGELOG.md) for what shipped in each version.

Each release publishes:
- A semver-tagged multi-arch image — `ghcr.io/ketronkowski/light-show-controller:X.Y.Z` (and a floating `:X` major tag) — alongside the always-current `:latest`/`:<commit-sha>` tags described above.
- A standalone `light-show-controller.jar` attached to the GitHub Release, with a `.sha256` checksum.

To run a specific released version without Docker:

```bash
curl -LO https://github.com/ketronkowski/light-show-controller/releases/download/vX.Y.Z/light-show-controller.jar
java -jar light-show-controller.jar
```

Note: the homelab deployment tracks the latest commit on `main` (`:<sha>`) via continuous GitOps deployment, not tagged releases — see [CI/CD](#cicd) above. Releases are for versioned artifacts/changelog, not what's actually running in the cluster.

## Contributing

Bug reports, feature ideas, and pull requests are welcome — see [CONTRIBUTING.md](CONTRIBUTING.md) for how to file an issue or send a PR.

## Daily pre-show check

A read-only go / no-go check of every board, FPP, show power (through Home Assistant)
and the public pages, run on a schedule before the show with a push and an emailed
report. See [docs/preshow.md](docs/preshow.md).
