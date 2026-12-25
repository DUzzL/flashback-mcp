# Flashback MCP – example sessions

Five sessions written as the user's request followed by the tool calls a model makes. Jobs are awaited with `wait_seconds` (values above 50 are clamped to 50 and reported as `wait_clamped_to`) or `job_status`. Arguments are abbreviated; the tool descriptions list all of them.

Note the order: `analyze_replay` runs while the working copy is closed, and the brief, plan, preview and render tools work on the project of the replay opened with `open_replay`.

## 1. Timelapse (control mode `confirm_brief`, the default)

*"Make a 30-second timelapse of the base we built yesterday."*

```
server_info                           → versions, control mode confirm_brief, conventions
list_replays                          → finds yesterday's replay
create_project {name: "base"}
add_replay_to_project {project: "base", replay: "<id from list_replays>"}   → working copy r1
analyze_replay {project: "base", replay_id: "r1", wait_seconds: 50}
get_overview {project: "base", replay_id: "r1"}                             → building scenes
open_replay {project: "base", replay_id: "r1", wait_seconds: 30}
set_brief {brief: {preset: "timelapse", duration: 30}}
get_brief                             → the model shows you the expanded brief and its revision
```

You answer in the chat: *"Looks good, go ahead."*

```
approve_brief {brief_revision: 1, user_said: "Looks good, go ahead."}
plan_from_brief {wait_seconds: 50}
preview_plan {wait_seconds: 50}       → one image, a row of frames per shot
render {wait_seconds: 50}             → job ID (a long render keeps running)
job_status {job_id: "<id>", wait_seconds: 50}   → output file, frame_accurate, time_map
```

If the model calls `render` before your approval, the render is refused with the reason ("The brief (revision 1) is not approved ...").

## 2. Highlight reel for a vertical video (`confirm_brief`)

*"Cut the best fights of yesterday's session into a one-minute vertical video."*

```
create_project {name: "fights"}
add_replay_to_project {project: "fights", replay: "<id>"}                   → r1
analyze_replay {project: "fights", replay_id: "r1", wait_seconds: 50}
get_overview {project: "fights", replay_id: "r1", types: ["combat"]}
open_replay {project: "fights", replay_id: "r1", wait_seconds: 30}
list_render_presets                   → default settings, working containers/codecs/encoders
set_brief {brief: {preset: "highlight_reel", duration: 60, width: 1080, height: 1920}}
get_brief                             → shown to you
```

*"Make it 45 seconds."* The model changes the brief (a new revision), shows it again and approves only after your next OK:

```
set_brief {brief: {preset: "highlight_reel", duration: 45, width: 1080, height: 1920}}
get_brief                             → revision 2, shown to you
approve_brief {brief_revision: 2, user_said: "OK, render it."}
plan_from_brief {wait_seconds: 50}
preview_plan {wait_seconds: 50}
update_shot {shot_id: "sh3", type: "orbit"}     (a shot you did not like)
preview_shot {shot_id: "sh3", wait_seconds: 50}
render {wait_seconds: 50}
```

In `confirm_brief` the shots themselves need no approval; output size and the other render settings come from the approved brief.

## 3. Hand-placed shot (control mode `autonomous`)

*"Fly once around the castle at sunset, 10 seconds."* The user has set `"controlMode": "autonomous"` in `config/flashbackmcp.json`, so no approval is needed and render settings may be passed to `render`.

```
open_replay {project: "base", replay_id: "r1", wait_seconds: 30}
find_landmarks                        → structure signs near the castle
find_blocks {blocks: ["#minecraft:stone_bricks"], x: 120, z: -340, radius: 64}   → cluster center
get_loaded_area                       → the castle is inside the loaded chunks
camera_candidates {shot_type: "orbit", x: 120, z: -340}
add_shot {type: "orbit", target: {x: 120, y: 72, z: -340}, radius: 40, degrees: 360,
          replay_start_seconds: 120, replay_end_seconds: 130}                → sh1
check_camera {cameras: [{id: "start", time_seconds: 120, x: 160, y: 84, z: -340, look_at: {x: 120, y: 72, z: -340}}]}
preview_shot {shot_id: "sh1", fixed_daytime: 12500, hide: ["players"], wait_seconds: 50}
render {fixed_daytime: 12500, hide: ["players"], overwrite: true, wait_seconds: 50}
```

Without a brief, `render` exports the project's shot plan. The same plan in `confirm_shots` mode needs `get_plan`, your OK in the chat and `approve_shots {shots: [{shot_id: "sh1", revision: 1}], user_said: "..."}` first; settings such as `fixed_daytime` then cannot be passed to `render` (they come from a brief, if one is set), so a sunset needs a brief with `fixed_daytime` in that mode.

## 4. Tracking off-recorder action (non-player entities & sounds)

*"Follow the puck across the ice rink during the hockey match and track the best shot on goal."* The recording player sits in the stands, so the action is off-recorder.

```
analyze_replay {project: "hockey", replay_id: "r1", wait_seconds: 50}
find_hotspots {project: "hockey", replay_id: "r1"}                                    → ranked rink clusters (recorder excluded by default)
find_events {project: "hockey", replay_id: "r1", sound_contains: ["slime", "bell"], group_by: "sound_id"}
get_entities_at {project: "hockey", replay_id: "r1", time_seconds: 42, only_present: true}
get_entity_path {project: "hockey", replay_id: "r1", entity_type: "slime", near: [25, 64, 10], radius: 20,
                 from_seconds: 40, to_seconds: 55, step_seconds: 0.5}                 → puck samples + despawn gaps
open_replay {project: "hockey", replay_id: "r1", wait_seconds: 30}
add_shot {type: "track", actor: "minecraft:slime#42", position: {x: 26, y: 72, z: 24},
          replay_start_seconds: 40, replay_end_seconds: 48,
          min_pitch: -45, max_pitch: 55, max_turn_deg_per_sec: 55, look_smoothing_seconds: 0.5, lead_seconds: 0.25}
preview_shot {shot_id: "sh1", wait_seconds: 50}
```

If the puck despawns between rounds, `get_entity_path` lists the gap without interpolating across it, and `add_shot` rejects any shot range that crosses the gap with the exact gap window.

## 5. Exact framing for a build in 16:9 and 9:16

*"Show the gingerbread house we built between 10 s and 180 s in a 9:16 vertical reel without cropping it."*

```
open_replay {project: "winter", replay_id: "r1", wait_seconds: 30}
find_block_changes {min_x: 5020, min_y: 60, min_z: 88, max_x: 5050, max_y: 80, max_z: 118,
                    from_seconds: 10, to_seconds: 180, wait_seconds: 50}
    → cluster bounds {min_x: 5032, min_y: 64, min_z: 100, max_x: 5035, max_y: 71, max_z: 103}, center (5034, 68, 102)
get_top_down_map {x: 5034, z: 102, radius: 32, grid: 16, compass: true}
camera_candidates {shot_type: "static", target_bounds: {min_x: 5032, min_y: 64, min_z: 100, max_x: 5035, max_y: 71, max_z: 103},
                   fov: 70, aspect: ["16:9", "9:16"], fill: 0.6}
check_camera {target_bounds: {min_x: 5032, min_y: 64, min_z: 100, max_x: 5035, max_y: 71, max_z: 103},
              aspects: ["16:9", "9:16"],
              cameras: [{id: "front", x: 5034, y: 70, z: 82, look_at: {x: 5034, y: 68, z: 102}}]}
add_shot {type: "static", position: {x: 5034, y: 70, z: 82}, look_at: {x: 5034, y: 68, z: 102},
          target_bounds: {min_x: 5032, min_y: 64, min_z: 100, max_x: 5035, max_y: 71, max_z: 103},
          replay_start_seconds: 170, replay_end_seconds: 176}
preview_shot {shot_id: "sh1", aspect: "9:16", guides: ["center", "thirds", "safe_9x16"], wait_seconds: 50}
```

`check_camera` projects all 8 corners of `target_bounds` using Minecraft's exact vertical FOV and yaw/pitch/roll axes (so looking south toward `+Z` correctly treats east `+X` as image-left and west `-X` as image-right) and reports any `too_close`, `too_far`, or `off_center` issue with world-space correction hints before rendering a single frame.
