/*
 * Generates the Java frame-header offset constants from the C struct.
 *
 * Four separate hand-written copies of DDHeader's byte offsets existed in the
 * Java tree (DoomGame, DoomTileService, the telemetry decode, and the tile's
 * seqlock). offsets_check.c guarded only one of them, so the other three could
 * drift silently — which is exactly how the original offset-drift bug happened.
 *
 * This generator removes the class of bug rather than one instance of it: the
 * offsets are now derived from the same struct the engine writes, so a field
 * that moves changes the generated file, and a consumer referencing an offset
 * the generator did not emit fails to compile.
 *
 * Run by build-apk.sh. Writes to stdout; the caller redirects into the build
 * directory, never the source tree, so a generated artefact can never be edited
 * by hand and cannot drift from its generator.
 *
 *   gcc -I<root> -o gen gen_offsets.c && ./gen > HeaderOffsets.java
 */
#include <stdio.h>
#include <stddef.h>
#include "bridge.h"

/* Emission order is grouped for readability, not dependency. */
static const struct { const char *name; size_t off; } OFF[] = {
    /* prologue */
    {"MAGIC",       offsetof(DDHeader, magic)},
    {"VERSION",     offsetof(DDHeader, version)},
    {"SEQ",         offsetof(DDHeader, seq)},
    {"WIDTH",       offsetof(DDHeader, width)},
    {"HEIGHT",      offsetof(DDHeader, height)},
    {"STRIDE",      offsetof(DDHeader, stride)},
    {"BOT",         offsetof(DDHeader, bot)},
    {"PAUSED",      offsetof(DDHeader, paused)},
    {"AUDIBLE",     offsetof(DDHeader, audible)},
    {"GAMESTATE",   offsetof(DDHeader, gamestate)},
    /* 64-bit */
    {"FRAME",       offsetof(DDHeader, frame)},
    {"TIC",         offsetof(DDHeader, tic)},
    /* telemetry */
    {"LEVELTIME",   offsetof(DDHeader, leveltime)},
    {"HEALTH",      offsetof(DDHeader, health)},
    {"X",           offsetof(DDHeader, x)},
    {"Y",           offsetof(DDHeader, y)},
    {"KILLS",       offsetof(DDHeader, kills)},
    {"ITEMS",       offsetof(DDHeader, items)},
    {"SECRETS",     offsetof(DDHeader, secrets)},
    {"MAP",         offsetof(DDHeader, map)},
    {"PID",         offsetof(DDHeader, pid)},
    {"ARMOR",       offsetof(DDHeader, armor)},
    {"READY_WEAPON",offsetof(DDHeader, ready_weapon)},
    {"DEATHS",      offsetof(DDHeader, deaths)},
    {"LEVELS_COMPLETED", offsetof(DDHeader, levels_completed)},
    /* geometry and render state */
    {"PIXEL_ASPECT_NUM", offsetof(DDHeader, pixel_aspect_num)},
    {"PIXEL_ASPECT_DEN", offsetof(DDHeader, pixel_aspect_den)},
    {"VIEW_WIDTH",  offsetof(DDHeader, view_width)},
    {"VIEW_HEIGHT", offsetof(DDHeader, view_height)},
    /*
     * fov was the one rendering control with no published offset, so it could
     * not be read back and a v1.8.7 check could not tell whether `fov N`
     * reached the renderer or was accepted and ignored — the failure the
     * resolution presets turned out to have. Offsets belong here for the same
     * reason the rest do: a field the reader needs must come from the same
     * struct the engine writes.
     */
    {"FOV",         offsetof(DDHeader, fov)},
    {"SKILL",       offsetof(DDHeader, skill)},
    {"HAZARD_DAMAGE", offsetof(DDHeader, hazard_damage)},
    {"SELECTED_SKILL", offsetof(DDHeader, selected_skill)},
    {"AUTO_SKILL", offsetof(DDHeader, auto_skill)},
    {"APPLIED_LEVEL_REQUEST_ID", offsetof(DDHeader, applied_level_request_id)},
    {"SAVED_LEVEL_REQUEST_ID", offsetof(DDHeader, saved_level_request_id)},
    {"CHECKPOINT_SOURCE", offsetof(DDHeader, checkpoint_source)},
    {"CAMPAIGN_START", offsetof(DDHeader, campaign_start)},
    {"COMPLETED_MAP", offsetof(DDHeader, completed_map)},
    {"COMPLETED_REASON", offsetof(DDHeader, completed_reason)},
    {"COMPLETED_KILLS", offsetof(DDHeader, completed_kills)},
    {"COMPLETED_ITEMS", offsetof(DDHeader, completed_items)},
    {"COMPLETED_SECRETS", offsetof(DDHeader, completed_secrets)},
    {"COMPLETED_TOTAL_KILLS", offsetof(DDHeader, completed_total_kills)},
    {"COMPLETED_TOTAL_ITEMS", offsetof(DDHeader, completed_total_items)},
    {"COMPLETED_TOTAL_SECRETS", offsetof(DDHeader, completed_total_secrets)},
    {"HUD_LAYOUT",  offsetof(DDHeader, hud_layout)},
    {"RENDER_FPS",  offsetof(DDHeader, render_fps)},
    /* Heading, for the HUD's mini-map. Already in the header, read by nothing. */
    {"RENDER_ANGLE", offsetof(DDHeader, render_angle)},
    {"ANGLE",        offsetof(DDHeader, angle)},
};

static const struct { const char *name; size_t off; } NEW_OFF[] = {
    /* Added by v1.1.0. Kept separate so the diff is obvious. */
    {"WRITER_BEAT_MS", 0},
    {"EPOCH",          0},
    {"SUSPENDED",      0},
};

int main(void)
{
    printf("package com.doomscape.wallpaper;\n\n");
    printf("/*\n");
    printf(" * GENERATED FILE - DO NOT EDIT.\n");
    printf(" *\n");
    printf(" * Produced by src/gen_offsets.c from src/bridge.h. Every byte offset in\n");
    printf(" * this file is derived from the same struct the engine writes, so the\n");
    printf(" * header contract cannot drift between the two languages.\n");
    printf(" *\n");
    printf(" * To add a field: declare it in bridge.h, add a CHECK to offsets_check.c,\n");
    printf(" * add an entry to OFF[] in gen_offsets.c, and rebuild. A consumer that\n");
    printf(" * references an offset not emitted here will not compile.\n");
    printf(" */\n");
    printf("final class HeaderOffsets {\n");
    printf("    private HeaderOffsets() {}\n\n");

    printf("    static final int HEADER_SIZE = %d;\n", DD_HEADER_SIZE);
    printf("    static final int MAGIC_VALUE = 0x%08X;\n", DD_MAGIC);
    printf("    static final int VERSION_VALUE = %d;\n", DD_VERSION);
    printf("    static final int MAX_WIDTH = %d;\n", DD_MAX_WIDTH);
    printf("    static final int MAX_HEIGHT = %d;\n", DD_MAX_HEIGHT);
    printf("    static final int FRAME_BYTES = %d;\n", DD_FRAME_BYTES);
    printf("    static final int FILE_SIZE = %d;\n", DD_FILE_SIZE);
    printf("    static final int STRUCT_SIZE = %d;\n", (int)sizeof(DDHeader));
    printf("    static final int MAP_LEN = %d;\n", (int)sizeof(((DDHeader *)0)->map));
    printf("\n");

    for (unsigned i = 0; i < sizeof(OFF) / sizeof(OFF[0]); i++)
        printf("    static final int %s = %d;\n", OFF[i].name, (int)OFF[i].off);

    printf("\n    /* Added by v1.1.0 (see PLAN_BACKLOG_II.md). */\n");
    printf("    static final int WRITER_BEAT_MS = %d;\n",
           (int)offsetof(DDHeader, writer_beat_ms));
    printf("    static final int EPOCH = %d;\n", (int)offsetof(DDHeader, epoch));
    printf("    static final int SUSPENDED = %d;\n", (int)offsetof(DDHeader, suspended));
    printf("    static final int SAVE_GENERATION = %d;\n",
           (int)offsetof(DDHeader, save_generation));
    printf("    static final int LAST_SAVE_MS = %d;\n",
           (int)offsetof(DDHeader, last_save_ms));
    printf("    static final int PROF_TIC_US = %d;\n",
           (int)offsetof(DDHeader, prof_tic_us));
    printf("    static final int PROF_RENDER_US = %d;\n",
           (int)offsetof(DDHeader, prof_render_us));
    printf("    static final int PROF_TICS = %d;\n",
           (int)offsetof(DDHeader, prof_tics));
    printf("    static final int PROF_FRAMES = %d;\n",
           (int)offsetof(DDHeader, prof_frames));
    printf("    static final int BOT_SEARCH_STAGE = %d;\n",
           (int)offsetof(DDHeader, bot_search_stage));
    printf("    static final int BOT_TARGET_PRESENT = %d;\n",
           (int)offsetof(DDHeader, bot_target_present));
    printf("    static final int BOT_THREAT_COUNT = %d;\n",
           (int)offsetof(DDHeader, bot_threat_count));
    printf("    static final int BOT_SEARCH_TICS = %d;\n",
           (int)offsetof(DDHeader, bot_search_tics));
    printf("    static final int BOT_STANCE = %d;\n",
           (int)offsetof(DDHeader, bot_stance));
    printf("    static final int DAMAGE_SOURCE = %d;\n",
           (int)offsetof(DDHeader, damage_source));
    printf("    static final int LAST_MESSAGE = %d;\n",
           (int)offsetof(DDHeader, last_message));
    printf("    static final int LAST_MESSAGE_TIC = %d;\n",
           (int)offsetof(DDHeader, last_message_tic));
    printf("    static final int LAST_MESSAGE_LEN = %d;\n",
           (int)sizeof(((DDHeader *)0)->last_message));
    printf("    static final int RESTARTS = %d;\n",
           (int)offsetof(DDHeader, restarts));
    printf("    static final int REPLANS = %d;\n",
           (int)offsetof(DDHeader, replans));
    printf("    static final int DAMAGE_SOURCE_LEN = %d;\n",
           (int)sizeof(((DDHeader *)0)->damage_source));
    /* Pre-existing inventory bitmasks, now emitted because the feed reads them
     * to distinguish a new weapon from another shell box. */
    printf("    static final int WEAPONS_OWNED = %d;\n",
           (int)offsetof(DDHeader, weapons_owned));
    printf("    static final int KEYS = %d;\n", (int)offsetof(DDHeader, keys));

    printf("}\n");
    return 0;
}
