// Copyright (C) 2026 slogonomo and Live Doom contributors
// SPDX-License-Identifier: GPL-3.0-or-later
// One native game is authoritative; desktop and screen saver consume its frames.
#include "z_zone.h"
#include "desktop_bridge.h"
#include "../../../src/bridge.h"
#include "autodoom/b_botmap.h"
#include "autodoom/b_think.h"
#include "d_event.h"
#include "d_main.h"
#include "m_random.h"
#include "d_net.h"
#include "doomstat.h"
#include "d_gi.h"
#include "d_items.h"
#include "e_inventory.h"
#include "e_player.h"
#include "e_weapons.h"
#include "g_game.h"
#include "hal/i_timer.h"
#include "i_system.h"
#include "i_video.h"
#include "in_lude.h"
#include "hu_over.h"
#include "mn_engin.h"
#include "c_io.h"
#include "c_runcmd.h"
#include "p_mobj.h"
#include "p_info.h"
#include "p_pspr.h"
#include "p_setup.h"
#include "r_draw.h"
#include "r_main.h"
#include "p_user.h"
#include "r_state.h"
#include "s_sound.h"
#include "s_sndseq.h"
#include "v_misc.h"
#include "w_wad.h"
#include "SDL.h"
#include "SDL_mixer.h"

#include <cerrno>
#include <algorithm>
#include <atomic>
#include <bitset>
#include <cinttypes>
#include <cmath>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <ctime>
#include <csignal>
#include <sstream>
#include <string>
#include <vector>
#include <fcntl.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/un.h>
#include <unistd.h>

extern int maketic;
extern bool advancedemo;
void D_ProcessEvents();
void D_DoAdvanceDemo();

namespace {

struct LevelRequest {
    uint64_t id = 0;
    skill_t skill = sk_medium;
    std::string map;
    std::string cause;
};

LevelRequest pendingLevel, appliedLevel;
uint64_t savedLevelRequestId = 0;
uint64_t latestLevelRequestId = 0;
std::string restartCause;
enum class CheckpointSource { none, slot7, previous };
CheckpointSource checkpointSource = CheckpointSource::none;

skill_t selectedSkill = sk_medium;
skill_t adaptiveSkill = sk_medium;
bool autoSkill = false;
// Adaptive play may change stance after a death or clear. Keep the user's
// fixed stance separate so disabling it does not leave an adaptive adjustment.
int fixedStance = 1;

bool levelPending() { return !pendingLevel.map.empty(); }
bool save();
bool liveCheckpointWorld();
/* The scenario seed is consumed once, after G_ReloadDefaults and before the
 * new level initializes the random streams. */
bool scenarioSeedPending = false;
unsigned int pendingScenarioSeed = 0;
uint32_t restarts = 0;

/* Declared above their use: applyPendingRestart resets these when it pins the
 * tic phase for a scenario. */
unsigned lastBotSearchStage = 0xFFFFFFFFu;
uint64_t lastBotSearchChangeTic = 0;
int lastThreatSample = -1;
uint32_t sampledThreatCount = 0;

void applyPendingRestart()
{
    if(!levelPending()) return;
    const LevelRequest request = pendingLevel;
    pendingLevel = {};
    const std::string from = gamemapname;
    /*
     * A scenario pins the tic phase before the level is built.
     *
     * WHY HERE, AND WHY gametic RATHER THAN THE FOUR SITES
     *
     * The bot branches on `gametic % N` in at least four places, and those
     * conditions are relative to engine start, not level start — so two
     * identical runs began the same level at alternating parity and diverged
     * (measured: gametic 916/1163/1410, parity 0/1/0).
     *
     * Patching those four sites would fix the four I found. Resetting gametic
     * here fixes *every* consumer of the phase, including ones nobody has
     * looked for — which matters, because the experiment that found these four
     * could not prove there were only four.
     *
     * Done at apply time rather than command time: the level is built on the
     * next active tic, so zeroing at command time would leave however many tics
     * elapsed before that as an uncontrolled offset — the same bug, smaller.
     *
     * Scoped to scenarios. A normal restart or goto keeps its phase, because a
     * player's game should not have its clock rewound by a debug tool.
     */
    if(scenarioSeedPending)
    {
        gametic = 0;
        /*
         * Reset the counters that are measured AGAINST gametic, or they become
         * nonsense the moment it moves backwards.
         *
         * bot_search_tics is computed as `gametic - lastBotSearchChangeTic` and
         * clamps to 0, so after the pin it read 0 on every sample while an
         * unpinned run read 338-411 — a defect in the instrumentation that
         * looked exactly like a defect in the bot. Found in round 28, in the
         * first readings taken on E1M8.
         *
         * This is the same shape as the v1.8.1 epoch bug, where a memset cleared
         * one field and left its neighbours holding values from a previous
         * generation. Moving any clock backwards means finding everything that
         * measures against it; listing them here is the difference between a fix
         * and a smaller bug.
         */
        lastBotSearchChangeTic = 0;
        lastBotSearchStage = 0xFFFFFFFFu;   // forces a re-stamp on the next tic
    }
    G_DeferedInitNew(request.skill, request.map.c_str());
    G_DoNewGame();
    if(!liveCheckpointWorld() || request.map != gamemapname || gameskill != request.skill) {
        fprintf(stderr, "DoomScape: level initialization failed map=%s request=%" PRIu64 "\n",
                request.map.c_str(), request.id);
        return;
    }
    ++restarts;
    restartCause = request.cause;
    if(request.id) {
        adaptiveSkill = selectedSkill;
        appliedLevel = request;
        // The request identity is committed with the resulting world in slot 7.
        // A failed write leaves the applied ID visible and normal saves retry it.
        save();
    }
    /*
     * gametic is logged because the bot's behaviour is gated on it.
     *
     * Four sites in b_think.cpp branch on `gametic % N` — a use-switch press on
     * even tics, an exit delay on `% 35`, a revive on its own interval. Those
     * conditions are relative to engine start, not to level start, so two runs
     * that begin the same level at a different gametic phase take different
     * paths even with an identical RNG seed. Recording the phase turns "the
     * scenario runner is not reproducible" into a number that can be compared
     * between runs, which is what decides whether phase is the whole story.
     */
    /*
     * The spawn position is logged because it is the only way to tell two very
     * different failures apart: a run that starts somewhere else (state was
     * inherited rather than fresh) versus a run that starts identically and
     * diverges afterwards (the decisions are non-deterministic). Sampling the
     * header a second later cannot separate them -- by then the bot has moved.
     */
    {
        const Mobj *spawn = (gamestate == GS_LEVEL && players[consoleplayer].mo)
                              ? players[consoleplayer].mo : nullptr;
        fprintf(stderr, "DoomScape: level applied %s -> %s cause=%s request=%" PRIu64 " "
                        "gametic=%d parity=%d spawn=%d,%d,%d\n",
                from.c_str(), request.map.c_str(), request.cause.c_str(),
                request.id, gametic, gametic % 2,
                spawn ? spawn->x : 0, spawn ? spawn->y : 0, spawn ? spawn->z : 0);
    }
}


void DD_NoteLevelCleared(bool diedThisLevel)
{
    if(!autoSkill || diedThisLevel) return;
    if(adaptiveSkill < sk_nightmare)
        adaptiveSkill = static_cast<skill_t>(adaptiveSkill + 1);
    if(Bot::stance() < 2) DD_SetBotStance(Bot::stance() + 1);
    fprintf(stderr, "DoomScape: level cleared without dying; next skill %d stance %d\n",
            adaptiveSkill, Bot::stance());
}

/*
 * A struggling run should back the bot off rather than keep it aggressive.
 * Called from the same place a death is observed.
 */
void DD_NotePlayerDeath()
{
    if(autoSkill && Bot::stance() > 0) DD_SetBotStance(Bot::stance() - 1);
}

bool enabled = false;
const bool desktopRequested = getenv("DOOM_DESKTOP_FRAME") != nullptr;
bool checkpointReady = false;
bool preservePreviousOnNextSave = false;
/*
 * Audio is compiled out of the Android build.
 *
 * android_jni.cpp hardcodes -nosound, which makes I_InitSound() a no-op, so the
 * mixer is never initialised, Mix_SetPostMix is never installed, DD_PostMix never
 * runs, and audioGate can never become true. The entire audio path below was
 * therefore unreachable in the shipped APK while still being compiled, still
 * writing header->audible every frame, and still documented in the header
 * contract as though it meant something.
 *
 * A dead subsystem that looks alive is worse than no subsystem: a future
 * contributor would reasonably build a mute feature on a signal that is
 * structurally always zero. It is now provably compiled out rather than
 * silently unreachable, and restoring audio means flipping this one switch and
 * re-measuring the battery profile deliberately.
 */
#define DOOMSCAPE_AUDIO 0

#if DOOMSCAPE_AUDIO
std::atomic<bool> audioGate{false};
std::atomic<uint32_t> audioPeak{0};
#else
/* Kept as constants so the header write and the consumers stay type-correct. */
const std::atomic<bool> audioGate{false};
const std::atomic<uint32_t> audioPeak{0};
#endif
bool suspended = true;


/*
 * NOTE: the epoch is deliberately NOT kept in a variable here.
 *
 * It used to be a static counter, with a comment explaining that it had to be
 * held "outside" the header so the value could climb rather than restart at 1
 * each launch. A static is per-process, so it restarted at 1 every launch
 * anyway, and the generation readers check could never change. The value now
 * comes from the frame file itself in DD_Init — the only storage that actually
 * outlives a process.
 */
bool autoplay = true;
uint32_t owner = 0, agentGeneration = 0;
uint32_t deaths = 0, levelsCompleted = 0;
bool diedThisLevel = false;
unsigned agentLifecycleTics = 0;
int agentLifecycleState = -1;
struct AgentAction {
    double move = 0, strafe = 0, turn = 0;
    int fire = 0, use = 0, run = 0, weapon = 0;
    unsigned remaining = 0;
} agentAction;

struct LifecycleWatch {
    bool ready = false, alive = false;
    int state = -1;
    int leveltime = 0;
    uint32_t restarts = 0;
    std::string map;
} lifecycle;
struct MapCompletion {
    char map[16] = {}, reason[48] = {};
    int kills = 0, items = 0, secrets = 0;
    int totalKills = 0, totalItems = 0, totalSecrets = 0;
} mapCompletion;
bool audible = false;
int listener = -1;
DDHeader *header = nullptr;
std::string socketPath;
volatile sig_atomic_t stopping = 0;
bool checkpointOnStop = true;
uint64_t lastSave = 0;
uint64_t frames = 0;
std::vector<unsigned char> convertedPixels;
uint64_t revision = 1, publishedRevision = 0;
uint32_t campaigns = 0;
std::string campaignStart;
std::string startupMap;
uint32_t replans = 0;
uint32_t stuckEvents = 0;
int deviceSuspended = -1;
uint64_t audioMutedSince = 0, audioRetryAt = 0;
bool audioMutePending = false, audioReopenWarning = false;
double controlSensitivity = 1.0;
bool controlMouselook = false;
unsigned humanRenderFPS = 35;

/*
 * The render rate the consumer asked for, kept separate from both the simulation
 * rate and humanRenderFPS. 0 means no consumer has asked yet.
 *
 * See DD_RenderFPS for the history: coupling render to presentation broke game
 * speed in v0.8.0, and removing the coupling entirely in v0.8.2 left the engine
 * rasterising 35 fps to serve a 15 fps display.
 */
unsigned consumerRenderFPS = 0;
int consumerFov = 0;
int renderLerp = FRACUNIT;
uint32_t humanQuits = 0;
bool nativeQuitPending = false;
unsigned finaleHoldTics = 0, humanFinaleTics = 0;
bool finaleButtons = false;
struct Client {
    int fd;
    std::string input, output;
    uint64_t lastActivity;
    unsigned received = 0, commands = 0;
    bool eof = false;
};
std::vector<Client> clients;
std::vector<int> heldKeys;
struct ProgressWatch {
    bool valid = false;
    const Mobj *actor = nullptr;
    std::string map;
    int time = 0, kills = 0, items = 0, secrets = 0;
    uint32_t weapons = 0, keys = 0;
    uint32_t navigationProgressEpoch = 0, traversalEpoch = 0;
    // Signed 32-bit Q16 coordinates cover exactly 512 cells per axis at
    // 128 map units per cell. Fixed storage cannot evict a loop into novelty.
    std::bitset<512 * 512> visited;
    unsigned tics = 0;
} progress;

constexpr unsigned nudgeDelay = 150 * TICRATE;
constexpr unsigned nudgeCooldownTics = 60 * TICRATE;
constexpr int64_t nudgeAreaRadius = 256 * FRACUNIT;
struct NavigationWatch {
    int32_t x = 0, y = 0;
    unsigned tics = 0, replans = 0, cooldown = 0;
} navigationWatch;

unsigned progressCell(int32_t coordinate)
{
    // Bias the signed Q16 range before dividing, including negative positions.
    return (static_cast<uint32_t>(coordinate) ^ 0x80000000U) >> 23;
}


void watchBotProgress()
{
    const player_t &player = players[consoleplayer];
    const Mobj *actor = player.mo;
    if(gamestate != GS_LEVEL || !actor || player.health <= 0 || !botMap) {
        progress.valid = false;
        return;
    }
    // Only AutoDoom owns this navigation recovery. Human/agent play and pauses
    // preserve history but neither consume nor reset its running-world deadline.
    if(owner != 0 || suspended || paused) {
        if(owner != 0) {
            navigationWatch.x = actor->x;
            navigationWatch.y = actor->y;
            navigationWatch.tics = navigationWatch.replans = 0;
        }
        // Notice a same-map restart during human/agent play even if its clock
        // has passed the old value again by the time AutoDoom regains control.
        if(progress.valid && (progress.actor != actor || progress.map != gamemapname ||
                              leveltime < progress.time)) progress.valid = false;
        if(progress.valid) progress.time = leveltime;
        return;
    }
    const bool newWorld = !progress.actor || progress.actor != actor || progress.map != gamemapname ||
                          leveltime < progress.time;
    const bool fresh = !progress.valid || newWorld;
    if(!fresh && leveltime == progress.time) return;
    uint32_t weapons = 0, keys = 0;
    for(unsigned i = 0; i < NUMWEAPONS; ++i) {
        const auto *weapon = E_WeaponForDEHNum(i);
        if(weapon && E_PlayerOwnsWeapon(&player, weapon)) weapons |= 1U << i;
    }
    static const char *keyNames[] = {ARTI_BLUECARD, ARTI_YELLOWCARD, ARTI_REDCARD,
                                   ARTI_BLUESKULL, ARTI_YELLOWSKULL, ARTI_REDSKULL};
    for(unsigned i = 0; i < 6; ++i)
        if(E_GetItemOwnedAmountName(&player, keyNames[i])) keys |= 1U << i;
    if(newWorld) {
        progress.visited.reset();
        progress.weapons = progress.keys = 0;
        ++progress.navigationProgressEpoch;
        ++progress.traversalEpoch;
    }
    const unsigned cell = progressCell(actor->y) * 512 + progressCell(actor->x);
    const bool explored = !progress.visited.test(cell);
    const bool collected = player.killcount > progress.kills || player.itemcount > progress.items ||
                           player.secretcount > progress.secrets ||
                           (weapons & ~progress.weapons) || (keys & ~progress.keys);
    progress.visited.set(cell);

    if(fresh) navigationWatch = {};
    if(navigationWatch.cooldown) --navigationWatch.cooldown;
    const int64_t dx = static_cast<int64_t>(actor->x) - navigationWatch.x;
    const int64_t dy = static_cast<int64_t>(actor->y) - navigationWatch.y;
    const bool leftArea = dx > nudgeAreaRadius || dx < -nudgeAreaRadius ||
                          dy > nudgeAreaRadius || dy < -nudgeAreaRadius;
    if(!newWorld) {
        // This serial separates distinct no-progress stalls. Novel cells,
        // pickups, and leaving the local area reset an attempt counter, but do
        // not release a marked first-edge veto.
        if(explored || collected || leftArea)
            ++progress.navigationProgressEpoch;
        if(keys & ~progress.keys)
            ++progress.traversalEpoch;
    }
    bots[consoleplayer].setNavigationProgressEpoch(progress.navigationProgressEpoch,
                                                    progress.traversalEpoch);
    if(fresh || collected || leftArea) {
        navigationWatch.x = actor->x;
        navigationWatch.y = actor->y;
        navigationWatch.tics = navigationWatch.replans = 0;
    } else if(navigationWatch.tics < nudgeDelay) {
        ++navigationWatch.tics;
    }

    bool rerouted = false;
    if(autoplay && !demoplayback && gameaction == ga_nothing && !navigationWatch.cooldown &&
       navigationWatch.tics >= nudgeDelay && navigationWatch.replans >= 2) {
        const auto result = bots[consoleplayer].tryNavigationNudge();
        if(result != Bot::NavigationNudge::Deferred) {
            rerouted = result == Bot::NavigationNudge::Rerouted;
            fprintf(stderr, "DoomScape: auto-nudge map=%s leveltime=%d after %u local replans: %s\n",
                    gamemapname, leveltime, navigationWatch.replans,
                    rerouted ? "trying alternate walkable route" : "no safe alternate route found");
            navigationWatch.cooldown = nudgeCooldownTics;
            if(rerouted) ++replans;
        }
    }

    if(fresh || explored || collected || rerouted) progress.tics = 0;
    else if(++progress.tics >= 25 * 35) {
        // Reconsider navigation only. Keep visited history so pacing through
        // familiar space cannot indefinitely postpone another recovery hint.
        // Keep the live map and the bot's decision to pursue the exit.
        bots[consoleplayer].mapInit(true);
        ++replans;
        ++stuckEvents;
        ++navigationWatch.replans;
        progress.tics = 0;
    }
    progress.valid = true;
    progress.actor = actor;
    progress.map = gamemapname;
    progress.time = leveltime;
    progress.kills = player.killcount;
    progress.items = player.itemcount;
    progress.secrets = player.secretcount;
    progress.weapons |= weapons;
    progress.keys |= keys;
}

void stopSignal(int) { stopping = 1; }
/*
 * Monotonic milliseconds for writer_beat_ms. CLOCK_MONOTONIC is deliberately
 * chosen over wall clock: the reader compares it against a freshly read clock
 * in its own process, so a wall-clock jump (NTP, timezone, user change) would
 * otherwise read as a stall or as a resurrected engine.
 */
uint32_t monotonicMs()
{
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return static_cast<uint32_t>(static_cast<uint64_t>(ts.tv_sec) * 1000u +
                                 static_cast<uint64_t>(ts.tv_nsec) / 1000000u);
}

/*
 * Seqlock around the whole exported frame: pixels plus ~60 telemetry fields.
 *
 * The reader (DoomGame.draw, readTelemetry, captureFrame; DoomTileService) reads
 * the counter, copies the payload with PLAIN loads, then re-reads the counter.
 *
 * The counters themselves are SEQ_CST, but the payload accesses between them are
 * plain, and that asymmetry is not safe on a weakly-ordered CPU. Compiling this
 * exact pattern for aarch64 shows why:
 *
 *   writer:  str x1, [x0, #64]            <- payload store, no barrier
 *            bl  __aarch64_ldadd4_acq_rel <- counter bump, acquire-release only
 *
 * An acquire-release RMW does NOT prevent an earlier plain store from being
 * observed after it, so on arm64 a reader can see the new counter value while
 * the payload stores are still in flight. On x86_64 the hardware happens not to
 * reorder store-after-store, which is why this passed every test on the
 * developer's machine. arm64 is the ABI every real user runs and it has never
 * executed on hardware, so a silent tear here would surface as an intermittent
 * wrong frame with no reproducer.
 *
 * The fix is one release fence on the writer's closing edge, which compiles to
 * `dmb ish` on aarch64 and to nothing on x86_64. The reader side is already
 * correct: it is compiled with `ldar` (load-acquire) on both counter reads, so
 * the payload loads cannot move before the opening read.
 *
 * Verified by proof/verify_seqlock.sh, which decodes the generated assembly for
 * both architectures rather than trusting the source.
 */
void beginWrite() { __atomic_add_fetch(&header->seq, 1, __ATOMIC_SEQ_CST); }

void endWrite()
{
    /*
     * Publish every payload store before the counter that announces them.
     * Without this the payload can become visible after the closing increment.
     */
    __atomic_thread_fence(__ATOMIC_RELEASE);
    __atomic_add_fetch(&header->seq, 1, __ATOMIC_SEQ_CST);
}

void postInput(const event_t &event)
{
    // The native ring has only 64 slots and silently wraps on overflow. Drain
    // after each command, preserving ordering even for a large input batch.
    D_PostEvent(&event);
    D_ProcessEvents();
}

void applyControls()
{
    // Native vanilla sensitivity 5 produces a factor of one. Raw sensitivity
    // 10 is equivalent, with a simple user multiplier and no averaging.
    mouseSensitivity_horiz = mouseSensitivity_vert = 10.0 * controlSensitivity;
    mouseSensitivity_vanilla = false;
    mouseAccel_type = ACCELTYPE_NONE;
    g_input.smooth_turning = 0;
    g_input.novert = 1;
    g_input.automlook = controlMouselook;
    default_allowmlook = allowmlook = controlMouselook;
}

bool parseKey(const std::string &line, int &key, int &down, int &character, int &repeat)
{
    std::istringstream fields(line);
    std::string name;
    character = repeat = 0;
    if(!(fields >> name >> key >> down) || name != "key") return false;
    if(!(fields >> std::ws).eof()) {
        if(!(fields >> character)) return false;
        if(!(fields >> std::ws).eof() && !(fields >> repeat)) return false;
    }
    return (fields >> std::ws).eof() && key > 0 && key < NUMKEYS &&
           (down == 0 || down == 1) && (character == 0 || (character >= 32 && character <= 126)) &&
           (repeat == 0 || repeat == 1) && (down || (!character && !repeat));
}

void releaseInput()
{
    for(int key : heldKeys) {
        event_t event = {ev_keyup, key, 0, 0, false};
        postInput(event);
    }
    heldKeys.clear();
    G_ClearKeyStates();
    std::memset(g_input.gameactions, 0, sizeof(g_input.gameactions));
    std::memset(g_input.mousebuttons, 0, sizeof(g_input.mousebuttons));
    std::memset(g_input.joyaxes, 0, sizeof(g_input.joyaxes));
    g_input.mousex = g_input.mousey = 0;
    g_input.sendpause = false;
    g_input.dclicks = g_input.dclicks2 = 0;
    g_input.dclicktime = g_input.dclicktime2 = 0;
    g_input.dclickstate = g_input.dclickstate2 = false;
    g_input.turnheld = 0;
}

void clearAgentAction() { agentAction = AgentAction{}; }

void observeLifecycle()
{
    const bool alive = players[consoleplayer].health > 0;
    const char *map = gamemapname;
    const bool newLevel = gamestate == GS_LEVEL &&
                          (map != lifecycle.map || leveltime < lifecycle.leveltime);
    if(gamestate != lifecycle.state || newLevel)
        lastThreatSample = -1;
    if(lifecycle.ready && lifecycle.state == GS_LEVEL) {
        const bool levelOrExitState = gamestate == GS_LEVEL ||
                gamestate == GS_INTERMISSION || gamestate == GS_FINALE;
        if(levelOrExitState && lifecycle.alive && !alive) {
            ++deaths;
            diedThisLevel = true;
            clearAgentAction();
            DD_NotePlayerDeath();
        }
        if(gamestate == GS_INTERMISSION || gamestate == GS_FINALE) {
            ++levelsCompleted;
            const player_t &player = players[consoleplayer];
            const char *reason = owner == 0 && autoplay && bots[consoleplayer].active
                ? bots[consoleplayer].goalExitReason() : nullptr;
            if(!reason || !*reason)
                reason = gamestate == GS_INTERMISSION && wminfo.gotosecret ? "Secret exit" : "Level exit";
            std::snprintf(mapCompletion.map, sizeof(mapCompletion.map), "%s", lifecycle.map.c_str());
            std::snprintf(mapCompletion.reason, sizeof(mapCompletion.reason), "%s", reason);
            mapCompletion.kills = player.killcount;
            mapCompletion.items = player.itemcount;
            mapCompletion.secrets = player.secretcount;
            mapCompletion.totalKills = totalkills;
            mapCompletion.totalItems = totalitems;
            mapCompletion.totalSecrets = totalsecret;
            fprintf(stderr, "DoomScape: map completed %s, kills %d/%d, items %d/%d, secrets %d/%d: %s\n",
                    mapCompletion.map, mapCompletion.kills, mapCompletion.totalKills,
                    mapCompletion.items, mapCompletion.totalItems,
                    mapCompletion.secrets, mapCompletion.totalSecrets, mapCompletion.reason);
            clearAgentAction();
            DD_NoteLevelCleared(diedThisLevel);
            diedThisLevel = false;
        } else if(newLevel) {
            // A death reload or Restart on the same map carries its death marker.
            if(map != lifecycle.map || (restarts != lifecycle.restarts && restartCause != "restart"))
                diedThisLevel = false;
        }
    }
    lifecycle.ready = true;
    lifecycle.state = gamestate;
    lifecycle.alive = alive;
    lifecycle.leveltime = leveltime;
    lifecycle.restarts = restarts;
    lifecycle.map = map;
}

void setOwner(uint32_t next, uint32_t generation)
{
    if(owner == next && agentGeneration == generation) return;
    releaseInput();
    clearAgentAction();
    owner = next;
    agentGeneration = generation;
    agentLifecycleState = gamestate;
    agentLifecycleTics = 0;
    autoplay = owner != 2;
    if(autoplay) {
        MN_ClearMenus();
        Console.current_height = Console.current_target = Console.prev_height = 0;
        if(owner == 0 && botMap && players[consoleplayer].mo) bots[consoleplayer].mapInit();
    }
}

bool parseOwner(const std::string &line, uint32_t &next, uint32_t &generation)
{
    std::istringstream fields(line);
    std::string name;
    long long parsedOwner, parsedGeneration;
    if(!(fields >> name >> parsedOwner >> parsedGeneration) || name != "owner" ||
       !(fields >> std::ws).eof() || parsedOwner < 0 || parsedOwner > 2 ||
       parsedGeneration < 0 || static_cast<unsigned long long>(parsedGeneration) > UINT32_MAX)
        return false;
    next = static_cast<uint32_t>(parsedOwner);
    generation = static_cast<uint32_t>(parsedGeneration);
    return true;
}

bool parseAction(const std::string &line, uint32_t &generation, AgentAction &action)
{
    std::istringstream fields(line);
    std::string name;
    long long parsedGeneration;
    int hold = 500;
    if(!(fields >> name >> parsedGeneration >> action.move >> action.strafe >> action.turn >>
         action.fire >> action.use >> action.run >> action.weapon) || name != "action") return false;
    if(!(fields >> std::ws).eof() && !(fields >> hold)) return false;
    if(!(fields >> std::ws).eof() || parsedGeneration < 0 ||
       static_cast<unsigned long long>(parsedGeneration) > UINT32_MAX ||
       !std::isfinite(action.move) || !std::isfinite(action.strafe) || !std::isfinite(action.turn) ||
       std::abs(action.move) > 1 || std::abs(action.strafe) > 1 || std::abs(action.turn) > 45 ||
       (action.fire != 0 && action.fire != 1) || (action.use != 0 && action.use != 1) ||
       (action.run != 0 && action.run != 1) || action.weapon < 0 || action.weapon > 9 ||
       hold < 1 || hold > 1000) return false;
    generation = static_cast<uint32_t>(parsedGeneration);
    action.remaining = (hold * 35 + 999) / 1000;
    return true;
}

std::string savePath()
{
    char path[4096];
    G_SaveGameName(path, sizeof(path), 7);
    return path;
}

bool validMapLabel(const std::string &map)
{
    if(GameModeInfo->flags & GIF_MAPXY)
        return map.size() == 5 && map.compare(0, 3, "MAP") == 0 &&
               map[3] >= '0' && map[3] <= '9' && map[4] >= '0' && map[4] <= '9';
    return map.size() == 4 && map[0] == 'E' && map[2] == 'M' &&
           map[1] >= '1' && map[1] <= '9' && map[3] >= '1' && map[3] <= '9';
}

bool hasMap(const std::string &map)
{
    const int lump = wGlobalDir.checkNumForName(map.c_str());
    return lump >= 0 && P_CheckLevel(&wGlobalDir, lump) != LEVEL_FORMAT_INVALID;
}

const std::string &freshCampaignStart()
{
    return campaignStart.empty() ? startupMap : campaignStart;
}

void writeSelectedConfig()
{
    header->selected_skill = static_cast<uint32_t>(selectedSkill);
    header->auto_skill = autoSkill;
    snprintf(header->campaign_start, sizeof(header->campaign_start), "%s", freshCampaignStart().c_str());
}

const char *publishSelectedConfig()
{
    beginWrite();
    writeSelectedConfig();
    endWrite();
    return "OK\n";
}

bool liveCheckpointWorld()
{
    return gamestate == GS_LEVEL && players[consoleplayer].mo &&
           usergame && !demoplayback && !advancedemo && gameaction != ga_playdemo;
}

bool save()
{
    if(!checkpointReady || !liveCheckpointWorld()) return false;
    const uint64_t requestId = appliedLevel.id ? appliedLevel.id : savedLevelRequestId;
    char description[24] = "Ambient Doom";
    if(requestId)
        snprintf(description, sizeof(description), "DSREQ %016" PRIx64, requestId);
    // The native serializer works while simulation is suspended. Write a
    // sibling file and rename it so an interrupted checkpoint keeps the old one.
    const bool ok = G_SaveGameImmediate(7, description, preservePreviousOnNextSave);
    if(ok) {
        preservePreviousOnNextSave = false;
        if(savedLevelRequestId != requestId) ++revision;
        savedLevelRequestId = requestId;
        lastSave = SDL_GetTicks64();
    }
    if(ok && header)
    {
        /*
         * Publish that a save landed.
         *
         * Two independent cadences write checkpoints in this process: the timer
         * below and Java's request on memory pressure. Neither could confirm the
         * other's save, so a user-facing "saved" indication was unverifiable and
         * a failure would only surface on the next restore — the worst possible
         * time. The generation is bumped only on success, so a stale value means
         * the save did not happen.
         */
        beginWrite();
        ++header->save_generation;
        header->last_save_ms = monotonicMs();
        endWrite();
    }
    return ok;
}

void recordCheckpointLoad(CheckpointSource source, const char *description)
{
    checkpointSource = source;
    appliedLevel = {};
    savedLevelRequestId = 0;
    // This title is read from the validated slot 7 payload. Legacy titles load
    // with no request proof and subsequent saves retain their ordinary format.
    const std::string title(description);
    if(title.size() == 22 && title.compare(0, 6, "DSREQ ") == 0 &&
       title.find_first_not_of("0123456789abcdef", 6) == std::string::npos) {
        const uint64_t id = strtoull(title.c_str() + 6, nullptr, 16);
        if(id <= INT64_MAX)
            savedLevelRequestId = id;
    }
    latestLevelRequestId = std::max(latestLevelRequestId, savedLevelRequestId);
    adaptiveSkill = autoSkill ? std::max(selectedSkill, gameskill) : selectedSkill;
}

static const char *checkpointSourceName(CheckpointSource source)
{
    switch(source) {
        case CheckpointSource::slot7: return "slot7";
        case CheckpointSource::previous: return "slot7.prev";
        default: return "fresh";
    }
}

/* Old DoomScape checkpoints may contain the extra player slot enabled by
 * the former -bots 1 launch argument. Finish loading the entire save first,
 * then remove those player bodies through the engine's normal lifecycle.
 * Mobj::remove unlinks spatial lists and clears outgoing mobj refs; sound
 * sequences use an uncounted origin pointer, so kill them before removing. */
static void normalizeSinglePlayerCheckpoint()
{
    for(int i = 1; i < MAXPLAYERS; ++i) {
        bots[i].active = false;
        if(!playeringame[i]) continue;

        Mobj *actor = players[i].mo;
        playeringame[i] = false;
        P_SetPlayerAttacker(&players[i], nullptr);
        if(actor) {
            S_KillSequence(actor);
            actor->health = 0;
            actor->flags &= ~(MF_SPECIAL | MF_SOLID | MF_SHOOTABLE | MF_COUNTKILL);
            if(!actor->isRemoved()) actor->remove();
            actor->flags |= MF_NOSECTOR | MF_NOBLOCKMAP;
            actor->flags2 |= MF2_DONTDRAW;
            actor->player = nullptr;
        }
        players[i].mo = nullptr;
        players[i].health = 0;
    }

    GameType = gt_single;
    netgame = false;
    deathmatch = false;
}

/* Apply each candidate through the engine's actual load path. CRC/layout
 * validation alone is not a recovery: the game must finish constructing the
 * saved world before it is accepted. Keep the current generation first, then
 * try the retained predecessor. */
static CheckpointSource restoreCheckpoint()
{
    const std::string current = savePath();
    const std::string previous = current + ".prev";
    const char *paths[] = { current.c_str(), previous.c_str() };
    const CheckpointSource sources[] = {
        CheckpointSource::slot7, CheckpointSource::previous
    };
    for(size_t i = 0; i < 2; ++i) {
        if(access(paths[i], R_OK) != 0) continue;
        G_LoadGame(paths[i], 7, false);
        char description[25] = {};
        if(G_ApplyPendingLoadGame(description)) {
            normalizeSinglePlayerCheckpoint();
            if(liveCheckpointWorld()) {
                recordCheckpointLoad(sources[i], description);
                return sources[i];
            }
        }
        fprintf(stderr, "DoomScape: checkpoint candidate rejected source=%s\n",
                checkpointSourceName(sources[i]));
    }
    return CheckpointSource::none;
}

// A demo is a level-shaped replay: GS_LEVEL alone does not mean playable.
// Recover on the main thread, including while paused, before any save attempt.
void recoverAmbientWorld()
{
    if(!enabled || (!demoplayback && !advancedemo &&
       gamestate != GS_DEMOSCREEN && gamestate != GS_CONSOLE)) return;
    // Respect a genuine new game or load chosen by the human on this event.
    // These native actions will establish a real world on the next game tic.
    if(gameaction == ga_newgame || gameaction == ga_loadgame || gameaction == ga_loadlevel) return;
    releaseInput();
    clearAgentAction();
    MN_ClearMenus();
    Console.current_height = Console.current_target = Console.prev_height = 0;
    timingdemo = fastdemo = singletics = false;
    singledemo = false;
    if(demoplayback && !demorecording) G_CheckDemoStatus();
    advancedemo = false;
    G_ReloadDefaults();
    const CheckpointSource source = restoreCheckpoint();
    const bool restored = source != CheckpointSource::none;
    preservePreviousOnNextSave = source == CheckpointSource::previous;
    if(!restored) {
        // Names were taken from the initial real world or validated campaign
        // command, never from the demo which may have replaced gamemapname.
        G_ReloadDefaults();
        recordCheckpointLoad(CheckpointSource::none, "");
        adaptiveSkill = selectedSkill;
        G_DeferedInitNew(selectedSkill, freshCampaignStart().c_str());
        G_DoNewGame();
    }
    diedThisLevel = false;
    fprintf(stderr, "DoomScape: checkpoint recovery source=%s map=%s skill=%d\n",
            checkpointSourceName(source), gamemapname, static_cast<int>(gameskill));
    applyControls();
    lifecycle.ready = false;
    progress.valid = false;
    agentLifecycleState = gamestate;
    agentLifecycleTics = 0;
    if(botMap && players[consoleplayer].mo) bots[consoleplayer].mapInit();
    ++revision;
}

void cleanup()
{
    for(auto &client : clients) close(client.fd);
    clients.clear();
    if(listener >= 0) close(listener);
    listener = -1;
    if(!socketPath.empty()) unlink(socketPath.c_str());
    if(header) {
        beginWrite();
        header->pid = 0;
        endWrite();
        munmap(header, DD_FILE_SIZE);
        header = nullptr;
    }
}

// Retain mixer/decoder state, but release the physical stream while quiet.
// Main-thread only: never close/reopen from the postmix callback.
void serviceAudioDevice(uint64_t now)
{
#if !DOOMSCAPE_AUDIO
    /* Compiled out. See the DOOMSCAPE_AUDIO note above. */
    (void)now;
    return;
#else
    const bool wanted = audible && !suspended;
    if(!Mix_QuerySpec(nullptr, nullptr, nullptr)) {
        audioGate.store(false, std::memory_order_release);
        audioPeak.store(0, std::memory_order_relaxed);
        return;
    }
    bool detached = Mix_LiveDoomDeviceSuspended() != 0;
    if(!wanted) {
        if(!audioMutePending) {
            audioMutePending = true;
            audioMutedSince = now;
        }
        if(!detached && now - audioMutedSince >= 1500) {
            audioGate.store(false, std::memory_order_release);
            S_StopSounds(true);
            if(Mix_LiveDoomSuspendDevice(1) == 0) {
                detached = true;
                deviceSuspended = -1;
                fprintf(stderr, "Live Doom audio device released while inaudible\n");
            }
        }
    } else {
        audioMutePending = false;
        if(detached && now >= audioRetryAt) {
            // Open paused: discard transient sounds before a callback can
            // resume, then reapply the actual game suspension below.
            Mix_PauseAudio(1);
            S_StopSounds(true);
            if(Mix_LiveDoomSuspendDevice(0) == 0) {
                detached = false;
                deviceSuspended = -1;
                audioRetryAt = 0;
                audioReopenWarning = false;
                fprintf(stderr, "Live Doom audio device resumed\n");
            } else {
                audioRetryAt = now + 2000;
                if(!audioReopenWarning) {
                    fprintf(stderr, "Live Doom audio device unavailable; retrying: %s\n", SDL_GetError());
                    audioReopenWarning = true;
                }
            }
        }
    }
    audioGate.store(wanted && !detached, std::memory_order_release);
    if(!wanted || detached) audioPeak.store(0, std::memory_order_relaxed);
    const int pauseDevice = suspended || detached;
    if(deviceSuspended != pauseDevice) {
        Mix_PauseAudio(pauseDevice);
        deviceSuspended = pauseDevice;
    }
#endif /* DOOMSCAPE_AUDIO */
}

void applyMode()
{
    /*
     * `paused` is a plain boolean. It used to be written as `suspended ? 2 : 0`,
     * a tri-state that every consumer decoded as a boolean — and the values 2
     * and 0 happened to both be truthy/falsy in the right direction, so the
     * encoding was invisible until the stats ledger refused to accrue while the
     * settings screen was open (when the engine is suspended).
     *
     * The distinction the tri-state was reaching for now has its own header
     * field, `suspended`, written in DD_Export.
     */
    paused = suspended ? 1 : 0;
    bots[consoleplayer].active = owner == 0;
    // Native volume sliders remain authoritative. The final gate silences
    // the short quiet grace; long silence freezes music without restarting it.
    serviceAudioDevice(SDL_GetTicks64());
}

const char *damageHistoryReply();

const char *queueIdentifiedLevel(const std::string &line)
{
    std::istringstream message(line);
    std::string commandName, idText, epochText, cause, map, extra;
    int skill;
    if(!(message >> commandName >> idText >> epochText >> skill >> cause >> map) || message >> extra ||
       idText.find_first_not_of("0123456789") != std::string::npos ||
       epochText.find_first_not_of("0123456789") != std::string::npos ||
       (cause != "restart" && cause != "goto") || skill < sk_baby || skill > sk_nightmare)
        return "ERR malformed level request\n";
    const uint64_t id = strtoull(idText.c_str(), nullptr, 10);
    if(!id || id > INT64_MAX) return "ERR malformed level request\n";
    if(!header || strtoull(epochText.c_str(), nullptr, 10) != header->epoch)
        return "ERR engine epoch changed\n";
    if(id < latestLevelRequestId) return "ERR level request superseded\n";
    for(const LevelRequest *known : {&pendingLevel, &appliedLevel}) {
        if(known->id != id) continue;
        if(known->skill != skill || known->cause != cause || known->map != map)
            return "ERR level request ID reused\n";
        if(known == &appliedLevel && savedLevelRequestId != id)
            save();
        return "OK\n";
    }
    if(id == savedLevelRequestId) return "OK\n";
    if(!validMapLabel(map)) return "ERR invalid map\n";
    if(!hasMap(map)) return "ERR map missing\n";
    // A restart carries the map seen when requested. On replay another map may
    // have loaded before suspension, or the engine may have recovered a predecessor.
    scenarioSeedPending = false;
    pendingLevel = {id, static_cast<skill_t>(skill), map, cause};
    latestLevelRequestId = id;
    return "OK\n";
}

const char *command(const std::string &line)
{
    int value, key, character, repeat, width, height;
    double dx, dy, sensitivity;
    unsigned int scenSeed = 0;
    char scenMap[16] = {0};
    int scenSkill = 0;
    char tail;
    uint32_t nextOwner, generation;
    AgentAction nextAction;
    if(line.compare(0, 9, "campaign ") == 0) {
        const std::string map = line.substr(9);
        if(map == "none") campaignStart.clear();
        else {
            if(!validMapLabel(map)) return "ERR invalid campaign start\n";
            if(!hasMap(map)) return "ERR campaign start map missing\n";
            campaignStart = map;
        }
        return publishSelectedConfig();
    } else if(sscanf(line.c_str(), "pause %d %c", &value, &tail) == 1 && (value == 0 || value == 1)) {
        const bool wasSuspended = suspended;
        suspended = value;
        if(suspended) {
            releaseInput();
            clearAgentAction();
            /*
             * Checkpoint on the way into suspension.
             *
             * The periodic timer skips a suspended engine (see DD_RunMaintenance), so
             * this is what keeps the guarantee that a paused world is saved: the
             * last checkpoint is at most the age of the decision to pause,
             * rather than up to thirty seconds of unsaved play. Once, on the
             * transition — a pause command that arrives while already suspended
             * must not write again, or the saving this avoids would come back
             * through a different door.
             */
            if(!wasSuspended && !stopping) {
                save();
                lastSave = SDL_GetTicks64();
            }
        }
    } else if(parseOwner(line, nextOwner, generation)) {
        setOwner(nextOwner, generation);
    } else if(parseAction(line, generation, nextAction)) {
        if(owner != 1) return "ERR agent control inactive\n";
        if(generation != agentGeneration) return "ERR agent generation mismatch\n";
        // A lease survives a pause, but no action received during suspension
        // may become latent movement when the desktop later resumes.
        if(suspended || nativeQuitPending || gamestate != GS_LEVEL ||
           !players[consoleplayer].mo || players[consoleplayer].health <= 0)
            clearAgentAction();
        else
            agentAction = nextAction;
        return "OK\n";
    } else if(sscanf(line.c_str(), "bot %d %c", &value, &tail) == 1 && (value == 0 || value == 1)) {
        setOwner(value ? 0 : 2, 0);
#if !DOOMSCAPE_AUDIO
    } else if(sscanf(line.c_str(), "audio %d %c", &value, &tail) == 1 && (value == 0 || value == 1)) {
        /*
         * Audio is compiled out of this build (-nosound makes the mixer path
         * unreachable). Say so rather than accepting the command and setting a
         * flag that can never have an effect — a caller that believes audio is
         * now on is worse off than one that is told it cannot be.
         */
        return "ERR audio is not built into this APK\n";
#else
    } else if(sscanf(line.c_str(), "audio %d %c", &value, &tail) == 1 && (value == 0 || value == 1)) {
        audible = value;
#endif /* DOOMSCAPE_AUDIO */
    } else if(parseKey(line, key, value, character, repeat)) {
        if(autoplay || suspended || nativeQuitPending) return "ERR human control inactive\n";
        event_t event = {value ? ev_keydown : ev_keyup, key, 0, 0, !!repeat};
        postInput(event);
        if(character) {
            event_t text = {ev_text, character, 0, 0, !!repeat};
            postInput(text);
        }
        if(value) {
            if(std::find(heldKeys.begin(), heldKeys.end(), key) == heldKeys.end())
                heldKeys.push_back(key);
        } else {
            heldKeys.erase(std::remove(heldKeys.begin(), heldKeys.end(), key), heldKeys.end());
        }
    } else if(sscanf(line.c_str(), "text %d %c", &character, &tail) == 1 &&
              character >= 32 && character <= 126) {
        if(autoplay || suspended || nativeQuitPending) return "ERR human control inactive\n";
        event_t event = {ev_text, character, 0, 0, false};
        postInput(event);
    } else if(sscanf(line.c_str(), "mouse %lf %lf %c", &dx, &dy, &tail) == 2 &&
              std::isfinite(dx) && std::isfinite(dy) && std::abs(dx) <= 16384 && std::abs(dy) <= 16384) {
        if(autoplay || suspended || nativeQuitPending) return "ERR human control inactive\n";
        event_t event = {ev_mouse, 0, dx, -dy, false};
        postInput(event);
    } else if(sscanf(line.c_str(), "controls %lf %d %c", &sensitivity, &value, &tail) == 2 &&
              std::isfinite(sensitivity) && sensitivity >= 0.1 && sensitivity <= 4.0 &&
              (value == 0 || value == 1)) {
        controlSensitivity = sensitivity;
        controlMouselook = value;
        applyControls();
    } else if(line == "game-settings") {
        static char reply[64];
        snprintf(reply, sizeof(reply), "OK %d %d %d\n", video.width, video.height, realtic_clock_rate);
        return reply;
    } else if(sscanf(line.c_str(), "bot-speed %d %c", &value, &tail) == 1 &&
              value >= 25 && value <= 100 && value % 5 == 0) {
        realtic_clock_rate = value;
    } else if(sscanf(line.c_str(), "render %d %c", &value, &tail) == 1 && value >= 5 && value <= 120) {
        /*
         * A render-only cap, applied under autoplay too.
         *
         * This command used to be inert unless a human was playing, which is why
         * the engine kept producing 35 frames a second for a display showing 15.
         * It now sets the render deadline's rate while leaving the simulation
         * deadline untouched at 35 tics — so the frame-rate setting affects how
         * much work the engine does, and still cannot affect how fast the bot
         * plays.
         *
         * Bounded by DD_RenderFPS, which never exceeds the natural rate: asking
         * for 120 means "every frame the engine can make", not an attempt at 120.
         */
        consumerRenderFPS = static_cast<unsigned>(value);
        if(!autoplay)
            humanRenderFPS = static_cast<unsigned>(value);
    } else if(line == "release") {
        releaseInput();
        clearAgentAction();
    } else if(line == "save") {
        if(!liveCheckpointWorld())
            return "ERR no live level to save\n";
        return save() ? "OK\n" : "ERR checkpoint write failed\n";
    } else if(line == "load") {
        const auto path = savePath();
        if(access(path.c_str(), R_OK) != 0) return "ERR checkpoint missing\n";
        releaseInput();
        clearAgentAction();
        G_LoadGame(path.c_str(), 7, true);
        char description[25] = {};
        if(!G_ApplyPendingLoadGame(description))
            return "ERR native checkpoint rejected\n";
        normalizeSinglePlayerCheckpoint();
        // Process the native load action without advancing the clock or world.
        if(gamestate != GS_LEVEL || !players[consoleplayer].mo)
            return "ERR native checkpoint rejected\n";
        applyControls();
        recordCheckpointLoad(CheckpointSource::slot7, description);
        diedThisLevel = false;
        // Restoring a checkpoint is not a new death/completion event.
        lifecycle.ready = false;
        progress.valid = false;
        if(botMap && players[consoleplayer].mo) bots[consoleplayer].mapInit();
    } else if(line.compare(0, 6, "level ") == 0) {
        return queueIdentifiedLevel(line);
    } else if(line == "restart" || line.compare(0, 5, "goto ") == 0) {
        // Keep the desktop control commands available. Android sends IDs.
        if(pendingLevel.id) return "ERR identified level request queued\n";
        const bool restart = line == "restart";
        if(restart && !liveCheckpointWorld()) return "ERR no live level to restart\n";
        const std::string map = restart ? gamemapname : line.substr(5);
        if(!validMapLabel(map)) return "ERR invalid map\n";
        if(!hasMap(map)) return "ERR map missing\n";
        scenarioSeedPending = false;
        pendingLevel = {0, selectedSkill, map, restart ? "restart" : "goto"};
        return "QUEUED\n";
    } else if(line == "replan") {
        if(!autoplay || gamestate != GS_LEVEL || !players[consoleplayer].mo ||
           players[consoleplayer].health <= 0 || !botMap)
            return "ERR no live bot navigation\n";
        bots[consoleplayer].mapInit(true);
        progress.tics = 0;
        /*
         * Count the user's nudge in the same counter as the bot's own recovery.
         *
         * The counter was only incremented by the stuck ladder, so a nudge
         * replied OK while the number stayed put — which made the UI's
         * confirmation check report "did not reach the engine" for a command
         * that had worked perfectly. Two writers, one counter, both incrementing:
         * the point of the counter is "how many times has navigation been
         * re-planned", not "how many times did the bot get stuck".
         */
        ++replans;
    } else if(sscanf(line.c_str(), "video %d %d %c", &width, &height, &tail) == 2) {
        if(width < 320 || height < 200 || width > DD_MAX_WIDTH || height > DD_MAX_HEIGHT)
            return "ERR video dimensions out of range\n";
        // Native mode reset rebuilds projection, buffers and HUD geometry. It
        // does not tick, replace the game world or touch the audio device.
        if(video.width != width || video.height != height) {
            char mode[48];
            snprintf(mode, sizeof(mode), "%dx%dw", width, height);
            efree(i_videomode);
            i_videomode = estrdup(mode);
            efree(i_default_videomode);
            i_default_videomode = estrdup(mode);
            I_SetMode();
            if(consumerFov)
                R_SetFOV(consumerFov);
        }
    } else if(sscanf(line.c_str(), "fov %d %c", &value, &tail) == 1 &&
              value >= 60 && value <= 120) {
        consumerFov = value;
        R_SetFOV(consumerFov);
    } else if(line == "damagehistory") {
        return damageHistoryReply();
    } else if(line == "maps") {
        /*
         * Enumerate the level lumps the loaded WAD actually contains.
         *
         * The settings screen used to offer a hardcoded list of 16 labels, and
         * its own comment admitted the list "only has to be plausible, not
         * authoritative". Offering a map that does not exist means the user's
         * choice is silently ignored — the command replies ERR and the engine
         * keeps its previous start — which is exactly the invisible-failure
         * class the v1.2.0 truth work set out to remove.
         *
         * The reply is a single line so the socket's fixed read buffer can hold
         * it: "OK maps E1M1 E1M2 ...". Empty when the WAD has no recognisable
         * levels, which the caller treats as "fall back to the static list".
         */
        std::string out = "OK maps";
        /* Episode maps: E1M1..E9M9, in the order a player would expect. */
        for(int e = 1; e <= 9; ++e)
        {
            for(int m = 1; m <= 9; ++m)
            {
                char label[8];
                snprintf(label, sizeof(label), "E%dM%d", e, m);
                const int lump = wGlobalDir.checkNumForName(label);
                if(lump >= 0 && P_CheckLevel(&wGlobalDir, lump) != LEVEL_FORMAT_INVALID)
                {
                    out += ' ';
                    out += label;
                }
            }
        }
        /* Doom 2 style maps: MAP01..MAP32. */
        for(int n = 1; n <= 32; ++n)
        {
            char label[8];
            snprintf(label, sizeof(label), "MAP%02d", n);
            const int lump = wGlobalDir.checkNumForName(label);
            if(lump >= 0 && P_CheckLevel(&wGlobalDir, lump) != LEVEL_FORMAT_INVALID)
            {
                out += ' ';
                out += label;
            }
        }
        out += '\n';
        /*
         * Returned from function-local static storage because the caller copies
         * the pointer immediately (client.output += command(line)) and the
         * reply is data rather than a fixed acknowledgement string.
         */
        static std::string mapsReply;
        mapsReply = out;
        return mapsReply.c_str();
    } else if(sscanf(line.c_str(), "skill %d %c", &value, &tail) == 1 &&
              value >= sk_baby && value <= sk_nightmare) {
        if(selectedSkill != value)
            adaptiveSkill = selectedSkill = static_cast<skill_t>(value);
        return publishSelectedConfig();
    } else if(sscanf(line.c_str(), "auto-skill %d %c", &value, &tail) == 1 &&
              (value == 0 || value == 1)) {
        if(autoSkill != (value != 0)) {
            adaptiveSkill = selectedSkill;
            if(value) fixedStance = Bot::stance();
            else DD_SetBotStance(fixedStance);
            autoSkill = value != 0;
        }
        return publishSelectedConfig();
    } else if(line == "bot-goal") {
        static char reply[16];
        std::snprintf(reply, sizeof(reply), "OK %d\n", static_cast<int>(bots[consoleplayer].goalPolicy()));
        return reply;
    } else if(line.compare(0, 9, "bot-goal ") == 0) {
        if(sscanf(line.c_str(), "bot-goal %d %c", &value, &tail) != 1 ||
           value < static_cast<int>(Bot::GoalPolicy::Balanced) ||
           value > static_cast<int>(Bot::GoalPolicy::ReachExit))
            return "ERR invalid bot goal\n";
        bots[consoleplayer].setGoalPolicy(static_cast<Bot::GoalPolicy>(value));
        return "OK\n";
    } else if(sscanf(line.c_str(), "stance %d %c", &value, &tail) == 1 &&
              value >= 0 && value <= 2) {
        /*
         * Combat stance: 0 Scavenger, 1 Soldier, 2 Berserker.
         *
         * This adjusts weapon-change hysteresis around the bot's own tuned
         * values rather than introducing a personality system. A wallpaper
         * viewer has no input, so letting the BOT shift its own stance as a run
         * proves itself is the cheapest way to make the same level watchable
         * twice.
         */
        DD_SetBotStance(value);
    } else if(line == "bot-state") {
        /*
         * One line describing what the bot is working with.
         *
         * NARROW INSTRUMENTATION, for v1.8.8. That release is a list of bot
         * defects — stale paths, hazard costs, ammo checks, target selection,
         * difficulty, shoot-only exits — and its gate requires "focused
         * scenarios pass for each bug, including any narrow instrumentation
         * needed to prove the fixes".
         *
         * Proving any of them starts with being able to see the decision inputs
         * at the moment of the defect. The wallpaper already exports these
         * values, but only at 1 Hz, only into a binary header, and only for an
         * engine that is running; this prints them on demand, into the engine
         * log the app already captures, so a scenario can be a command and a
         * grep rather than a bespoke harness.
         *
         * Reports already-computed values. Requesting the snapshot does not
         * run any bot logic or change its state.
         */
        if(!header)
            return "ERR no frame header\n";
        const Bot *bot = owner == 0 && autoplay && botMap ? &bots[consoleplayer] : nullptr;
        fprintf(stderr,
                "DoomScape: bot-state map=%s stage=%u target=%u threats=%u "
                "searchTics=%u stance=%u replans=%u restarts=%u stuck=%u "
                "weapon=%d owned=%u ammo=%d/%d/%d/%d "
                "epoch=%u tic=%llu movement=%s ranged=%d\n",
                gamemapname ? gamemapname : "?",
                (unsigned)header->bot_search_stage,
                (unsigned)header->bot_target_present,
                (unsigned)header->bot_threat_count,
                (unsigned)header->bot_search_tics,
                (unsigned)header->bot_stance,
                (unsigned)header->replans,
                (unsigned)header->restarts,
                (unsigned)header->bot_stuck,
                /*
                 * Weapon and ammunition, for the "ammo checks" defect.
                 *
                 * Included because it is one of the six named themes and the
                 * data is already in the header, so a scenario can read it
                 * without a new field. Deliberately NOT included: anything for
                 * the other themes that is not already exported. Adding six
                 * speculative fields at once is how instrumentation becomes
                 * guesswork; each defect earns its own field once reproduced.
                 */
                (int)header->ready_weapon,
                (unsigned)header->weapons_owned,
                (int)header->ammo[0], (int)header->ammo[1],
                (int)header->ammo[2], (int)header->ammo[3],
                (unsigned)header->epoch,
                (unsigned long long)header->tic,
                bot ? bot->movementState() : "inactive",
                bot ? bot->rangedThreats() : -1);
        return "OK\n";
    } else if(sscanf(line.c_str(), "scenario %u %15s %d %c",
                     &scenSeed, scenMap, &scenSkill, &tail) == 3) {
        /*
         * Fixed-seed scenario runner.
         *
         * WHY THIS EXISTS, AND WHY IT IS HERE RATHER THAN IN v1.9.0
         *
         * v1.8.8 is a list of suspected bot defects, and its gate requires
         * "focused scenarios pass for each bug". A scenario that cannot be
         * repeated proves nothing: two runs of the same bot defect differ by
         * whatever the RNG did differently, so a fix cannot be distinguished
         * from luck. Deterministic scenarios were scheduled for v1.9.0, which
         * makes v1.8.8's gate unmeetable as ordered. This pulls forward the one
         * piece that unblocks it.
         *
         * G_DoNewGame reloads defaults, which calls G_ScrambleRand and replaces
         * rngseed. Queue the requested value here; the one-shot handoff restores
         * it immediately after those defaults, before G_InitNew calls
         * M_ClearRandom to initialize every RNG stream. This keeps the ordinary
         * startup and checkpoint paths unchanged when no scenario is pending.
         *
         * Validation is the campaign command's, unchanged, so a scenario cannot
         * name a map the loaded WAD does not have.
         */
        const std::string label = scenMap;
        if(pendingLevel.id) return "ERR identified level request queued\n";
        if(!validMapLabel(label)) return "ERR invalid map\n";
        if(scenSkill < sk_baby || scenSkill > sk_nightmare) return "ERR invalid skill\n";
        if(!hasMap(label)) return "ERR map missing\n";
        pendingScenarioSeed = scenSeed;
        scenarioSeedPending = true;
        pendingLevel = {0, static_cast<skill_t>(scenSkill), label,
                        "scenario " + std::to_string(scenSeed)};
        fprintf(stderr, "DoomScape: scenario seed=%u map=%s skill=%d (queued for the "
                        "next active-tic restart)\n", scenSeed, label.c_str(), scenSkill);
        return "QUEUED\n";
    } else if(line == "quit") {
        stopping = 1;
    } else if(line == "quit-nosave") {
        checkpointOnStop = false;
        stopping = 1;
    } else return "ERR unknown or malformed command\n";
    ++revision;
    applyMode();
    return "OK\n";
}

}   /* end anonymous namespace */

/* Apply the queued test seed only at G_DoNewGame's post-defaults boundary.
 * G_ReloadDefaults calls G_ScrambleRand(), so assigning it in the command
 * handler is overwritten before G_InitNew initializes the RNG streams. */
void DD_ApplyPendingScenarioSeedAfterDefaults()
{
    if(!scenarioSeedPending) return;
    rngseed = pendingScenarioSeed;
    scenarioSeedPending = false;
    pendingScenarioSeed = 0;
    DD_ResetLevelDeathTracking();
    fprintf(stderr, "DoomScape: scenario RNG seed applied after defaults: %u\n",
            rngseed);
}

/* Most recent HUD message, and the tic it arrived at. */
char lastHudMessage[24] = {0};
uint64_t lastHudMessageTic = 0;

void DD_NoteHudMessage(const char *text)
{
    if(!text) { lastHudMessage[0] = '\0'; return; }
    size_t i = 0;
    for(; text[i] && i < sizeof(lastHudMessage) - 1; ++i)
        lastHudMessage[i] = text[i];
    lastHudMessage[i] = '\0';
    lastHudMessageTic = gametic;
}


namespace {
char lastDamageSource[16] = {};

struct DamageEvent {
    unsigned sequence, restart;
    int levelStart, tic, x, y, z, before, after, damage, stance, threats;
    int forward, strafe;
    bool death;
    char map[16], source[40], inflictor[40], damageType[24], movement[24];
};

constexpr unsigned recentDamageCount = 36;
constexpr unsigned recentDeathCount = 8;
DamageEvent recentDamage[recentDamageCount] = {};
DamageEvent recentDeaths[recentDeathCount] = {};
unsigned damageSequence = 0;
unsigned deathSequence = 0;

// Keep command replies ASCII, with tabs and newline reserved for separators.
template<size_t size>
void damageLabel(char (&label)[size], const char *source)
{
    size_t i = 0;
    if(source)
        for(; i < size - 1 && source[i]; ++i)
            label[i] = source[i] >= 32 && source[i] <= 126 ? source[i] : '?';
    label[i] = '\0';
}

void appendDamageEvent(std::string &reply, const DamageEvent &e)
{
    char row[352];
    snprintf(row, sizeof(row),
             "\t%s #%u map=%s xyz=%d,%d,%d tic=%d hp=%d->%d postArmorDamage=%d attacker=%s"
             " inflictor=%s type=%s movement=%s stance=%d rangedThreats=%d input=%d,%d",
             e.death ? "death" : "hit", e.sequence, e.map, e.x, e.y, e.z, e.tic,
             e.before, e.after, e.damage, e.source, e.inflictor, e.damageType,
             e.movement, e.stance, e.threats, e.forward, e.strafe);
    reply += row;
}

bool sameDamageAttempt(const DamageEvent &a, const DamageEvent &b)
{
    return a.levelStart == b.levelStart && a.restart == b.restart && !strcmp(a.map, b.map);
}

const char *damageHistoryReply()
{
    static std::string reply;
    reply = "OK damagehistory";
    if(!damageSequence)
    {
        reply += "\tNo damage recorded in this engine session.\n";
        return reply.c_str();
    }

    const unsigned first = damageSequence - std::min(damageSequence, recentDamageCount);
    unsigned start = first;
    int damage = 0, worst = 0;
    const DamageEvent *worstStart = nullptr, *worstEnd = nullptr;
    for(unsigned i = first; i < damageSequence; ++i)
    {
        const DamageEvent &hit = recentDamage[i % recentDamageCount];
        damage += std::max(0, hit.before - hit.after);
        while(start < i)
        {
            const DamageEvent &oldest = recentDamage[start % recentDamageCount];
            if(sameDamageAttempt(hit, oldest) && hit.tic >= oldest.tic &&
               hit.tic - oldest.tic < TICRATE) break;
            damage -= std::max(0, oldest.before - oldest.after);
            ++start;
        }
        if(damage > worst)
        {
            worst = damage;
            worstStart = &recentDamage[start % recentDamageCount];
            worstEnd = &hit;
        }
    }
    if(worstStart)
    {
        char row[176];
        snprintf(row, sizeof(row),
                 "\tWorst 1-second burst in retained hits: %d HP on %s, tics %d-%d, XY %d,%d -> %d,%d",
                 worst, worstStart->map, worstStart->tic, worstEnd->tic,
                 worstStart->x, worstStart->y, worstEnd->x, worstEnd->y);
        reply += row;
    }

    // Keep older deaths after later hits push them out of the main ring.
    const unsigned firstDeath = deathSequence - std::min(deathSequence, recentDeathCount);
    for(unsigned i = firstDeath; i < deathSequence; ++i)
    {
        const DamageEvent &e = recentDeaths[i % recentDeathCount];
        if(e.sequence <= first) appendDamageEvent(reply, e);
    }
    for(unsigned i = first; i < damageSequence; ++i)
        appendDamageEvent(reply, recentDamage[i % recentDamageCount]);
    reply += '\n';
    return reply.c_str();
}
} // namespace

void DD_RecordPlayerDamage(const Mobj &target, const char *source, const char *inflictor,
                           const char *damageType, int before, int after, int damage, bool death)
{
    if(!enabled || gamestate != GS_LEVEL || demoplayback || (after >= before && !death))
        return;

    damageLabel(lastDamageSource, source);
    DamageEvent &e = recentDamage[damageSequence % recentDamageCount];
    e.sequence = ++damageSequence;
    e.restart = restarts;
    e.levelStart = levelstarttic;
    e.tic = leveltime;
    e.x = target.x >> FRACBITS;
    e.y = target.y >> FRACBITS;
    e.z = target.z >> FRACBITS;
    e.before = before;
    e.after = after;
    e.damage = damage;
    e.death = death;
    e.forward = players[consoleplayer].cmd.forwardmove;
    e.strafe = players[consoleplayer].cmd.sidemove;
    damageLabel(e.map, gamemapname[0] ? gamemapname : "?");
    damageLabel(e.source, source && *source ? source : "(none)");
    damageLabel(e.inflictor, inflictor && *inflictor ? inflictor : "(none)");
    damageLabel(e.damageType, damageType && *damageType ? damageType : "unknown");
    e.stance = -1;
    e.threats = -1;
    const char *movement = owner == 1 ? "agent" : owner == 2 ? "human" : "unknown";
    if(owner == 0 && autoplay && botMap)
    {
        const Bot &bot = bots[consoleplayer];
        movement = bot.movementState();
        e.stance = Bot::stance();
        e.threats = bot.rangedThreats();
    }
    damageLabel(e.movement, movement);
    if(death)
        recentDeaths[deathSequence++ % recentDeathCount] = e;
}

void DD_ResetLevelDeathTracking()
{
    diedThisLevel = false;
}

bool DD_AutoDoomInControl() { return enabled && autoplay && owner == 0; }
bool DD_AdaptiveSkillEnabled() { return autoSkill; }
bool DD_HiProfileRestoredCheckpoint() { return checkpointSource != CheckpointSource::none; }
bool DD_Active() { return enabled; }
bool DD_Requested() { return desktopRequested; }
bool DD_Paused() { return suspended; }
bool DD_FrameDirty() { return enabled && revision != publishedRevision; }

void DD_ApplyFreshLevelSkill()
{
    if(!enabled || !usergame || demoplayback || demorecording || G_RealNetGame())
        return;
    G_SetWorldSkill(autoSkill ? adaptiveSkill : selectedSkill);
}

void DD_LevelLoaded()
{
    checkpointSource = CheckpointSource::none;
}
/*
 * How often the engine produces a finished frame.
 *
 * HISTORY, because this is the third design here and the first two failed in
 * opposite directions:
 *
 *   v0.8.0  The render rate was coupled to the presentation rate, so moving the
 *           wallpaper's frame-rate slider changed how fast the bot played. Wrong.
 *   v0.8.2  The coupling was removed by pinning this to 35 unconditionally, so
 *           the slider could never affect game speed. Correct for simulation, but
 *           it meant the engine rasterised 35 frames a second to serve a consumer
 *           presenting at 15 — roughly 57% of the software renderer's work wasted,
 *           and the largest remaining CPU and thermal cost in the product.
 *
 * This version separates the two deadlines properly. The SIMULATION still runs at
 * 35 tics regardless of anything here; only the render deadline follows the
 * consumer. Game speed is therefore still untouchable by the frame-rate setting,
 * which is what v0.8.2 was protecting.
 *
 * The cap is a ceiling, never a floor: the engine will not render more often than
 * asked, but a consumer requesting more than the natural rate simply gets the
 * natural rate, because there is nothing more to produce.
 */
unsigned DD_RenderFPS()
{
    if(!autoplay)
        return humanRenderFPS;      // human takeover always wants frames now

    if(consumerRenderFPS == 0)
        return 35;                  // no consumer has asked yet: natural rate

    // Never exceed the natural rate. Asking for 120 when the engine makes 35
    // should mean "every frame", not an attempt at 120.
    return consumerRenderFPS < 35u ? consumerRenderFPS : 35u;
}
// Keep the configured/native bot rate across takeover; human play is normal.
int DD_ClockRate() { return autoplay ? realtic_clock_rate : 100; }
int DD_RenderLerp() { return suspended ? FRACUNIT : renderLerp; }
void DD_SetRenderLerp(int fraction) { renderLerp = std::max(0, std::min(fraction, FRACUNIT)); }

bool DD_NativeQuit()
{
    if(!enabled) return false;
    if(!nativeQuitPending) ++humanQuits;
    nativeQuitPending = true;
    return true;
}

static void DD_FinishNativeQuit()
{
    if(!nativeQuitPending) return;
    nativeQuitPending = false;
    // The native menu's Quit leaves desktop takeover, preserving this world.
    // Service shutdown uses the bridge quit commands and still exits normally.
    // Complete outside D_ProcessEvents: posting held-key releases inside a
    // responder would re-enter its current event before the ring tail advances.
    releaseInput();
    MN_ClearMenus();
    Console.current_height = Console.current_target = Console.prev_height = 0;
    owner = agentGeneration = 0;
    autoplay = true;
    clearAgentAction();
    audible = false;
    if(botMap && players[consoleplayer].mo) bots[consoleplayer].mapInit();
    ++revision;
    applyMode();
}

/* Defined before DD_Init, which resets them for each generation. */
static const long RSS_CEILING_KB = 320 * 1024;   /* 320 MB */
static bool rssCeilingTripped = false;
static bool previousRssHigh = false;
static uint64_t lastRssCheckMs = 0;

void DD_Init()
{
    const char *framePath = getenv("DOOM_DESKTOP_FRAME");
    const char *socketEnv = getenv("DOOM_DESKTOP_ENGINE_SOCKET");
    if(!framePath && !socketEnv) return;
    if(!framePath || !socketEnv || framePath[0] != '/' || socketEnv[0] != '/')
        I_Error("Desktop bridge requires absolute frame and socket paths\n");
    socketPath = socketEnv;
    if(socketPath.size() >= sizeof(sockaddr_un::sun_path))
        I_Error("Desktop engine socket path is too long\n");
    int fd = open(framePath, O_RDWR | O_CREAT | O_NOFOLLOW | O_CLOEXEC, 0600);
    struct stat info;
    if(fd < 0 || fstat(fd, &info) != 0 || !S_ISREG(info.st_mode) || info.st_uid != geteuid() ||
       fchmod(fd, 0600) != 0 || ftruncate(fd, DD_FILE_SIZE) != 0)
        I_Error("Cannot create desktop framebuffer: %s\n", strerror(errno));
    header = static_cast<DDHeader *>(mmap(nullptr, DD_FILE_SIZE, PROT_READ | PROT_WRITE, MAP_SHARED, fd, 0));
    close(fd);
    if(header == MAP_FAILED) {
        header = nullptr;
        I_Error("Cannot map desktop framebuffer: %s\n", strerror(errno));
    }
    /*
     * Read the previous generation BEFORE the header is cleared below.
     *
     * The counter has to live in the file, because the file is the only thing
     * that outlives the process that wrote it. A static counter in this process
     * starts at zero on every run, so "++epochCounter" produced 1 forever and
     * the generation readers check could never change — which is precisely what
     * a v1.8.0 field report showed: epoch 1 from the dead writer, then epoch 1
     * from its replacement, with a stale frame in between that the epoch was
     * supposed to reject.
     *
     * Guarded on magic and version so a file left by a different layout starts
     * at generation 1 rather than inheriting a meaningless number.
     */
    uint32_t previousEpoch = 0;
    if(header->magic == DD_MAGIC && header->version == DD_VERSION)
        previousEpoch = header->epoch;
    memset(header, 0, DD_HEADER_SIZE);
    /* A new generation gets a fresh ceiling latch, so the guard can report once
     * per engine life rather than once per process. */
    rssCeilingTripped = false;
    previousRssHigh = false;
    lastRssCheckMs = 0;
    if(lstat(socketPath.c_str(), &info) == 0) {
        if(!S_ISSOCK(info.st_mode) || info.st_uid != geteuid())
            I_Error("Refusing to replace non-owned desktop socket\n");
        unlink(socketPath.c_str());
    }
    listener = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    sockaddr_un address = {};
    address.sun_family = AF_UNIX;
    strcpy(address.sun_path, socketPath.c_str());
    if(listener < 0 || bind(listener, reinterpret_cast<sockaddr *>(&address), sizeof(address)) != 0 ||
       chmod(socketPath.c_str(), 0600) != 0 || listen(listener, 16) != 0)
        I_Error("Cannot create desktop command socket: %s\n", strerror(errno));
    header->magic = DD_MAGIC;
    header->version = DD_VERSION;
    header->pid = getpid();
    /*
     * Bump the generation read above. The header was cleared a moment ago, so
     * without this a reader holding a stale mapping sees a valid magic and an
     * even seq belonging to a previous engine life.
     *
     * Saturates at 1 on a 32-bit wrap rather than producing 0, because 0 is
     * also "never set" and consumers use that to mean "unknown".
     */
    header->epoch = previousEpoch == 0xFFFFFFFFu ? 1u : previousEpoch + 1u;
    header->save_generation = 0;
    header->suspended = 0;
    header->writer_beat_ms = monotonicMs();
    selectedSkill = adaptiveSkill = gameskill;
    if(const char *automatic = getenv("DOOM_DESKTOP_AUTO_SKILL"))
        autoSkill = strcmp(automatic, "1") == 0;
    startupMap = gamestate == GS_LEVEL && usergame && !demoplayback ? gamemapname :
                 (GameModeInfo->flags & GIF_MAPXY ? "MAP01" : "E1M1");
    if(const char *map = getenv("DOOM_DESKTOP_CAMPAIGN_START")) {
        if(validMapLabel(map) && hasMap(map)) campaignStart = map;
    }
    const CheckpointSource source = restoreCheckpoint();
    if(source == CheckpointSource::none) {
        G_ReloadDefaults();
        G_DeferedInitNew(selectedSkill, freshCampaignStart().c_str());
        G_DoNewGame();
    }
    preservePreviousOnNextSave = source == CheckpointSource::previous;
    diedThisLevel = false;
    checkpointReady = true;
    enabled = true;
    fprintf(stderr, "DoomScape: checkpoint startup source=%s map=%s skill=%d\n",
            checkpointSourceName(source), gamemapname, static_cast<int>(gameskill));
    d_fastrefresh = d_interpolate = true;
    if(video.width > DD_MAX_WIDTH || video.height > DD_MAX_HEIGHT)
        I_Error("Desktop video mode exceeds %dx%d capacity\n", DD_MAX_WIDTH, DD_MAX_HEIGHT);
    // Add familiar movement alongside the original arrows and mouse bindings.
    C_RunTextCmd("bind w forward");
    C_RunTextCmd("bind s backward");
    C_RunTextCmd("bind a moveleft");
    C_RunTextCmd("bind d moveright");
    C_RunTextCmd("bind e use");
    applyControls();
    if(botMap && players[consoleplayer].mo) bots[consoleplayer].mapInit();
    applyMode();
    signal(SIGTERM, stopSignal);
    signal(SIGINT, stopSignal);
    atexit(cleanup);
    lastSave = SDL_GetTicks64();
}

/*
 * Resident-size ceiling.
 *
 * A live wallpaper runs for days, and the engine allocates without bound over a
 * session: the visited-cell bitset resets per map but the zone heap and thinker
 * table grow with play, and every `video` command frees and reallocates mode
 * strings. An LMK kill at an arbitrary instant is the worst failure because it
 * can land inside a checkpoint write, leaving a file the CRC must then reject.
 *
 * The ceiling converts that into a controlled retirement at a point where the
 * save is known complete. Sampled rather than checked every tick: a statm read
 * is a syscall, and the loop already tracks time.
 *
 * RAISED FROM 220 MB, AND LATCHED — both because of a v1.8.2 field report.
 *
 * The report showed the ceiling firing eleven times in a few minutes:
 *
 *   DoomScape: RSS 251184 KB over the 225280 KB ceiling; checkpointing and
 *              retiring the engine
 *   DoomScape: memory ceiling reached; engine suspended
 *
 * The steady-state footprint on that device is 240-250 MB, so the guard was
 * below normal operation and could never be satisfied: the engine suspended
 * itself, the app resumed it on the next attach, and five seconds later it
 * suspended again — forever. That loop stops the writer beating, which the
 * Java watchdog correctly reports as a stall, so the user saw a wallpaper that
 * kept pausing and a fault counter climbing towards the crash-loop breaker.
 *
 * Two things were wrong. The threshold did not match the product, and the
 * remedy assumes a capability this app does not have: "retiring" the engine is
 * only useful if it can be started again, and it cannot (see the structural
 * limit in ROADMAP.md). Suspending does not return a byte to the OS, so
 * repeating it achieves nothing.
 *
 * The latch is what makes the guard safe: it fires at most once per engine
 * generation, so a breach is one reported, checkpointed event rather than a
 * permanent stutter. It still caps growth, and it still avoids an LMK kill
 * landing mid-write. See also the Java-side RSS watch, which reports growth
 * without acting on it.
 */

static bool rssOverCeiling(uint64_t now)
{
    if(now - lastRssCheckMs < 5000) return false;
    lastRssCheckMs = now;
    const bool confirm = previousRssHigh;
    previousRssHigh = false;
    FILE *f = fopen("/proc/self/statm", "r");
    if(!f) return false;
    long total = 0, resident = 0;
    const int got = fscanf(f, "%ld %ld", &total, &resident);
    fclose(f);
    if(got != 2) return false;
    /*
     * Page size from the kernel, not assumed. A hardcoded 4 KiB is correct on
     * this device and wrong by 4x on a 16 KiB-page arm64 kernel, where the
     * 320 MB ceiling would silently become ~1.28 GB. The Java sampler already
     * asks sysconf; this now agrees with it.
     */
    long pageKb = sysconf(_SC_PAGESIZE) / 1024;
    if(pageKb <= 0) pageKb = 4;
    const long rssKb = resident * pageKb;
    if(rssKb <= RSS_CEILING_KB) return false;
    // A map change can leave a temporary allocation peak past the first frame.
    if(!confirm) {
        previousRssHigh = true;
        fprintf(stderr, "DoomScape: RSS %ld KB above %ld KB, rechecking in 5 s\n",
                rssKb, RSS_CEILING_KB);
        return false;
    }
    fprintf(stderr, "DoomScape: RSS %ld KB still above %ld KB, checkpointing\n",
            rssKb, RSS_CEILING_KB);
    return true;
}

void DD_Poll()
{
    if(!enabled) return;
    // SDL events precede bridge commands, exactly as they did in the outer
    // loop. Input commands then drain individually so keyups cannot be lost.
    D_ProcessEvents();
    const uint64_t now = SDL_GetTicks64();
    for(int count = 0; count < 32; ++count) {
        int fd = accept4(listener, nullptr, nullptr, SOCK_NONBLOCK | SOCK_CLOEXEC);
        if(fd < 0) break;
        if(clients.size() >= 64) close(fd);
        else clients.push_back({fd, {}, {}, now});
    }
    for(size_t i = 0; i < clients.size();) {
        auto &client = clients[i];
        char chunk[512];
        bool done = now - client.lastActivity >= 1000;
        while(!done && !client.eof) {
            const ssize_t length = recv(client.fd, chunk, sizeof(chunk), 0);
            if(length > 0) {
                client.received += length;
                client.lastActivity = now;
                if(client.received > 4096) {
                    client.output += "ERR command batch too large\n";
                    client.eof = true;
                    client.input.clear();
                    break;
                }
                client.input.append(chunk, length);
            } else if(length == 0) {
                client.eof = true;
                break;
            } else if(errno == EINTR) continue;
            else {
                if(errno != EAGAIN && errno != EWOULDBLOCK) done = true;
                break;
            }
        }
        size_t newline;
        while(!done && (newline = client.input.find('\n')) != std::string::npos) {
            std::string line = client.input.substr(0, newline);
            client.input.erase(0, newline + 1);
            if(!line.empty() && line.back() == '\r') line.pop_back();
            if(++client.commands > 128) {
                client.output += "ERR too many commands\n";
                client.eof = true;
                client.input.clear();
                break;
            }
            client.output += command(line);
            if(stopping) {
                client.eof = true;
                client.input.clear();
                break;
            }
        }
        if(client.eof && !client.input.empty()) {
            client.output += "ERR incomplete command\n";
            client.input.clear();
        }
        if(!done && !client.output.empty()) {
            const ssize_t length = send(client.fd, client.output.data(), client.output.size(), MSG_NOSIGNAL);
            if(length > 0) client.output.erase(0, length);
            else if(length == 0 || (errno != EAGAIN && errno != EWOULDBLOCK && errno != EINTR)) done = true;
        }
        if(client.eof && client.output.empty()) done = true;
        if(done) {
            close(client.fd);
            clients.erase(clients.begin() + i);
        } else ++i;
    }
    DD_FinishNativeQuit();
    recoverAmbientWorld();
    applyMode();
    if(stopping) {
        if(checkpointOnStop) save();
        I_QuitFast();
    }
}

void DD_RunMaintenance()
{
    // Loading a bot map pumps I_StartTic and DD_Poll while world data is only
    // partly built. Keep socket input responsive there, but never run automatic
    // checkpoints or sample the cache builder's temporary working set there.
    if(!enabled || !header || stopping) return;
    if(suspended || levelPending()) {
        previousRssHigh = false;
        return;
    }
    const uint64_t now = SDL_GetTicks64();
    /*
     * Periodic checkpoint, but only while the world is actually moving.
     *
     * The timer used to fire every 30 seconds regardless of state, so a
     * suspended engine — a wallpaper on a lock screen, or behind a full-screen
     * app, which is most of a phone's life — rewrote a 526 KB save and its
     * 526 KB predecessor once a minute, forever, for a world that had not
     * changed. The comment in DD_RunTic above records the same defect being
     * fixed for rendering: "a paused engine ran a complete D_Display once a
     * second forever ... a permanent CPU and thermal floor no user setting
     * could reach". This is the same floor, on the storage side.
     *
     * The suspension path already saves, so nothing is lost by stopping here:
     * the pause command handler checkpoints on the way into suspension, and the
     * engine's exit path saves too. A suspended world is not changing, so
     * repeated checkpoints of it are writes with nothing to record.
     */
    const bool high = !rssCeilingTripped && rssOverCeiling(now);
    if(high || (now >= lastSave && now - lastSave >= 30000)) {
        save();
        lastSave = now;
    }
    if(high) {
        /*
         * Latched: once per engine generation, and no more. The recovery this
         * guard assumes — retiring the engine so a fresh one can start — is not
         * available in this app, and suspending does not free memory, so
         * repeating it only stutters the wallpaper. See the ceiling's comment.
         */
        rssCeilingTripped = true;
        suspended = true;
        beginWrite();
        header->suspended = 1;
        endWrite();
        fprintf(stderr, "DoomScape: memory ceiling reached; engine suspended\n");
    }
}

void DD_RunTic()
{
    /*
     * Apply a requested level restart before anything else this tic.
     *
     * Capture a death that may have arrived on the previous frame, then apply
     * the restart so the rest of this tic sees the new level rather than acting
     * on the old one for a frame.
     */
    if(levelPending()) observeLifecycle();
    applyPendingRestart();
    recoverAmbientWorld();
    const int previousState = gamestate;
    observeLifecycle();
    MN_Ticker();
    C_Ticker();
    V_FPSTicker();
    G_BuildTiccmd(&netcmds[consoleplayer][gametic % BACKUPTICS], players[consoleplayer], g_input, true);
    if(advancedemo) D_DoAdvanceDemo();
    i_haltimer.SaveMS();
    G_Ticker();
    recoverAmbientWorld();
    applyMode();
    if(previousState != gamestate) {
        agentLifecycleState = gamestate;
        agentLifecycleTics = 0;
        clearAgentAction();
    }
    observeLifecycle();
    watchBotProgress();
    ++gametic;
    maketic = gametic;
}

bool DD_ApplyAgentCommand(int index, ticcmd_t *cmd)
{
    if(!enabled || owner != 1 || index != consoleplayer || demoplayback) return false;
    // Preserve consistency while replacing every gameplay/input field. An
    // expired or absent action is neutral, never a return to AutoDoom walking.
    const int16_t consistency = cmd->consistency;
    std::memset(cmd, 0, sizeof(*cmd));
    cmd->consistency = consistency;
    if(suspended || paused) return true;
    if(agentLifecycleState != gamestate) {
        agentLifecycleState = gamestate;
        agentLifecycleTics = 0;
        clearAgentAction();
    }
    player_t &player = players[index];
    if(gamestate != GS_LEVEL) {
        clearAgentAction();
        if(gamestate == GS_INTERMISSION && GameModeInfo->interfuncs->TallyDone()) {
            if(++agentLifecycleTics > 100 && gametic % 2) cmd->buttons = BT_USE;
        } else if(gamestate == GS_FINALE) {
            if(++agentLifecycleTics > 5 * 35 && gametic % 35 == 0) cmd->buttons = BT_USE;
        }
        return true;
    }
    if(player.health <= 0) {
        clearAgentAction();
        if(gametic % 128 == 0) cmd->buttons = BT_USE;
        return true;
    }
    if(!agentAction.remaining) return true;
    const auto action = agentAction;
    --agentAction.remaining;
    cmd->forwardmove = static_cast<int8_t>(std::lround(action.move * player.pclass->forwardmove[action.run]));
    cmd->sidemove = static_cast<int8_t>(std::lround(action.strafe * player.pclass->sidemove[action.run]));
    cmd->angleturn = static_cast<int16_t>(std::lround(action.turn * 65536.0 / 360.0));
    cmd->buttons = (action.fire ? BT_ATTACK : 0) | (action.use ? BT_USE : 0);
    if(action.weapon) {
        weaponinfo_t *weapon = P_GetPlayerWeapon(&player, action.weapon - 1);
        if(weapon && E_PlayerOwnsWeapon(&player, weapon)) {
            if(demo_version >= 401) {
                const auto *slot = E_FindEntryForWeaponInSlotIndex(&player, weapon, action.weapon - 1);
                cmd->weaponID = weapon->id + 1;
                if(slot) cmd->slotIndex = slot->slotindex;
            } else {
                cmd->buttons |= BT_CHANGE | (weapon->dehnum << BT_WEAPONSHIFT);
            }
        }
    }
    return true;
}

void DD_Export(SDL_Surface *surface)
{
    if(!enabled || !surface || surface->w <= 0 || surface->h <= 0 ||
       surface->w > DD_MAX_WIDTH || surface->h > DD_MAX_HEIGHT) return;
    observeLifecycle();
    auto *pixels = reinterpret_cast<unsigned char *>(header) + DD_HEADER_SIZE;
    const int stride = surface->w * 4;
    const size_t bytes = static_cast<size_t>(stride) * surface->h;

    // Fast path: the Android driver already hands us a tightly packed
    // ARGB8888 surface, so SDL_ConvertPixels would be a same-format copy of
    // the whole frame. Use its pixels directly instead.
    const bool alreadyARGB =
        surface->format->format == SDL_PIXELFORMAT_ARGB8888 &&
        surface->pitch == stride;
    const unsigned char *source;
    if(alreadyARGB)
    {
        source = static_cast<const unsigned char *>(surface->pixels);
    }
    else
    {
        convertedPixels.resize(bytes);
        if(SDL_ConvertPixels(surface->w, surface->h, surface->format->format,
                             surface->pixels, surface->pitch, SDL_PIXELFORMAT_ARGB8888,
                             convertedPixels.data(), stride) != 0) return;
        source = convertedPixels.data();
    }
    // Compare exact exported pixels before opening the seqlock. The private
    // conversion buffer is bounded by DD_MAX_WIDTH/HEIGHT, reused each frame.
    // Header telemetry still advances even when a frozen view needs no upload.
    const bool changed = !frames || header->width != static_cast<unsigned>(surface->w) ||
                         header->height != static_cast<unsigned>(surface->h) ||
                         std::memcmp(pixels, source, bytes) != 0;
    const player_t &player = players[consoleplayer];
    const bool botRunning = autoplay && botMap && gamestate == GS_LEVEL && player.mo;
    if(!botRunning) {
        lastThreatSample = -1;
        sampledThreatCount = 0;
    } else if(lastThreatSample < 0 || leveltime - lastThreatSample >= 8) {
        // The event feed polls periodically. Count attackers outside the frame lock.
        sampledThreatCount = 0;
        for(Thinker *th = thinkercap.next; th != &thinkercap; th = th->next) {
            const Mobj *m = thinker_cast<Mobj *>(th);
            if(m && m->target == player.mo && m->health > 0 &&
               (m->flags & MF_SHOOTABLE) && !(m->flags & (MF_MISSILE | MF_FRIEND)))
                ++sampledThreatCount;
        }
        lastThreatSample = leveltime;
    }
    beginWrite();
    if(changed) {
        std::memcpy(pixels, source, bytes);
        ++frames;
    }
    header->width = surface->w;
    header->height = surface->h;
    header->stride = stride;
    header->bot = autoplay;
    /*
     * `paused` is the legacy boolean three consumers already branch on. It used
     * to be written as `suspended ? 2 : 0`, a tri-state every reader decoded as
     * a boolean. Now that `suspended` has its own field, `paused` stays a plain
     * 0/1 for compatibility and consumers that care about the distinction read
     * `suspended` instead.
     */
    header->paused = suspended ? 1u : 0u;
    header->suspended = suspended ? 1u : 0u;
    header->writer_beat_ms = monotonicMs();
    header->audible = audioGate.load(std::memory_order_acquire);
    header->gamestate = gamestate;
    header->frame = frames;
    header->tic = gametic;
    header->leveltime = leveltime;
    header->health = player.health;
    header->x = player.mo ? player.mo->x : 0;
    header->y = player.mo ? player.mo->y : 0;
    header->kills = player.killcount;
    header->items = player.itemcount;
    header->secrets = player.secretcount;
    snprintf(header->map, sizeof(header->map), "%s", gamemapname);
    header->campaign = campaigns;
    header->audio_peak = audioPeak.load(std::memory_order_relaxed);
    header->angle = player.mo ? static_cast<int32_t>(player.mo->angle) : 0;
    const bool legacyPixels = (surface->w == 320 && surface->h == 200) ||
                              (surface->w == 640 && surface->h == 400);
    header->pixel_aspect_num = legacyPixels ? 5 : 1;
    header->pixel_aspect_den = legacyPixels ? 6 : 1;
    header->fov = R_RenderedFOV();
    header->view_width = viewwindow.width;
    header->view_height = viewwindow.height;
    header->hud_layout = hud_enabled ? hud_overlaylayout : 0;
    header->bot_replans = replans;
    header->render_fps = DD_RenderFPS();
    header->render_lerp = gamestate == GS_LEVEL ? view.lerp : FRACUNIT;
    header->render_angle = static_cast<int32_t>(viewangle);
    header->human_quits = humanQuits;
    header->owner = owner;
    header->agent_gen = agentGeneration;
    header->armor = player.armorpoints;
    static const char *ammoNames[] = {"AmmoClip", "AmmoShell", "AmmoCell", "AmmoMissile"};
    for(unsigned i = 0; i < 4; ++i) header->ammo[i] = E_GetItemOwnedAmountName(&player, ammoNames[i]);
    header->ready_weapon = player.readyweapon ? player.readyweapon->dehnum : -1;
    header->weapons_owned = 0;
    for(unsigned i = 0; i < NUMWEAPONS; ++i) {
        const auto *weapon = E_WeaponForDEHNum(i);
        if(weapon && E_PlayerOwnsWeapon(&player, weapon)) header->weapons_owned |= 1U << i;
    }
    header->keys = 0;
    static const char *keyNames[] = {ARTI_BLUECARD, ARTI_YELLOWCARD, ARTI_REDCARD,
                                   ARTI_BLUESKULL, ARTI_YELLOWSKULL, ARTI_REDSKULL};
    for(unsigned i = 0; i < 6; ++i)
        if(E_GetItemOwnedAmountName(&player, keyNames[i])) header->keys |= 1U << i;
    header->z = player.mo ? player.mo->z : 0;
    header->momx = player.mo ? player.mo->momx : 0;
    header->momy = player.mo ? player.mo->momy : 0;
    header->damage_count = player.damagecount;

    /* Who hit us last. Read from the bridge-side record set by the damage path. */
    memcpy(header->damage_source, lastDamageSource, sizeof(header->damage_source));

    /*
     * The bot's own intent and threat picture.
     *
     * Both are computed by the bot already and were exported by nothing, which is
     * why a viewer could not tell "hunting the exit" from "fighting in a corridor".
     * Guarded because the bot may not exist during a demo or before mapInit.
     */
    header->bot_search_stage = 0;
    header->bot_target_present = 0;
    if(botRunning)
    {
        const Bot &bot = bots[consoleplayer];
        header->bot_search_stage = bot.searchStage();
        header->bot_target_present = bot.hasTarget() ? 1u : 0u;

        /*
         * How long the current search has been running.
         *
         * The stuck detector resets on any cell the bot has not visited, so a bot
         * wandering new ground without making progress never trips it. A viewer
         * can see the difference between exploring and going in circles if the
         * engine says how long this search has lasted.
         */
        if(bot.searchStage() != lastBotSearchStage)
        {
            lastBotSearchStage = bot.searchStage();
            lastBotSearchChangeTic = gametic;
        }
        header->bot_search_tics = gametic > lastBotSearchChangeTic
                ? static_cast<uint32_t>(gametic - lastBotSearchChangeTic) : 0u;
        header->bot_stance = static_cast<uint32_t>(Bot::stance());

        /* The hazard pricing in getAdjustedDistance (b_path.cpp:358) multiplies
         * path cost by the floor sector's damage. Exporting that damage makes the
         * pricing observable for the first time -- see bridge.h. */
        header->hazard_damage = (player.mo && player.mo->subsector)
            ? static_cast<uint32_t>(player.mo->subsector->sector->damage) : 0u;
        memcpy(header->last_message, lastHudMessage, sizeof(header->last_message));
        header->last_message_tic = static_cast<uint32_t>(lastHudMessageTic);
    }
    header->skill = static_cast<uint32_t>(gameskill);
    writeSelectedConfig();
    header->applied_level_request_id = appliedLevel.id;
    header->saved_level_request_id = savedLevelRequestId;
    header->checkpoint_source = static_cast<uint32_t>(checkpointSource);
    header->restarts = restarts;
    header->replans = replans;
    header->bot_threat_count = sampledThreatCount;
    header->deaths = deaths;
    header->levels_completed = levelsCompleted;
    std::memcpy(header->completed_map, mapCompletion.map, sizeof(header->completed_map));
    std::memcpy(header->completed_reason, mapCompletion.reason, sizeof(header->completed_reason));
    header->completed_kills = mapCompletion.kills;
    header->completed_items = mapCompletion.items;
    header->completed_secrets = mapCompletion.secrets;
    header->completed_total_kills = mapCompletion.totalKills;
    header->completed_total_items = mapCompletion.totalItems;
    header->completed_total_secrets = mapCompletion.totalSecrets;
    header->bot_stuck = stuckEvents;
    publishedRevision = revision;
    endWrite();
}

/*
 * Publish per-phase cost attribution.
 *
 * ns totals for the tic loop and the render+display+export phase, converted to
 * microseconds per second of wall time. Both are per-second figures so a
 * consumer does not have to know the sampling interval, and both are trivially
 * comparable between builds — which is the point: the project's headline
 * performance number previously had no breakdown at all.
 */
void DD_ProfileSample(unsigned tics, unsigned frames,
                      uint64_t ticNs, uint64_t renderNs)
{
    if(!enabled || !header) return;
    beginWrite();
    header->prof_tics = tics;
    header->prof_frames = frames;
    /* ns in a one-second window -> microseconds of that second. */
    header->prof_tic_us = static_cast<uint32_t>(ticNs / 1000ull);
    header->prof_render_us = static_cast<uint32_t>(renderNs / 1000ull);
    endWrite();
}

void DD_Heartbeat()
{
    if(!enabled || !header || !header->frame) return;
    // With no game tics or commands, the last native image remains exact. The
    // paused heartbeat updates status without re-rendering/copying 4K pixels or
    // making viewers upload an unchanged image again.
    beginWrite();
    header->audio_peak = audioPeak.load(std::memory_order_relaxed);
    endWrite();
}

void DD_PostMix(unsigned char *samples, int bytes, unsigned short format)
{
#if !DOOMSCAPE_AUDIO
    /*
     * Unreachable in this build: the mixer is never initialised because
     * android_jni.cpp passes -nosound, and this hook is only installed from
     * I_SDLInitSound, which -nosound skips. Kept as a no-op so the symbol still
     * exists for the engine's callback signature.
     */
    (void)samples; (void)bytes; (void)format;
    return;
#else
    if(!desktopRequested || bytes <= 0) return;
    // This tail hook follows the existing engine mixer, including music,
    // digital SFX, reverb and equalization. Never replace its postmix callback.
    // Gating the final samples also prevents an old SFX/reverb tail or startup
    // music buffer from leaking sound during the first muted desktop frame.
    if(!audioGate.load(std::memory_order_acquire)) {
        memset(samples, SDL_AUDIO_ISFLOAT(format) || SDL_AUDIO_ISSIGNED(format) ? 0 : 0x80, bytes);
        audioPeak.store(0, std::memory_order_relaxed);
        return;
    }
    double peak = 0;
    if(SDL_AUDIO_ISFLOAT(format) && SDL_AUDIO_BITSIZE(format) == 32) {
        const float *data = reinterpret_cast<const float *>(samples);
        for(int i = 0; i < bytes / 4; ++i)
            peak = std::max(peak, std::abs(static_cast<double>(data[i])) * 32767.0);
    } else if(SDL_AUDIO_BITSIZE(format) == 16) {
        const int16_t *data = reinterpret_cast<const int16_t *>(samples);
        for(int i = 0; i < bytes / 2; ++i)
            peak = std::max(peak, std::abs(static_cast<double>(data[i])));
    }
    audioPeak.store(static_cast<uint32_t>(std::min(peak, 32767.0)), std::memory_order_relaxed);
#endif /* DOOMSCAPE_AUDIO */
}

void DD_FinaleBegin()
{
    finaleHoldTics = humanFinaleTics = 0;
    finaleButtons = false;
    agentLifecycleTics = 0;
    agentLifecycleState = GS_FINALE;
    clearAgentAction();
}

void DD_FinaleTic(bool eligible, bool cast)
{
    // Story text keeps its native read/acceleration timing; the bunny scroller
    // must reach END6 before eligible is true. Count the same finale under both
    // owners so handing it back never restarts a hold the human already saw.
    if(!enabled || suspended) return;
    if(!autoplay) ++humanFinaleTics;
    const bool buttons = players[consoleplayer].cmd.buttons & (BT_ATTACK | BT_USE);
    const bool pressed = buttons && !finaleButtons;
    finaleButtons = buttons;
    if(!eligible) return;
    ++finaleHoldTics;
    const unsigned hold = (cast ? 12 : 5) * 35;
    const bool automatic = autoplay && (finaleHoldTics >= hold || humanFinaleTics >= hold);
    // Static episode art can be dismissed by native fire/use. Preserve the
    // cast's original keyboard behavior and never skip the bunny animation.
    const bool skip = !autoplay && !cast && pressed && finaleHoldTics > 1;
    if(!automatic && !skip) return;
    const skill_t nextSkill = autoSkill ? adaptiveSkill : selectedSkill;
    if(GameModeInfo->flags & GIF_MAPXY) {
        // Doom II story text uses the native worlddone path. Only the final
        // cast/ending can start the next campaign.
        if(!LevelInfo.endOfGame) {
            gameaction = ga_worlddone;
            return;
        }
    } else if(gameepisode < GameModeInfo->numEpisodes) {
        G_DeferedInitNewNum(nextSkill, gameepisode + 1, 1);
        return;
    }
    ++campaigns;
    const char *map = campaignStart.empty()
                        ? (GameModeInfo->flags & GIF_MAPXY ? "MAP01" : "E1M1")
                        : campaignStart.c_str();
    G_DeferedInitNew(nextSkill, map);
}
