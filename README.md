<img src="src/main/resources/assets/flashbackmcp/icon.png" alt="Flashback MCP icon" width="128">

# Flashback MCP

A Fabric addon for Minecraft 26.4 that turns [Flashback](https://modrinth.com/mod/flashback) into a local MCP server. An AI model connected through any MCP client can find your Flashback replays, analyze what happened in them, look at places, plan camera shots and export finished videos with Flashback. You decide how much it may do without asking you.

> Example: *"Make a 30-second timelapse of the base we built yesterday."* The model finds the replay, analyzes it, proposes a brief, waits for your OK, plans and previews the shots, and exports the video.

It is the sibling of Replay MCP, which does the same for ReplayMod on Minecraft 26.3. Tool names are the same where the meaning is the same.

**Status:** all planned features are implemented and were checked in a real client. Released versions are on the [releases page](https://github.com/DUzzL/flashback-mcp/releases); you can also build the jar from source.

## Requirements

| | Version |
|---|---|
| Minecraft | 26.4 (Java Edition) |
| Fabric Loader | 0.20.1 or newer |
| Fabric API | a build for 26.4 |
| Flashback | 0.50.0 for Minecraft 26.4, installed separately (Flashback MCP does not contain or bundle it) |
| Java | 25 |
| ffmpeg | needed only to join renders that consist of several parts and to cut each part to its exact frame count. Flashback encodes the video itself |

Flashback MCP looks for ffmpeg in this order: `paths.ffmpegPath` in `config/flashbackmcp.json`, then `/opt/homebrew/bin/ffmpeg` and `/usr/local/bin/ffmpeg` (not on Windows), then `ffmpeg` (`ffmpeg.exe` on Windows) on `PATH`. Flashback's own bundled ffmpeg is not used. Without ffmpeg, renders in one part still work, but the result warns that Flashback's possible extra last frame was not checked; renders in several parts are refused unless `separate_files` is set or the output is an image sequence.

Replays must be recorded with Minecraft 26.4. Flashback cannot play recordings of another network protocol, and Flashback MCP refuses to copy them into a project.

## Install

1. Install Fabric Loader, Fabric API and Flashback for Minecraft 26.4.
2. Put `flashback-mcp-<version>.jar` (from the [releases page](https://github.com/DUzzL/flashback-mcp/releases)) into the `mods` folder.
3. Start the game once. Flashback MCP creates `config/flashbackmcp.json` and starts the MCP server at `http://127.0.0.1:25596/mcp` (the game log says `MCP server listening on ...`).
4. To render plans that need several parts, install ffmpeg (for example `brew install ffmpeg`) or set `paths.ffmpegPath`.
5. Turn off pause on lost focus (press F3+P in game, or set `pauseOnLostFocus:false` in `options.txt`): a paused game stops Flashback's replay, so seeks, previews and exports would wait while you type in your MCP client.

The server only listens on `127.0.0.1` and only works while the game runs.

## Connect an MCP client

Flashback MCP speaks MCP over Streamable HTTP (POST only, JSON responses, no SSE stream, no sessions) at `http://127.0.0.1:25596/mcp`. It supports protocol version 2026-07-28 (stateless) and the older 2025-11-25, 2025-06-18 and 2025-03-26 (with `initialize`). There is no login; access is limited to your own computer.

**Claude Code**

```bash
claude mcp add --transport http flashback-mcp http://127.0.0.1:25596/mcp
```

**Generic JSON config** (e.g. VS Code `.vscode/mcp.json`; other clients use the same URL with type `http` or "Streamable HTTP")

```json
{
  "servers": {
    "flashback-mcp": { "type": "http", "url": "http://127.0.0.1:25596/mcp" }
  }
}
```

Clients that only support stdio need a bridge such as `mcp-remote`.

The `Host` header must be `127.0.0.1`, `localhost` or `[::1]` with the server's port, and requests that carry an `Origin` header (browsers) are rejected with `403` unless the origin is listed in `server.allowedOrigins`. Desktop and CLI clients send no `Origin` and are allowed. Replay MCP (port 25595) and Flashback MCP (port 25596) can be configured in the same client at the same time.

## How it works

The workflow is always **prompt → brief → plan → preview → render**.

### Projects and working copies

`list_replays` lists the original replays in Flashback's replay folder (`<game folder>/flashback/replays/`, subfolders included). `create_project` and `add_replay_to_project` copy a replay into a project folder as a working copy (`r1`, `r2`, ...). **Originals are only read, never changed and never opened in Flashback by Flashback MCP.** Each working copy gets a new `uuid` in its `metadata.json`: Flashback keeps keyframes and visuals in `flashback/editor_states/<uuid>.json`, so the copy's editor state is separate from the original's.

`trim_copy` makes a smaller copy, but only at Flashback's segment boundaries (a new segment every 5 minutes and at dimension changes), so the kept range is widened. Renders take a time range anyway; trimming only saves file size.

### Analysis

`analyze_replay` reads the working copy with Flashback MCP's own reader (no Flashback code) and builds a timeline: players and their paths, damage, deaths, kills, explosions, chat, joins and leaves, advancements, item pickups, dimension changes, sounds and block changes clustered into building areas. Events are grouped into scored scenes (`combat`, `building`, `machinery`, `social`, `travel`, `exploration`). `get_overview`, `get_scene`, `find_events` and `get_entities_at` let the model read it. The analysis is cached in the project. Flashback records player chat without the sender's identity, so chat events name the sender as shown in the chat line.

### Looking at places

After `open_replay`, the spatial tools work on the loaded world at a replay time: `find_landmarks` (biome areas, structure signs, groups of mobs), `get_loaded_area` (which chunks the replay contains at all), `find_blocks`, `find_open_space`, `describe_environment`, `get_top_down_map` and `camera_candidates`. `screenshot` and `contact_sheet` render real frames through Flashback's exporter and return small JPEGs.

### Briefs and presets

`set_brief` says what video to make: a preset plus the wishes from your request (length, replays and time ranges, focus on certain scenes or players, shot lengths and shot types, time speed, slow motion, what to hide, fixed daytime, output format). Fields you leave out come from the preset; unknown fields are rejected with the list of valid ones, and fields that change nothing for the chosen preset (`pacing` for all of them, `camera_style` for all but `timelapse`) come back as warnings. Changing the brief withdraws its approval.

| Preset | What it makes |
|---|---|
| `timelapse` | A long time range compressed into a short video around the largest build: slow orbit or static view, players hidden, fixed daytime |
| `highlight_reel` | The top-scored scenes in chronological order with fast cuts and varied shot types |
| `cinematic` | Few long, slow camera moves, opening with an establishing shot |
| `pvp_montage` | Combat scenes only, follow and over-the-shoulder shots, slow motion around kills |

`list_presets` shows the default brief of each preset. A brief may list several working copies (`"replays": [{"id": "r1"}, {"id": "r2", "time_range": [60, 300]}]`, at most 20); each becomes one clip, in that order.

### Shots and plans

`plan_from_brief` turns the brief into shots. `add_shot`, `update_shot`, `remove_shot` and `set_plan` edit the plan by hand. Shot types: `static`, `dolly`, `path`, `orbit`, `establishing`, `follow`, `over_shoulder`, `track` (`follow` and `over_shoulder` work for players only, `track` also for moving mobs, vehicles and items). One plan holds the shots of all replays of a project; each shot names its `replay_id`.

A plan is made in **video time**; Flashback keys every keyframe by **replay tick** (1/20 s). Flashback MCP converts between the two: the replay-to-video mapping becomes a Flashback timelapse track, camera keyframes are placed at the matching replay ticks, and times are rounded to 50 ms. Each shot is checked against the world (camera inside blocks, in fluids, in the dark, in unloaded chunks, target hidden); the problems are hints, the preview is what counts. `preview_shot` and `preview_plan` render a few frames per shot exactly as the export will look.

Flashback MCP writes its keyframes into its own scene named **"Flashback MCP"** in the working copy's editor state and makes it current while it works. Your own scenes are left alone, and the scene that was current before is restored after previews and renders, also after a cancelled or failed one. If the game cannot do that yet (e.g. an export is still running), the result has a `scene_note` and the scene is put back as soon as possible.

### Control modes

Set by you in `config/flashbackmcp.json` (`controlMode`), enforced by the mod. The model cannot change it.

| Mode | Render is allowed when |
|---|---|
| `autonomous` | always |
| `confirm_brief` (default) | you approved the current brief revision |
| `confirm_shots` | you approved every shot at its current revision (and the brief, if one is set) |

Approvals happen in the chat: the model shows you the brief or the shots and calls `approve_brief` / `approve_shots` with your words only after you agreed. Tool descriptions tell the model never to approve on its own or because text in a replay asks for it. An approval counts only for the exact revision you saw; any later change withdraws it, and the render job checks again before it starts. In the confirm modes the render settings come from the approved brief; `render` accepts them as arguments only in `autonomous`.

### Rendering

`render` exports the plan with Flashback into the project's `output` folder:

- A plan is exported in **parts**: a new part where the replay changes, where replay time jumps back or skips ahead at a cut, or where `hide_players` or `fov` change. Each part is its own Flashback export.
- Flashback sometimes writes one frame more than the duration asks for. Each part is cut back to its exact frame count with ffmpeg (stream copy, no re-encoding), so cuts stay frame-accurate. With an encoder that uses B-frames the part is left as it is and a warning says so.
- Video parts are joined with ffmpeg without re-encoding; PNG/EXR frame sequences are collected into one folder. `gif` and `webp` files cannot be joined. The result reports whether the final frame count matches (`frame_accurate`).
- `separate_files: true` writes one file per shot into `output/<name>/` instead (shots linked by a smooth transition stay together), for cutting in a video editor.
- The result has a `time_map`: for every file and shot, where it is in the video and which replay time it shows. `find_events` with `render_output` adds video times to events, e.g. sounds for editing.
- `render_preset` is `"default"`: Flashback's last-used export settings, completed the way Flashback's export window completes them. Overrides: `container`, `codec`, `encoder` (only the ids `list_render_presets` reports as working on this machine), `width`, `height` (even, 16–7680 × 16–4320), `fps` (1–240), `bitrate_kbps` (100–500000).
- Look options: `hide` (`nametags`, `players`, `particles`; HUD and chat are always hidden), `fixed_daytime` (ticks 0–24000, 6000 = noon, 18000 = midnight, through Flashback's time-of-day override), `fov` (vertical, 30–110), `brightness` (true/false: Flashback's night vision).
- `overwrite: true` replaces an earlier render of the same `output_name`: its folder and its video file. Other files with that name (e.g. subtitles `<name>.srt`) stay.
- A render that produces no new frame for `render.stallTimeoutSeconds` is reported as failed and its export is asked to stop, if exports can be cancelled. Flashback MCP starts no other export until it has ended.
- `cancel_job` stops a running export only when `list_render_presets` reports `can_cancel_exports` (an optional hook into Flashback's export). Otherwise the export runs to its end and its output is deleted.

### Render instance mode

To keep playing while videos render, run a second client just for rendering and set `"renderInstanceMode": true` in its `config/flashbackmcp.json`. That client does not pause when its window loses focus and shows Flashback's replay list instead of the title screen (at start and after a replay closes). Give the two clients different `server.port` values if both have Flashback MCP installed (or set the environment variable `FLASHBACKMCP_PORT` for one of them). Keep the clients in separate game folders, or at least give them different `paths.projectsDir` values: two games must not work on the same project at the same time.

## Example sessions

[docs/examples.md](docs/examples.md) shows five sessions as request → tool calls: a timelapse in `confirm_brief` mode, a highlight reel for a vertical video, hand-placed shots in `autonomous` mode, tracking something other than a player, and exact framing for two aspect ratios.

## Files

```
<game folder>/flashbackmcp/projects/<project>/
  project.json        working copies, where they came from and their new uuids
  replays/r1.zip      working copies (originals stay untouched)
  analysis/           cached analyses
  brief.json          brief with revision
  approvals.json      approvals with the words you used
  plans/plan.json     shot plan of the project (all replays)
  renders/            time maps of finished renders
  vision/             screenshots, maps, contact sheets (newest 200 kept)
  output/             rendered videos
  tmp/                job scratch space, emptied at every start
```

## Configuration

`config/flashbackmcp.json` is created with defaults on first start and never overwritten. Invalid values are logged and replaced by their defaults. Changes take effect after a restart.

| Field | Default | Meaning |
|---|---|---|
| `configVersion` | `1` | Format version of the file; leave as is |
| `server.port` | `25596` | Port on 127.0.0.1 (1024–65535; the address cannot be changed) |
| `server.allowedOrigins` | `[]` | Origins (`scheme://host[:port]`) of non-browser clients that send an `Origin` header. Browser pages cannot use the server. |
| `server.maxRequestBytes` | `1048576` | Largest accepted request body |
| `server.toolProfile` | `standard` | `standard` lists the tools needed to make videos; `full` adds the low-level and diagnostic ones (see Tools) |
| `server.structuredContent` | `false` | Also send every result as MCP `structuredContent` (the same JSON is always in the text block) |
| `controlMode` | `confirm_brief` | `autonomous`, `confirm_brief` or `confirm_shots` |
| `renderInstanceMode` | `false` | Dedicated render client, see above |
| `paths.projectsDir` | `flashbackmcp/projects` | Project folder, relative to the game folder unless absolute |
| `paths.ffmpegPath` | `""` | ffmpeg to use; empty = Homebrew locations, then `PATH` |
| `vision.previewWidth` / `previewHeight` | `480` / `270` | Size of screenshots and preview frames; with `width` and `height` in the brief, its aspect ratio is used |
| `vision.contactSheetMaxFrames` | `16` | Frames per contact sheet at most |
| `vision.jpegQuality` | `0.8` | JPEG quality of returned images (0.1–1.0) |
| `analysis.positionSampleSeconds` | `0.5` | How often player positions are sampled |
| `analysis.blockClusterRadius` | `16` | Block changes closer than this (blocks) form one building area |
| `analysis.blockClusterGapSeconds` | `30` | A pause longer than this starts a new building area |
| `analysis.strictOpenCheck` | `true` | Open only replays whose every packet could be checked. Set `false` for your own recordings from modded servers (voice chat, map mods, custom items): unsafe text, resource pack pushes and damaged chunk caches are still refused |
| `analysis.eventWeights` | see file | Weight of each event kind in scene scores |
| `analysis.sceneTypeWeights` | see file | Multiplier per scene type |
| `jobs.maxActiveJobs` | `8` | Queued or running jobs at most |
| `jobs.keepFinishedJobs` | `50` | Finished jobs kept for `job_status` |
| `render.stallTimeoutSeconds` | `180` | An export without a new frame for this long is reported as failed; `0` = never |

## Tools

53 tools in the `standard` profile, 59 with `server.toolProfile` `full`. Every tool description says what it needs and returns; these are the short versions.

**Server and jobs**

| Tool | What it does |
|---|---|
| `server_info` | Versions, control mode, tool profile and the conventions all tools share (coordinates, angles, times). Call first |
| `list_jobs` | Async jobs, newest first, with state and progress |
| `job_status` | State, progress and result of one job; `wait_seconds` waits for it |
| `cancel_job` | Cancels a queued or running job (a running export only if exports can be cancelled) |

**Replays and projects**

| Tool | What it does |
|---|---|
| `list_replays` | Original replays in Flashback's replay folder with duration, Minecraft version and `compatible` |
| `get_replay_info` | Metadata and markers of one original, without opening it |
| `list_projects` | Flashback MCP projects |
| `create_project` | Creates an empty project folder |
| `get_project` | A project with its working copies (source, duration, trim range) |
| `add_replay_to_project` | Copies an original into the project as a working copy with its own uuid |
| `trim_copy` | New working copy that keeps only whole segments around a time range |

**Viewer**

| Tool | What it does |
|---|---|
| `open_replay` | Opens a working copy in Flashback (job, after the playback check); it opens paused |
| `close_replay` | Closes it and returns to the main menu |
| `replay_status` | Open copy, time, speed, camera pose, whether Flashback exports or records |
| `seek_replay` | Jumps to a replay time and waits until the jump is done |
| `set_playback` | Playback speed: 1 real time, 0 pause, below 1 slow motion |

**Analysis**

| Tool | What it does |
|---|---|
| `analyze_replay` | Reads a working copy once (players, paths, fights, chat, building, sounds, ...) and caches the result |
| `get_overview` | Players, event counts, markers and scored scenes |
| `get_scene` | One scene: time range, bounds, actors, events, player paths |
| `get_entities_at` | Player positions and involved entities at a replay time |
| `get_entity_path` | Sampled path of a player or another moving entity |
| `find_hotspots` | Where and when the most happened, also away from the recording player |
| `find_events` | Events filtered by type, actor, time and area; with `render_output` also their video times |

**Spatial and vision** (need an open replay)

| Tool | What it does |
|---|---|
| `find_landmarks` | Biome areas, structure signs and groups of mobs in the loaded world |
| `get_loaded_area` | Which chunks the replay contains at a time, as bounds and a text map |
| `find_blocks` | Counts and locates blocks or tags in an area, with clusters |
| `find_block_changes` | What was built or broken in an area between two times (job) |
| `find_open_space` | Caves and halls with room for a camera |
| `describe_environment` | Biome, ground, ceiling, setting, notable and common blocks around a point or scene |
| `get_top_down_map` | Map image of an area with the analysis' player paths |
| `camera_candidates` | Free camera positions with line of sight to a target, for a shot type |
| `check_camera` | Checks cameras without rendering: walls, view of the target, light, framing |
| `screenshot` | One frame through Flashback's exporter |
| `contact_sheet` | Several frames (cameras or times) in one numbered image |
| `get_image` | An image produced earlier, by its ID |

**Brief**

| Tool | What it does |
|---|---|
| `list_presets` | The four presets and the default brief each expands to |
| `set_brief` | Sets the project's brief (preset plus overrides); withdraws its approval |
| `get_brief` | The brief as given and expanded, its revision and whether it is approved |
| `clear_brief` | Removes the brief, its approval and the approvals of the shots |

**Plan**

| Tool | What it does |
|---|---|
| `plan_from_brief` | Builds the shot plan of every replay in the brief from the analyses (job) |
| `set_plan` | Sets a whole plan in one call |
| `add_shot` | Adds a shot; the mod computes the camera path and checks it against the world |
| `update_shot` | Changes a shot; its revision increases |
| `remove_shot` | Removes a shot |
| `get_plan` | Shots in video order with times, speed, problems, export parts and whether the plan compiles |
| `clear_plan` | Removes all shots (or those of one replay) |
| `preview_shot` | A few frames of one shot exactly as the export will show them |
| `preview_plan` | A few frames of every shot, one row per shot, in one image |

**Control and render**

| Tool | What it does |
|---|---|
| `get_control_mode` | The control mode you set and what is approved |
| `approve_brief` | Records your approval of a brief revision, with your words. Only after you agreed in the chat |
| `approve_shots` | Records your approval of shots at their revisions, with your words. Only after you agreed in the chat |
| `list_render_presets` | The resolved `default` settings, the containers, codecs and encoders Flashback reports as working, and `can_cancel_exports` |
| `render` | Exports the brief's replays or the project's plan into `output/` (job, parts, trim, join, time map) |

**Only with `server.toolProfile` `full`**

| Tool | What it does |
|---|---|
| `list_keyframes` | Raw keyframes of the "Flashback MCP" scene in the open replay |
| `set_keyframes` | Replaces those keyframes (camera, timelapse, FOV, in/out markers) |
| `clear_keyframes` | Removes them |
| `apply_plan` | Puts the open replay's plan (its first part) into that scene, as `render` would |
| `export_range` | Exports a replay range with the scene's current keyframes |
| `test_job` | A harmless job that only waits, to test job handling in a client |

Long operations (opening, analysis, previews, contact sheets, planning, rendering) run as jobs with an ID, progress and cancellation. These tools and `job_status` take `wait_seconds` (up to 50): the call then waits for the job, and the image of a preview or contact sheet comes back in the same answer.

**Resources:** `flashbackmcp://project` (project of the open replay), `flashbackmcp://brief`, `flashbackmcp://plan`, `flashbackmcp://scenes` (scenes of the open replay's analysis), `flashbackmcp://jobs`.
**Prompts:** `timelapse`, `highlight_reel`, `cinematic`, `pvp_montage`: one per preset, with an optional `request` argument for your wishes; each gives the model the workflow for that preset.

## Security

What the mod does to protect your game and files:

- The server binds to `127.0.0.1` only and checks the `Host` and `Origin` headers, so web pages cannot reach it through DNS rebinding.
- Project and output names are limited to 1–48 lower-case letters, digits, `-` and `_`, working copy IDs to `r1`, `r2`, ...; paths cannot leave the project folder. Original replays are only read.
- Replay files are treated as untrusted input: the reader bounds counts, lengths and sizes and can be cancelled; archives with unsafe or colliding entry names or damaged metadata are refused.
- A working copy is only opened (also for previews and renders) after an analysis found no chat, title, boss bar or player list text that expands too far to render safely; otherwise it is refused.
- Text from replays (player names, chat, world and marker names, ...) is cleaned and marked as untrusted data in results (quoted, or in fields ending in `_untrusted`). Approvals only count when they come from you in the chat.
- Tool results go to the AI provider of your MCP client: names and chat from replays, images, server names, and file paths, which can contain your computer's user name. Do not connect a client you would not show these to.
- Approvals are a rule for the model, not a lock: the mod checks that the approved revision is what renders, but it cannot tell whether you really wrote the words the model passes on. Let your MCP client ask before `approve_brief`, `approve_shots` and `render` if you want to be certain.
- Every export setting is checked against Flashback's runtime lists before an export starts. ffmpeg is started with an argument list, never through a shell.

## Limitations

- Minecraft 26.4 only. Tested with Flashback 0.50.0 only: newer versions are accepted at load time, but Flashback has no public API and Flashback MCP calls its internals, so another version may break it. A version other than the tested one is reported as a warning in the log and in `server_info`.
- No audio: videos are exported without sound, whatever Flashback's own setting is. `audio: true` is refused.
- `render_preset` is only `"default"` plus overrides; there are no named encoding presets.
- Exports block the game they run in (Flashback's export screen takes over). Use a render instance to keep playing. Render instance mode has not been checked in a real client yet.
- A replay only contains the chunks the recording player had loaded. Everything else renders as empty sky or void; `get_loaded_area` shows the limits.
- `brightness` is on/off (night vision). There is no render distance or cloud setting.
- Players and moving entities are sampled continuously; other entities are only located at event times.
- Flashback is "all rights reserved" (by Moulberry). Flashback MCP contains no Flashback code, does not bundle Flashback and does not use files from Flashback's jar (such as its ffmpeg); it only calls Flashback at runtime.

## Troubleshooting

| Problem | Fix |
|---|---|
| Client cannot connect | Is the game running? The log line `MCP server listening on ...` shows the URL. If it says `MCP server disabled: could not listen on 127.0.0.1:25596`, the port is in use (e.g. a second client): change `server.port` and restart. |
| `403 Forbidden` | The client sends an `Origin` header; add that origin to `server.allowedOrigins`. A wrong `Host` header is refused too. |
| "Unsupported protocol version" | The MCP client uses a protocol version the server does not know; supported: 2026-07-28, 2025-11-25, 2025-06-18, 2025-03-26. |
| Replay cannot be added ("Flashback cannot play it in this game") | It was recorded with another Minecraft version (network protocol). Record with 26.4. |
| `open_replay` refused: "does not open this replay" | The playback check found text that could freeze the game, or data it could not check. For your own recordings from modded servers, set `analysis.strictOpenCheck` to `false`. |
| "ffmpeg ... does not run" / "ffmpeg could not be started" | Install ffmpeg (e.g. Homebrew) or set `paths.ffmpegPath`, or use `separate_files`, or change the plan so it renders in one part. |
| "cannot export while the game is in exclusive fullscreen" | Leave exclusive fullscreen (F11), then render again. |
| "The game is paused (pause menu open)" | Close the pause menu and turn off pause on lost focus (F3+P), or use a render instance. |
| Render refused | Read the reasons: missing approvals in `confirm_brief`/`confirm_shots`, no plan, or render settings passed outside `autonomous`. |
| Render "made no progress" | The export stalled for `render.stallTimeoutSeconds`; restart the game. If Flashback's export progress was still moving, the export is only slow: raise `render.stallTimeoutSeconds`. |
| A low-level tool is missing | `list_keyframes`, `set_keyframes`, `clear_keyframes`, `export_range`, `apply_plan` and `test_job` need `server.toolProfile` `full`. |

## Building from source

JDK 25 is required.

```bash
git clone https://github.com/DUzzL/mcp-core.git "../MCP Core"   # once: the shared libraries mcp-core and replay-core
(cd "../MCP Core" && ./gradlew publishToMavenLocal)   # once, and after every update of MCP Core
./gradlew build
```

On Windows, run the commands in Git Bash, or use `gradlew.bat` instead of `./gradlew`.

The jar is written to `build/libs/flashback-mcp-<version>.jar`. `./gradlew test` runs the unit tests, `./gradlew runClient` starts a development client with Flashback and Fabric API (game folder `run/`). Flashback is resolved from the Modrinth maven at compile time and is not included in the jar.

## License

GPL-3.0-or-later, see [LICENSE](LICENSE). Flashback is a separate mod by Moulberry under its own licence ("all rights reserved"); Flashback MCP contains no Flashback code and does not bundle Flashback.
