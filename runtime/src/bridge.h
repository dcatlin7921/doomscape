// SPDX-License-Identifier: 0BSD
#ifndef DOOM_DESKTOP_BRIDGE_H
#define DOOM_DESKTOP_BRIDGE_H
#include <stdint.h>
#define DD_MAGIC 0x44444f4dU
#define DD_VERSION 4
#define DD_HEADER_SIZE 4096
#define DD_MAX_WIDTH 3840
#define DD_MAX_HEIGHT 2160
#define DD_FRAME_BYTES (DD_MAX_WIDTH * DD_MAX_HEIGHT * 4)
#define DD_FILE_SIZE (DD_HEADER_SIZE + DD_FRAME_BYTES)
/* Engine writes with an odd/even sequence counter. Pixels are RGBA8888
 * in memory (byte[0]=R byte[1]=G byte[2]=B byte[3]=A), which is what
 * Bitmap.Config.ARGB_8888 reads. Verified against the consumer, not assumed.
 * Consumers copy only when seq is even and unchanged after the copy.
 * frame is an image revision, not a render/tic count. An unchanged image
 * retains its frame ID while seq and telemetry (including tic) advance. */
typedef struct {
    uint32_t magic, version, seq, width, height, stride;
    uint32_t bot, paused, audible, gamestate;
    uint64_t frame, tic;
    int32_t leveltime, health, x, y, kills, items, secrets;
    char map[16];
    uint32_t pid, campaign, audio_peak;
    int32_t angle;
    uint32_t pixel_aspect_num, pixel_aspect_den;
    int32_t fov, view_width, view_height, hud_layout;
    uint32_t bot_replans;
    uint32_t render_fps, render_lerp;
    int32_t render_angle;
    uint32_t human_quits;
    uint32_t owner, agent_gen;
    int32_t armor, ammo[4], ready_weapon;
    uint32_t weapons_owned, keys;
    int32_t z, momx, momy, damage_count;
    uint32_t deaths, levels_completed;
    uint32_t bot_stuck;

    /* ---- added in DD_VERSION 4 (v1.1.0) -----------------------------------
     * Appended at the end on purpose: every field above keeps its offset, so a
     * reader compiled against version 3 still parses the fields it knows. The
     * version check in each reader is what refuses a mismatch outright.
     */

    /* Monotonic milliseconds at the writer's last DD_Export or DD_Heartbeat.
     * This is the liveness predicate: a reader compares it against a freshly
     * read clock in its OWN process, never as an absolute across processes.
     * Lets a consumer distinguish paused-on-purpose from wedged from gone. */
    uint32_t writer_beat_ms;

    /* Incremented by DD_Init on every map of the frame file. A reader captures
     * it before the seqlock dance and rejects the sample if it changed, so a
     * mapping that outlived its writer can never be trusted as current. */
    uint32_t epoch;

    /* Engine suspended by the app (screen off, hidden) as distinct from the
     * user pausing the game. `paused` used to encode this tri-state as 2/0,
     * which three consumers each decoded as a boolean. */
    uint32_t suspended;

    /* Incremented on every successful checkpoint write, plus the monotonic time
     * of the last one. Two independent save cadences exist in this process —
     * the engine's own 30-second timer and Java's request on memory pressure —
     * and before this there was no way for Java to confirm its request landed.
     * A stale generation means the save did not happen. */
    uint32_t save_generation;
    uint32_t last_save_ms;

    /* Per-phase cost attribution, published about once a second. Microseconds
     * per second of wall time for each phase, plus how many of each ran. Lets a
     * change be measured rather than believed: before this, the headline
     * performance number had no breakdown and every optimisation was a guess. */
    uint32_t prof_tic_us;
    uint32_t prof_render_us;
    uint32_t prof_tics;
    uint32_t prof_frames;

    /* What the bot is trying to do, so a viewer can tell intent from a fight
     * scene. search_stage mirrors the bot's own search progression
     * (0 normal, 1 exit-secret, 2 exit-normal, 3 pit-items); target_present says
     * whether it currently has a live combat target. Neither existed before: the
     * bot computed both and exported neither. */
    uint32_t bot_search_stage;
    uint32_t bot_target_present;

    /* How many monsters currently have the player as their target. Turns a
     * health number into a scene: "surrounded by 5" reads differently from
     * "lost 3 health". */
    uint32_t bot_threat_count;

    /* Tics the bot's search stage has been unchanged. The 25-second stuck timer
     * resets on any cell the bot has not visited, so a bot wandering new ground
     * without progress never trips it — but a viewer can see the difference
     * between "exploring" and "going in circles" if the engine says how long the
     * current search has been running. */
    uint32_t bot_search_tics;

    /* The bot's selected combat stance: 0 Scavenger, 1 Soldier, 2 Berserker.
     * Escalation moves it as a run proves itself, and the HUD names it. */
    uint32_t bot_stance;

    /* The most recent HUD message, truncated to 23 chars plus NUL, and the tic
     * it was posted at. Every bot line and pickup message is rendered into the
     * exported pixels at 640x480 and then upscaled, where it is barely legible;
     * capturing it lets the consumer draw it as a real caption instead.
     * The tic lets a consumer age it out rather than showing a stale line. */
    char last_message[24];
    uint32_t last_message_tic;

    /* How many times the user has asked for a level restart this session.
     * Monotonic, so a UI can confirm a request actually took effect rather than
     * the level merely looking similar. */
    uint32_t restarts;

    /* How many times the bot's navigation has been re-planned this session,
     * either by its own stuck ladder or by the user nudging it. Monotonic, so a
     * UI can confirm a nudge took effect. */
    uint32_t replans;

    /* Name of whatever last damaged the player, truncated to 15 chars plus NUL.
     * The most cinematic moment in an autonomous run is the player being mauled,
     * and the only trace used to be a five-point drop in a 1 Hz strip. */
    char damage_source[16];

    /* NOTE: `weapons_owned` and `keys` already exist earlier in this struct (see
     * the armor/ammo group) and the engine already populates them. The feed uses
     * those rather than adding duplicates — the first attempt at this declared a
     * second `weapons_owned` and the compiler caught the collision. */

    /* World-effective skill, 0-4, including when a checkpoint is restored. */
    uint32_t skill;

    /* Damage-per-tic of the sector the player is standing in, 0 when safe.
     *
     * This is the input getAdjustedDistance multiplies by (b_path.cpp:358), which
     * already prices damaging floors correctly -- including the radiation suit and
     * SDMG_IGNORESUIT. Nothing exported it, so the pricing could not be observed.
     * Appended after `skill` so every offset above is unchanged. */
    uint32_t hazard_damage;

    uint32_t selected_skill, auto_skill;
    /* The latest identified transition initialized here, then committed to disk.
     * A restored checkpoint also carries its last committed request ID. */
    uint64_t applied_level_request_id, saved_level_request_id;
    uint32_t checkpoint_source;  /* 0 fresh, 1 slot 7, 2 slot 7 predecessor */
    char campaign_start[16];

    /* Snapshot associated with the most recent levels_completed increment.
     * It remains available after the next map has replaced the live counters. */
    char completed_map[16], completed_reason[48];
    int32_t completed_kills, completed_items, completed_secrets;
    int32_t completed_total_kills, completed_total_items, completed_total_secrets;
} DDHeader;
#endif
