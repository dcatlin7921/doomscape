/*
 * Build-time guard for the frame-header ABI.
 *
 * DoomGame.java mirrors DDHeader's byte offsets by hand. That mirror silently
 * disagreed with the C struct once already, which produced garbage telemetry
 * (health read from the wrong byte). These asserts make any such drift fail the
 * build instead of corrupting the HUD at runtime.
 *
 * This file is compiled twice: once by the host compiler from build-apk.sh and
 * once by the Android NDK as part of the native library. If you add a field the
 * Java side reads, add a CHECK for it here AND update DoomGame.java.
 */
#include <stddef.h>
#include "bridge.h"

#define CHECK(field, expected)                                              \
    _Static_assert(offsetof(DDHeader, field) == (expected),                 \
                   "DDHeader." #field " moved: update DoomGame.java offsets")

/* Header prologue. */
CHECK(magic,    0);
CHECK(version,  4);
CHECK(seq,      8);
CHECK(width,   12);
CHECK(height,  16);
CHECK(stride,  20);
CHECK(bot,     24);
CHECK(paused,  28);
CHECK(audible, 32);
CHECK(gamestate, 36);

/* 64-bit fields land on 8-byte boundaries, so these are not packed. */
CHECK(frame,   40);
CHECK(tic,     48);

/* Fields the Java HUD and telemetry reader actually consume. */
CHECK(leveltime,         56);
CHECK(health,            60);
CHECK(kills,             72);
CHECK(items,             76);
CHECK(secrets,           80);
CHECK(map,               84);
CHECK(pid,              100);
CHECK(render_angle,    152);
CHECK(pixel_aspect_num, 116);
CHECK(pixel_aspect_den, 120);
CHECK(armor,            168);
CHECK(ready_weapon,     188);
CHECK(deaths,           216);
CHECK(levels_completed, 220);

/*
 * The map name is a fixed 16-byte buffer; Java reads exactly this many bytes
 * from CHECK(map) and NUL-terminates. Keep the two in step.
 */
_Static_assert(sizeof(((DDHeader *)0)->map) == 16,
               "DDHeader.map size changed: update OFF_MAP_LEN in DoomGame.java");

/*
 * The frame file reserves a 4096-byte header. If the struct ever outgrows it,
 * the engine would overwrite live pixels with header fields.
 */
_Static_assert(sizeof(DDHeader) <= DD_HEADER_SIZE,
               "DDHeader no longer fits in DD_HEADER_SIZE");

/* Anchor a couple of constants the Java side also hardcodes. */
_Static_assert(DD_MAGIC == 0x44444f4dU, "DD_MAGIC changed: update DoomGame.java");
_Static_assert(DD_VERSION == 4, "DD_VERSION changed: update HeaderOffsets generator");

/* ---- v1.1.0 fields ---------------------------------------------------- */
CHECK(writer_beat_ms, 228);
CHECK(epoch,          232);
CHECK(suspended,      236);
CHECK(save_generation, 240);
CHECK(last_save_ms,    244);
CHECK(prof_tic_us,     248);
CHECK(prof_render_us,  252);
CHECK(prof_tics,       256);
CHECK(prof_frames,     260);
CHECK(bot_search_stage,   264);
CHECK(bot_target_present, 268);
CHECK(bot_threat_count,   272);
CHECK(bot_search_tics,    276);
CHECK(bot_stance,         280);
CHECK(replans,            316);
CHECK(damage_source,      320);
CHECK(restarts,           312);
CHECK(last_message,       284);
CHECK(last_message_tic,   308);
CHECK(weapons_owned,      192);
CHECK(keys,               196);
CHECK(skill,              336);
CHECK(hazard_damage,      340);
CHECK(selected_skill,     344);
CHECK(auto_skill,          348);
CHECK(applied_level_request_id, 352);
CHECK(saved_level_request_id,   360);
CHECK(checkpoint_source,  368);
CHECK(campaign_start,     372);
_Static_assert(sizeof(((DDHeader *)0)->campaign_start) == 16,
               "campaign_start size changed: update the Java reader");
_Static_assert(sizeof(((DDHeader *)0)->damage_source) == 16,
               "damage_source size changed: update the Java reader");

/*
 * Invariants the runtime actually depends on, added in v1.1.0. Each of these
 * is a hard precondition somewhere in the code, and none of them was checked.
 */

/*
 * DoomTileService maps exactly one page (HeaderOffsets.HEADER_SIZE) to avoid
 * pulling a 33 MB mapping into the launcher's process. If the header ever
 * stopped being page-aligned, that map would silently truncate the struct.
 */
_Static_assert(DD_HEADER_SIZE % 4096 == 0,
               "DD_HEADER_SIZE is not page-aligned: DoomTileService maps one page");

/*
 * FRAME_BYTES is used in 32-bit arithmetic to bound a buffer that Java
 * allocates. An overflow here would make the bound meaningless.
 */
_Static_assert((uint64_t)DD_MAX_WIDTH * DD_MAX_HEIGHT * 4u <= 0xFFFFFFFFu,
               "DD_MAX_WIDTH * DD_MAX_HEIGHT * 4 overflows 32 bits");

_Static_assert(DD_FRAME_BYTES == DD_MAX_WIDTH * DD_MAX_HEIGHT * 4,
               "DD_FRAME_BYTES does not match the width/height product");

/*
 * The struct must not have grown past what the Java side is generated with.
 * If this fires, regenerate HeaderOffsets.java and update the consumers.
 */
_Static_assert(sizeof(DDHeader) <= DD_HEADER_SIZE,
               "DDHeader fields exceed DD_HEADER_SIZE");
