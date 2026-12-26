// Copyright (C) 2026 slogonomo and Live Doom contributors
// SPDX-License-Identifier: GPL-3.0-or-later
// Live desktop/screen-saver transport.
#ifndef DESKTOP_BRIDGE_H
#define DESKTOP_BRIDGE_H

#include <cstdint>

struct SDL_Surface;
struct ticcmd_t;
class Mobj;
bool DD_Active();
bool DD_Requested();
bool DD_Paused();
bool DD_FrameDirty();
unsigned DD_RenderFPS();
int DD_ClockRate();
int DD_RenderLerp();
void DD_SetRenderLerp(int fraction);
bool DD_NativeQuit();
void DD_Init();
void DD_Poll();
void DD_RunMaintenance();
void DD_Export(SDL_Surface *surface);
void DD_Heartbeat();
void DD_ProfileSample(unsigned tics, unsigned frames, uint64_t ticNs, uint64_t renderNs);
void DD_RunTic();
void DD_ApplyFreshLevelSkill();
void DD_LevelLoaded();
bool DD_ApplyAgentCommand(int player, ticcmd_t *command);
bool DD_AutoDoomInControl();
bool DD_AdaptiveSkillEnabled();
bool DD_HiProfileRestoredCheckpoint();
void DD_FinaleBegin();
void DD_FinaleTic(bool eligible, bool cast);
void DD_PostMix(unsigned char *samples, int bytes, unsigned short format);

/* Called from the player damage path after armor and death checks. */
void DD_RecordPlayerDamage(const Mobj &target, const char *source, const char *inflictor,
                           const char *damageType, int before, int after, int damage, bool death);
/* Apply a queued scenario seed at G_DoNewGame's post-defaults boundary. */
void DD_ApplyPendingScenarioSeedAfterDefaults();
/* Clears the prior world's death marker when a deterministic scenario begins. */
void DD_ResetLevelDeathTracking();

/* Selects the bot's combat stance: 0 Scavenger, 1 Soldier, 2 Berserker.
 * Adjusts weapon-change hysteresis around the bot's own tuned defaults. */
void DD_SetBotStance(int stance);

/* Captures the most recent HUD message so the consumer can draw it as a caption
 * instead of relying on the low-resolution copy baked into the frame. */
void DD_NoteHudMessage(const char *text);

#endif
