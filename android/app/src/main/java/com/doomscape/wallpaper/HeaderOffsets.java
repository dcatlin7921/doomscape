package com.doomscape.wallpaper;

/*
 * GENERATED FILE - DO NOT EDIT.
 *
 * Produced by src/gen_offsets.c from src/bridge.h. Every byte offset in
 * this file is derived from the same struct the engine writes, so the
 * header contract cannot drift between the two languages.
 *
 * To add a field: declare it in bridge.h, add a CHECK to offsets_check.c,
 * add an entry to OFF[] in gen_offsets.c, and rebuild. A consumer that
 * references an offset not emitted here will not compile.
 */
final class HeaderOffsets {
    private HeaderOffsets() {}

    static final int HEADER_SIZE = 4096;
    static final int MAGIC_VALUE = 0x44444F4D;
    static final int VERSION_VALUE = 4;
    static final int MAX_WIDTH = 3840;
    static final int MAX_HEIGHT = 2160;
    static final int FRAME_BYTES = 33177600;
    static final int FILE_SIZE = 33181696;
    static final int STRUCT_SIZE = 480;
    static final int MAP_LEN = 16;

    static final int MAGIC = 0;
    static final int VERSION = 4;
    static final int SEQ = 8;
    static final int WIDTH = 12;
    static final int HEIGHT = 16;
    static final int STRIDE = 20;
    static final int BOT = 24;
    static final int PAUSED = 28;
    static final int AUDIBLE = 32;
    static final int GAMESTATE = 36;
    static final int FRAME = 40;
    static final int TIC = 48;
    static final int LEVELTIME = 56;
    static final int HEALTH = 60;
    static final int X = 64;
    static final int Y = 68;
    static final int KILLS = 72;
    static final int ITEMS = 76;
    static final int SECRETS = 80;
    static final int MAP = 84;
    static final int PID = 100;
    static final int ARMOR = 168;
    static final int READY_WEAPON = 188;
    static final int DEATHS = 216;
    static final int LEVELS_COMPLETED = 220;
    static final int PIXEL_ASPECT_NUM = 116;
    static final int PIXEL_ASPECT_DEN = 120;
    static final int VIEW_WIDTH = 128;
    static final int VIEW_HEIGHT = 132;
    static final int FOV = 124;
    static final int SKILL = 336;
    static final int HAZARD_DAMAGE = 340;
    static final int SELECTED_SKILL = 344;
    static final int AUTO_SKILL = 348;
    static final int APPLIED_LEVEL_REQUEST_ID = 352;
    static final int SAVED_LEVEL_REQUEST_ID = 360;
    static final int CHECKPOINT_SOURCE = 368;
    static final int CAMPAIGN_START = 372;
    static final int COMPLETED_MAP = 388;
    static final int COMPLETED_REASON = 404;
    static final int COMPLETED_KILLS = 452;
    static final int COMPLETED_ITEMS = 456;
    static final int COMPLETED_SECRETS = 460;
    static final int COMPLETED_TOTAL_KILLS = 464;
    static final int COMPLETED_TOTAL_ITEMS = 468;
    static final int COMPLETED_TOTAL_SECRETS = 472;
    static final int HUD_LAYOUT = 136;
    static final int RENDER_FPS = 144;
    static final int RENDER_ANGLE = 152;
    static final int ANGLE = 112;

    /* Added by v1.1.0 (see PLAN_BACKLOG_II.md). */
    static final int WRITER_BEAT_MS = 228;
    static final int EPOCH = 232;
    static final int SUSPENDED = 236;
    static final int SAVE_GENERATION = 240;
    static final int LAST_SAVE_MS = 244;
    static final int PROF_TIC_US = 248;
    static final int PROF_RENDER_US = 252;
    static final int PROF_TICS = 256;
    static final int PROF_FRAMES = 260;
    static final int BOT_SEARCH_STAGE = 264;
    static final int BOT_TARGET_PRESENT = 268;
    static final int BOT_THREAT_COUNT = 272;
    static final int BOT_SEARCH_TICS = 276;
    static final int BOT_STANCE = 280;
    static final int DAMAGE_SOURCE = 320;
    static final int LAST_MESSAGE = 284;
    static final int LAST_MESSAGE_TIC = 308;
    static final int LAST_MESSAGE_LEN = 24;
    static final int RESTARTS = 312;
    static final int REPLANS = 316;
    static final int DAMAGE_SOURCE_LEN = 16;
    static final int WEAPONS_OWNED = 192;
    static final int KEYS = 196;
}
