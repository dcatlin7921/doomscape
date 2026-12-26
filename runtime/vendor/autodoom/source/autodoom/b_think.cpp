// Emacs style mode select   -*- C++ -*-
//-----------------------------------------------------------------------------
//
// Copyright(C) 2013 Ioan Chera
//
// This program is free software: you can redistribute it and/or modify
// it under the terms of the GNU General Public License as published by
// the Free Software Foundation, either version 3 of the License, or
// (at your option) any later version.
//
// This program is distributed in the hope that it will be useful,
// but WITHOUT ANY WARRANTY; without even the implied warranty of
// MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
// GNU General Public License for more details.
//
// You should have received a copy of the GNU General Public License
// along with this program.  If not, see http://www.gnu.org/licenses/
//
// Additional terms and conditions compatible with the GPLv3 apply. See the
// file COPYING-EE for details.
//
//-----------------------------------------------------------------------------
//
// DESCRIPTION:
//      Main bot thinker
//
//-----------------------------------------------------------------------------

#include <algorithm>
#include <bitset>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <limits>
#include <queue>
#include <unordered_set>
#ifdef __ANDROID__
#include <android/log.h>
#endif
#include "../z_zone.h"

#include "b_actionmemory.h"
#include "b_analysis.h"
#include "b_itemlearn.h"
#include "b_statistics.h"
#include "b_think.h"
#include "b_util.h"
#include "b_vocabulary.h"
#include "b_weapon.h"
#include "../a_common.h"
#include "../cam_common.h"
#include "../cam_sight.h"
#include "../d_event.h"
#include "../d_gi.h"
#include "../d_items.h"
#include "../desktop_bridge.h"
#include "../doomstat.h"
#include "../e_edf.h"
#include "../e_exdata.h"
#include "../e_inventory.h"
#include "../e_player.h"
#include "../e_states.h"
#include "../e_things.h"
#include "../e_ttypes.h"
#include "../e_weapons.h"
#include "../ev_actions.h"
#include "../ev_specials.h"
#include "../g_game.h"
#include "../hu_stuff.h"
#include "../in_lude.h"
#include "../m_bbox.h"
#include "../m_compare.h"
#include "../m_hash.h"
#include "../m_qstr.h"
#include "../p_map.h"
#include "../p_inter.h"
#include "../p_maputl.h"
#include "../p_setup.h"
#include "../p_slopes.h"
#include "../p_info.h"
#include "../p_portalcross.h"
#include "../p_spec.h"
#include "../polyobj.h"
#include "../r_portal.h"
#include "../r_state.h"
#include "../r_main.h"

void A_Scream(actionargs_t *);
void A_WeaponReady(actionargs_t *);

static bool B_checkSwitchReach(v2fixed_t point, const line_t &swline);

enum
{
    // 1 / (1 - f) where f is ORIG_FRICTION. Multiply this with velocity to
    // obtain the distance the object will move before stopping while on ground
    DRIFT_TIME = (fixed_t)(0xffffffffll / (FRACUNIT - ORIG_FRICTION)),
    DRIFT_TIME_INV = FRACUNIT - ORIG_FRICTION,

   URGENT_CHAT_INTERVAL_SEC = 20,
   IDLE_CHAT_INTERVAL_SEC = 300, // Five minutes
   DUNNO_CONCESSION_SEC = 3,
   DEATH_REVIVE_INTERVAL = 128,

   WEAPONCHANGE_HYST_NUM = 3,
   WEAPONCHANGE_HYST_DEN = 2,
};

/*
 * Weapon-change hysteresis, as runtime values.
 *
 * These were compile-time constants, which meant the bot's combat feel was fixed
 * for the life of the build. Making them settable lets a stance shift the bot
 * between cautious and aggressive without touching pathfinding or adding a
 * parallel personality system: it is a small step around the values the bot
 * already uses.
 *
 * Defaults are the original 3:2, so nothing changes until a stance is chosen.
 */
int g_weaponHystNum = 3;
int g_weaponHystDen = 2;

/* Stance index for reporting. 0 = Scavenger, 1 = Soldier, 2 = Berserker. */
int g_botStance = 1;

void DD_SetBotStance(int stance)
{
    switch(stance)
    {
        case 0:  /* Scavenger: changes weapons only for a clear upgrade. */
            g_weaponHystNum = 4; g_weaponHystDen = 3; break;
        case 2:  /* Berserker: swaps readily toward whatever hurts most. */
            g_weaponHystNum = 5; g_weaponHystDen = 4; break;
        default: /* Soldier: the bot's own tuning. */
            g_weaponHystNum = 3; g_weaponHystDen = 2; break;
    }
    g_botStance = stance;
}

enum
{
    SearchStage_Normal,
    SearchStage_ExitSecret,
    SearchStage_ExitNormal,
    SearchStage_PitItems,
   SearchStage_NUM
};

// The commands that the bots will send to the players to be added in G_Ticker
Bot bots[MAXPLAYERS];

namespace
{
   struct FailedOpeningSecret
   {
      const sector_t *modeled = nullptr;
      const sector_t *actual = nullptr;
   } failedOpeningSecret;

   bool hasOpeningProgress(const player_t &player)
   {
      if(player.killcount || player.itemcount || player.secretcount)
         return true;
      const char *const keys[] = {ARTI_BLUECARD, ARTI_YELLOWCARD, ARTI_REDCARD,
                                 ARTI_BLUESKULL, ARTI_YELLOWSKULL, ARTI_REDSKULL};
      for(const char *key : keys)
         if(E_GetItemOwnedAmountName(&player, key))
            return true;
      return false;
   }

   constexpr int kPolicyPursuitTics = 20 * TICRATE;
   constexpr int kPolicyInterruptionTics = 8 * TICRATE;
   constexpr unsigned kRetainedGoalFailedReplans = 3;
   constexpr int kSevereLiftReturnDamage = 10;

   struct ExitGoal
   {
      unsigned stage;
      const char *announcement;
   };

   ExitGoal exitGoal(const ev_action_t *action)
   {
      if(action)
      {
         const auto func = action->action;
         if(func == EV_ActionSwitchExitLevel || func == EV_ActionExitLevel ||
            func == EV_ActionGunExitLevel || func == EV_ActionParamExitNormal)
            return { SearchStage_ExitNormal, "I'm going to the exit now!" };
         if(func == EV_ActionSwitchSecretExit || func == EV_ActionSecretExit ||
            func == EV_ActionGunSecretExit || func == EV_ActionParamExitSecret)
            return { SearchStage_ExitSecret, "Let's take the secret exit!" };
         if(func == EV_ActionTeleportNewMap)
            return { SearchStage_ExitNormal, "I've found an exit, let's go!" };
         if(func == EV_ActionTeleportEndGame)
            return { SearchStage_ExitNormal, "Let's finish this!" };
      }
      return {};
   }

   // The desktop bridge only nudges the wallpaper's console bot.
   bool wallpaperBotInCombat = false;
   int wallpaperNudgeDeadline = 0;

   constexpr int kHeavyRangedThreats = 2;
   constexpr int kHeavyDamage = 10;
   constexpr int kWeaponEngagementTics = 3 * TICRATE;
   constexpr int kRocketReequipDelay = 2 * TICRATE;
   constexpr int kDamageWindow = TICRATE / 2;
   constexpr int kPressureGrace = TICRATE / 3;
   constexpr int kRetreatDelay = TICRATE / 2;
   struct LanePolicy
   {
      int delay, retry, pressure, health, lane, backwards, speed, turn, checkTurn;
   };

   constexpr LanePolicy kLanePolicy = { 4, 4, 1, 200, 56, 2, 12, 100, 1 };
   const LanePolicy &lanePolicy() { return kLanePolicy; }
   constexpr int kHiArmorOpeningTics = 12 * TICRATE;
   constexpr int kHiSecretLiftBoardingTics = 6 * TICRATE;

   bool useHiPolicy(const Bot &bot)
   {
      if(&bot != &bots[consoleplayer] || gameskill != sk_nightmare ||
         bot.goalPolicy() != Bot::GoalPolicy::ExploreAndClear || Bot::stance() != 1 ||
         gamestate != GS_LEVEL || !DD_AutoDoomInControl() || DD_AdaptiveSkillEnabled() ||
         newlevel || numsectors != 177 || std::strcmp(gamemapname, "E1M3") != 0)
         return false;

      // This is the private Ultimate Doom IWAD map used in the desktop trials.
      // The engine hashes its map geometry, things and player dimensions.
      static const HashData originalMap = [] {
         HashData hash(HashData::SHA1);
         hash.stringToDigest("46c6572d54deb37072957deb2102b5ef8446d486");
         return hash;
      }();
      return g_levelHash == originalMap;
   }

#ifdef __ANDROID__
   bool hiProfileLogPending = true;
   bool hiProfileLastLogged = false;

   void logHiProfile(const Bot &bot, bool enabled)
   {
      const bool changed = enabled != hiProfileLastLogged;
      if(!hiProfileLogPending && !changed)
         return;
      __android_log_print(ANDROID_LOG_INFO, "DoomScapePolicy",
         "profile=HI-NP12 enabled=%d changed=%d initial=%d map=%s leveltime=%d "
         "skill=%d goal=%d stance=%d adaptive=%d resumed=%d",
         enabled, changed, hiProfileLogPending, gamemapname, leveltime,
         static_cast<int>(gameskill), static_cast<int>(bot.goalPolicy()), Bot::stance(),
         DD_AdaptiveSkillEnabled(), DD_HiProfileRestoredCheckpoint());
      hiProfileLogPending = false;
      hiProfileLastLogged = enabled;
   }
#endif

   constexpr fixed_t kRetreatRange = 128 * FRACUNIT;
   constexpr fixed_t kTrailSpacing = 32 * FRACUNIT;
   constexpr int kCombatCommitment = TICRATE;
   constexpr int kProjectileLaneCommitment = TICRATE / 4;
   constexpr int kProjectileLaneLookahead = TICRATE / 4;
   constexpr int kCombatStall = TICRATE / 2;
   constexpr fixed_t kCombatLaneRange = 56 * FRACUNIT;
   constexpr fixed_t kCombatLaneMinimum = 32 * FRACUNIT;
   constexpr fixed_t kCombatSpeed = 8 * FRACUNIT;
   constexpr int kProjectileThreatHorizon = TICRATE / 2;
   constexpr fixed_t kProjectileDodgeMargin = 12 * FRACUNIT;

   // Frozen HI route ratings for this E1M3 layout. Edge rows store card mask,
   // source, destination and adjustment. Sector rows store mask, sector and score.
   static constexpr int hiEdges[][4] = {
      {0,24,25,-17}, {0,24,50,-10}, {0,25,24,-19}, {0,25,26,-3}, {0,26,25,-1}, {0,26,27,3},
      {0,27,26,-1}, {0,27,28,85}, {0,38,47,-3}, {0,38,175,26}, {0,38,176,-4}, {0,39,47,-4},
      {0,39,50,-2}, {0,46,47,-3}, {0,46,50,-5}, {0,47,38,-3}, {0,47,39,-4}, {0,47,46,-4},
      {0,47,49,-7}, {0,47,50,-3}, {0,48,47,4}, {0,48,49,-3}, {0,49,47,-12}, {0,49,48,3},
      {0,50,24,-10}, {0,50,39,-2}, {0,50,46,-5}, {0,50,47,-3}, {0,62,63,-16}, {0,63,62,-14},
      {0,63,64,-5}, {0,64,63,-6}, {0,64,67,-1}, {0,66,67,-7}, {0,66,68,-14}, {0,67,64,-4},
      {0,67,97,-8}, {0,97,67,-3}, {0,97,103,-4}, {0,98,99,-2}, {0,98,103,-8}, {0,98,121,-3},
      {0,99,98,-6}, {0,99,100,-2}, {0,100,99,-5}, {0,100,108,-2}, {0,101,104,-6}, {0,101,123,20},
      {0,103,97,-5}, {0,103,98,-6}, {0,104,101,-4}, {0,104,105,-5}, {0,105,104,-4}, {0,105,106,-5},
      {0,106,105,-5}, {0,106,107,-6}, {0,107,106,-5}, {0,107,110,-6}, {0,108,100,-5}, {0,108,109,-2},
      {0,109,108,-4}, {0,109,112,-4}, {0,109,114,-3}, {0,109,176,-10}, {0,110,107,-5}, {0,110,111,-6},
      {0,111,110,-4}, {0,111,112,-5}, {0,112,109,-6}, {0,112,111,-4}, {0,114,109,-4}, {0,117,118,-2},
      {0,117,121,-3}, {0,118,117,-2}, {0,118,119,-2}, {0,119,118,-2}, {0,119,120,-2}, {0,120,119,-2},
      {0,120,124,-3}, {0,121,98,-3}, {0,121,117,-3}, {0,122,123,-2}, {0,122,168,63}, {0,123,101,-2},
      {0,123,122,23}, {0,124,120,-2}, {0,124,125,-7}, {0,125,124,-9}, {0,125,126,-5}, {0,126,125,-7},
      {0,126,127,-5}, {0,127,126,-6}, {0,127,131,-8}, {0,131,127,-7}, {0,131,133,-1}, {0,131,162,87},
      {0,133,131,-1}, {0,169,168,4}, {0,175,38,25}, {0,176,38,-9}, {0,176,109,-2}, {1,7,15,-2},
      {1,7,16,-1}, {1,7,36,-1}, {1,8,19,-1}, {1,15,7,-2}, {1,16,7,-1}, {1,16,17,-1},
      {1,17,16,-1}, {1,17,18,-1}, {1,18,17,-1}, {1,18,19,-1}, {1,19,8,-1}, {1,19,18,-1},
      {1,24,25,-7}, {1,24,50,-6}, {1,25,24,-9}, {1,25,26,-2}, {1,26,25,-4}, {1,27,26,-2},
      {1,27,28,-2}, {1,27,30,41}, {1,29,30,32}, {1,30,27,-2}, {1,30,29,42}, {1,36,7,-1},
      {1,36,74,-1}, {1,38,176,-2}, {1,39,47,-2}, {1,39,50,-2}, {1,46,47,-1}, {1,46,50,-2},
      {1,47,38,-1}, {1,47,39,-2}, {1,47,46,-2}, {1,47,48,-1}, {1,47,49,-2}, {1,47,50,-2},
      {1,48,47,-2}, {1,48,49,3}, {1,49,47,-2}, {1,49,48,2}, {1,50,24,-4}, {1,50,39,-2},
      {1,50,46,-1}, {1,50,47,-2}, {1,56,58,-1}, {1,56,60,4}, {1,58,56,-1}, {1,60,56,-2},
      {1,70,71,-2}, {1,70,75,-1}, {1,71,73,-1}, {1,72,70,-1}, {1,73,71,-1}, {1,74,56,-1},
      {1,75,76,-1}, {1,76,77,-1}, {1,77,78,-1}, {1,78,79,-1}, {1,79,80,-1}, {1,80,81,-1},
      {1,81,82,-1}, {1,82,83,-1}, {1,83,72,-1}, {1,97,67,-1}, {1,98,99,-7}, {1,98,103,-2},
      {1,98,121,-2}, {1,99,98,-15}, {1,99,100,-8}, {1,100,99,-14}, {1,100,108,-4}, {1,101,104,-5},
      {1,101,123,22}, {1,103,97,-1}, {1,103,98,-2}, {1,104,101,-7}, {1,104,105,-8}, {1,105,104,-8},
      {1,105,106,-9}, {1,106,105,-8}, {1,106,107,-8}, {1,107,106,-8}, {1,107,110,-7}, {1,108,100,-11},
      {1,108,109,-2}, {1,109,108,-8}, {1,109,112,-6}, {1,109,114,-8}, {1,110,107,-4}, {1,110,111,-8},
      {1,111,110,-4}, {1,111,112,-4}, {1,112,109,-9}, {1,112,111,-3}, {1,114,109,-7}, {1,117,118,-2},
      {1,117,121,-1}, {1,118,117,-1}, {1,118,119,-2}, {1,119,118,-1}, {1,119,120,-2}, {1,120,119,-1},
      {1,120,124,-2}, {1,121,98,-1}, {1,121,117,-2}, {1,122,168,54}, {1,123,101,-1}, {1,123,122,25},
      {1,124,120,-1}, {1,124,125,-15}, {1,125,124,-8}, {1,125,126,-16}, {1,126,125,-7}, {1,126,127,-14},
      {1,127,126,-7}, {1,127,131,-15}, {1,131,127,-7}, {1,131,162,56}, {1,168,122,3}, {1,168,169,-1},
      {1,169,168,3}, {1,176,109,-2}, {2,24,25,-19}, {2,24,50,-2}, {2,25,24,-13}, {2,25,26,-1},
      {2,26,27,4}, {2,27,26,-1}, {2,38,47,-2}, {2,38,175,8}, {2,39,47,-1}, {2,39,50,-1},
      {2,46,47,-1}, {2,47,38,-2}, {2,47,39,-2}, {2,47,46,-1}, {2,47,48,-2}, {2,47,49,3},
      {2,47,50,-1}, {2,48,47,-2}, {2,48,49,-1}, {2,49,48,5}, {2,50,24,-3}, {2,67,66,-13},
      {2,67,97,-1}, {2,97,67,-2}, {2,97,103,-1}, {2,98,99,-2}, {2,98,103,-12}, {2,98,121,-7},
      {2,99,98,-2}, {2,99,100,-2}, {2,100,99,-2}, {2,100,108,-2}, {2,101,104,-2}, {2,101,123,-1},
      {2,103,97,-2}, {2,103,98,-15}, {2,104,101,-1}, {2,104,105,-1}, {2,105,104,-1}, {2,105,106,-1},
      {2,106,105,-1}, {2,106,107,-1}, {2,107,106,-1}, {2,107,110,-1}, {2,108,100,-2}, {2,108,109,-2},
      {2,109,108,-2}, {2,109,112,-1}, {2,110,107,-1}, {2,110,111,-1}, {2,111,110,-1}, {2,111,112,-1},
      {2,112,109,-1}, {2,112,111,-1}, {2,117,118,-3}, {2,117,121,-9}, {2,118,117,-3}, {2,118,119,-2},
      {2,119,118,-3}, {2,119,120,-3}, {2,120,119,-3}, {2,120,124,-3}, {2,121,98,-7}, {2,121,117,-11},
      {2,122,123,-1}, {2,123,101,-1}, {2,124,120,-3}, {2,124,125,-3}, {2,125,124,-3}, {2,125,126,-3},
      {2,126,125,-3}, {2,126,127,-3}, {2,127,126,-3}, {2,127,131,-3}, {2,128,129,5}, {2,128,135,-2},
      {2,129,128,-1}, {2,131,127,-4}, {2,131,133,-5}, {2,131,162,-2}, {2,131,165,-1}, {2,133,131,-6},
      {2,133,134,-3}, {2,134,133,-3}, {2,134,152,-2}, {2,135,128,-2}, {2,135,136,-2}, {2,136,135,-2},
      {2,136,137,-2}, {2,137,136,-2}, {2,137,138,-2}, {2,138,137,-2}, {2,138,139,-2}, {2,139,138,-2},
      {2,139,140,-2}, {2,140,139,-2}, {2,140,141,-2}, {2,141,140,-2}, {2,141,142,-2}, {2,142,141,-2},
      {2,142,143,-3}, {2,143,142,-3}, {2,143,144,-3}, {2,144,143,-3}, {2,144,145,-2}, {2,145,144,-2},
      {2,145,146,-2}, {2,146,145,-2}, {2,146,147,-2}, {2,147,146,-2}, {2,147,148,-2}, {2,148,147,-2},
      {2,148,149,-2}, {2,149,148,-2}, {2,149,150,-2}, {2,150,149,-2}, {2,150,151,-2}, {2,151,150,-2},
      {2,151,152,-2}, {2,152,134,-2}, {2,152,151,-2}, {2,153,154,-2}, {2,154,153,-2}, {2,154,166,-1},
      {2,156,158,2}, {2,158,159,3}, {2,162,131,-2}, {2,165,131,-19}, {2,166,154,14}, {2,167,165,-2},
      {2,167,166,14}, {2,169,168,-1}, {2,175,38,14}, {3,0,1,23}, {3,0,2,35}, {3,1,0,23},
      {3,2,4,37}, {3,3,5,41}, {3,4,3,38}, {3,7,15,-1}, {3,7,16,-1}, {3,8,9,-1},
      {3,9,10,-1}, {3,10,11,-1}, {3,11,12,7}, {3,12,11,11}, {3,12,13,7}, {3,13,12,8},
      {3,13,14,10}, {3,14,0,12}, {3,15,7,-1}, {3,16,17,-1}, {3,17,18,-1}, {3,18,19,-1},
      {3,19,8,-1}, {3,24,25,-16}, {3,24,50,-1}, {3,25,24,-9}, {3,26,25,-1}, {3,26,27,-1},
      {3,27,26,-1}, {3,27,28,-2}, {3,27,30,24}, {3,28,27,1}, {3,29,30,36}, {3,30,27,-1},
      {3,30,29,25}, {3,36,7,-1}, {3,36,37,-2}, {3,37,36,-2}, {3,37,56,-2}, {3,38,47,-1},
      {3,38,175,-2}, {3,38,176,-1}, {3,39,47,-1}, {3,46,47,-1}, {3,47,38,-2}, {3,47,48,-1},
      {3,47,50,-1}, {3,48,47,-1}, {3,48,49,16}, {3,50,39,-1}, {3,50,47,-1}, {3,56,37,-2},
      {3,56,58,-1}, {3,56,60,-1}, {3,56,73,2}, {3,56,74,-1}, {3,58,56,-1}, {3,60,56,6},
      {3,61,60,5}, {3,63,64,-1}, {3,64,63,-1}, {3,64,67,-1}, {3,67,64,-1}, {3,67,69,-1},
      {3,67,97,-1}, {3,69,61,4}, {3,69,67,-1}, {3,70,71,-2}, {3,70,72,-1}, {3,70,75,-1},
      {3,71,70,2}, {3,71,73,-1}, {3,72,70,-1}, {3,72,87,-1}, {3,73,56,-1}, {3,73,71,2},
      {3,74,56,-1}, {3,75,76,-1}, {3,76,77,-2}, {3,77,76,-1}, {3,77,78,-2}, {3,78,79,-2},
      {3,79,80,-2}, {3,80,81,-2}, {3,81,82,-2}, {3,82,83,-2}, {3,83,72,-1}, {3,84,86,-1},
      {3,84,90,-1}, {3,85,86,-1}, {3,85,95,-1}, {3,86,84,-1}, {3,86,85,-1}, {3,87,72,-1},
      {3,87,88,-1}, {3,88,87,-1}, {3,88,89,-1}, {3,89,88,-1}, {3,89,90,-1}, {3,90,84,-1},
      {3,90,89,-1}, {3,91,92,12}, {3,91,96,3}, {3,92,91,-1}, {3,95,85,-1}, {3,95,96,-3},
      {3,96,91,5}, {3,96,95,-3}, {3,97,67,-1}, {3,97,103,-1}, {3,98,103,-3}, {3,98,121,-2},
      {3,99,98,-1}, {3,100,99,-1}, {3,103,97,-1}, {3,103,98,-3}, {3,108,100,-1}, {3,109,108,-1},
      {3,109,114,-1}, {3,114,109,-1}, {3,117,118,-2}, {3,117,121,-3}, {3,118,117,-2}, {3,118,119,-2},
      {3,119,118,-2}, {3,119,120,-2}, {3,120,119,-2}, {3,120,124,-2}, {3,121,98,-2}, {3,121,117,-3},
      {3,124,120,-2}, {3,124,125,-2}, {3,125,124,-2}, {3,125,126,-2}, {3,126,125,-2}, {3,126,127,-2},
      {3,127,126,-2}, {3,127,131,-2}, {3,128,135,-1}, {3,131,127,-2}, {3,131,133,-1}, {3,131,162,-1},
      {3,131,165,-20}, {3,133,131,-1}, {3,133,134,-2}, {3,134,133,-2}, {3,134,152,-1}, {3,135,128,-1},
      {3,135,136,-1}, {3,136,135,-1}, {3,136,137,-1}, {3,137,136,-1}, {3,137,138,-1}, {3,138,137,-1},
      {3,138,139,-1}, {3,139,138,-1}, {3,139,140,-1}, {3,140,139,-1}, {3,140,141,-1}, {3,141,140,-1},
      {3,141,142,-1}, {3,142,141,-1}, {3,142,143,-1}, {3,143,142,-1}, {3,143,144,-1}, {3,144,143,-1},
      {3,144,145,-1}, {3,145,144,-1}, {3,145,146,-1}, {3,146,145,-1}, {3,146,147,-1}, {3,147,146,-1},
      {3,147,148,-1}, {3,148,147,-1}, {3,148,149,-1}, {3,149,148,-1}, {3,149,150,-2}, {3,150,149,-2},
      {3,150,151,-1}, {3,151,150,-1}, {3,151,152,-1}, {3,152,134,-1}, {3,152,151,-1}, {3,153,154,-15},
      {3,154,153,-17}, {3,154,166,-1}, {3,162,131,-1}, {3,165,131,-15}, {3,165,167,-1}, {3,166,154,14},
      {3,167,165,-1}, {3,167,166,13}, {3,175,38,-2}, {3,176,109,-1}
   };
   static constexpr int hiSectors[][3] = {
      {0,24,-31}, {0,25,-20}, {0,27,87}, {0,28,85}, {0,38,3}, {0,39,-11},
      {0,46,-18}, {0,47,-11}, {0,48,17}, {0,49,-11}, {0,50,-10}, {0,62,-37},
      {0,63,-18}, {0,64,-5}, {0,66,-2}, {0,68,-62}, {0,97,-25}, {0,98,-20},
      {0,99,-3}, {0,100,-3}, {0,101,-12}, {0,103,-7}, {0,104,-7}, {0,105,-7},
      {0,106,-7}, {0,107,-8}, {0,108,-3}, {0,109,-21}, {0,110,-8}, {0,111,-7},
      {0,112,-7}, {0,114,-3}, {0,117,-3}, {0,118,-3}, {0,119,-3}, {0,120,-3},
      {0,121,-3}, {0,122,41}, {0,123,19}, {0,124,-9}, {0,125,-8}, {0,126,-7},
      {0,127,-9}, {0,131,27}, {0,133,-1}, {0,162,87}, {0,168,72}, {0,169,4},
      {0,175,38}, {0,176,-13}, {1,0,16}, {1,2,-1}, {1,3,-1}, {1,4,-1},
      {1,7,-2}, {1,8,-1}, {1,9,-1}, {1,10,-1}, {1,11,-1}, {1,12,-1},
      {1,13,-1}, {1,14,-1}, {1,15,-2}, {1,16,-1}, {1,17,-1}, {1,18,-2},
      {1,19,-2}, {1,24,-13}, {1,25,-10}, {1,26,-3}, {1,27,17}, {1,28,-2},
      {1,29,48}, {1,30,51}, {1,36,-1}, {1,38,-5}, {1,39,-2}, {1,46,-2},
      {1,47,-3}, {1,48,4}, {1,49,3}, {1,50,-6}, {1,56,-6}, {1,58,-1},
      {1,67,-6}, {1,70,15}, {1,71,-2}, {1,72,-1}, {1,73,-1}, {1,74,-1},
      {1,75,-1}, {1,76,-1}, {1,77,-1}, {1,78,-1}, {1,79,-1}, {1,80,-1},
      {1,81,-1}, {1,82,-1}, {1,83,-1}, {1,87,-1}, {1,88,-1}, {1,89,-1},
      {1,90,-1}, {1,97,-1}, {1,98,-44}, {1,99,-15}, {1,100,-14}, {1,101,-42},
      {1,103,-2}, {1,104,-10}, {1,105,-10}, {1,106,-10}, {1,107,-9}, {1,108,-10},
      {1,109,-27}, {1,110,-7}, {1,111,-7}, {1,112,-7}, {1,114,-11}, {1,117,-2},
      {1,118,-2}, {1,119,-2}, {1,120,-2}, {1,121,-2}, {1,122,41}, {1,123,22},
      {1,124,-14}, {1,125,-16}, {1,126,-21}, {1,127,-15}, {1,131,7}, {1,162,56},
      {1,168,63}, {1,169,1}, {1,175,2}, {1,176,-2}, {2,24,-17}, {2,25,-24},
      {2,26,1}, {2,27,55}, {2,38,13}, {2,39,-2}, {2,46,-29}, {2,47,-2},
      {2,48,5}, {2,49,2}, {2,50,-3}, {2,66,-43}, {2,67,-26}, {2,68,-25},
      {2,97,-2}, {2,98,-33}, {2,99,-2}, {2,100,-2}, {2,101,-2}, {2,103,-12},
      {2,104,-2}, {2,105,-2}, {2,106,-2}, {2,107,-2}, {2,108,-2}, {2,109,-2},
      {2,110,-2}, {2,111,-2}, {2,112,-2}, {2,117,-12}, {2,118,-4}, {2,119,-4},
      {2,120,-4}, {2,121,-11}, {2,122,-1}, {2,123,-1}, {2,124,-4}, {2,125,-4},
      {2,126,-4}, {2,127,-7}, {2,128,44}, {2,129,5}, {2,131,-18}, {2,133,-6},
      {2,134,-3}, {2,135,-2}, {2,136,-2}, {2,137,-2}, {2,138,-2}, {2,139,-3},
      {2,140,-3}, {2,141,-3}, {2,142,-4}, {2,143,-3}, {2,144,-4}, {2,145,-3},
      {2,146,-3}, {2,147,-3}, {2,148,-3}, {2,149,-3}, {2,150,-3}, {2,151,-3},
      {2,152,-3}, {2,153,-2}, {2,154,18}, {2,158,2}, {2,159,16}, {2,162,-2},
      {2,165,-13}, {2,166,14}, {2,167,8}, {2,168,-1}, {2,169,-1}, {2,175,15},
      {3,0,33}, {3,1,23}, {3,2,36}, {3,3,41}, {3,4,38}, {3,5,41},
      {3,7,-2}, {3,8,-1}, {3,9,-1}, {3,10,-1}, {3,11,7}, {3,12,7},
      {3,13,8}, {3,14,12}, {3,15,-1}, {3,16,-1}, {3,17,-1}, {3,18,-1},
      {3,19,-1}, {3,24,-14}, {3,25,-16}, {3,26,-2}, {3,27,19}, {3,28,-1},
      {3,29,25}, {3,30,35}, {3,36,-2}, {3,37,-2}, {3,38,-3}, {3,39,-1},
      {3,46,-1}, {3,47,-3}, {3,48,8}, {3,49,16}, {3,50,-2}, {3,56,11},
      {3,58,-1}, {3,60,6}, {3,61,4}, {3,63,-1}, {3,64,-2}, {3,67,-6},
      {3,69,-1}, {3,70,19}, {3,71,1}, {3,72,-2}, {3,73,2}, {3,74,-1},
      {3,75,-1}, {3,76,-2}, {3,77,-2}, {3,78,-2}, {3,79,-2}, {3,80,-2},
      {3,81,-2}, {3,82,-2}, {3,83,-2}, {3,84,-2}, {3,85,-2}, {3,86,-2},
      {3,87,-2}, {3,88,-2}, {3,89,-2}, {3,90,-2}, {3,91,8}, {3,92,50},
      {3,95,-3}, {3,96,4}, {3,97,-2}, {3,98,-21}, {3,99,-1}, {3,100,-1},
      {3,103,-3}, {3,108,-1}, {3,109,-1}, {3,114,-1}, {3,117,-3}, {3,118,-2},
      {3,119,-2}, {3,120,-3}, {3,121,-3}, {3,124,-3}, {3,125,-3}, {3,126,-3},
      {3,127,-3}, {3,128,25}, {3,131,-10}, {3,133,-2}, {3,134,-2}, {3,135,-1},
      {3,136,-1}, {3,137,-1}, {3,138,-1}, {3,139,-1}, {3,140,-1}, {3,141,-1},
      {3,142,-1}, {3,143,-2}, {3,144,-2}, {3,145,-2}, {3,146,-2}, {3,147,-2},
      {3,148,-2}, {3,149,-2}, {3,150,-2}, {3,151,-2}, {3,152,-2}, {3,153,-25},
      {3,154,21}, {3,162,-1}, {3,165,-21}, {3,166,12}, {3,167,9}, {3,175,9},
      {3,176,-1}
   };

   int hiProbeKeys, hiProbeSource, hiProbeBaseline;
   int hiRouteRating(const sector_t *floor) {
      if(!floor) return 0;
      const int to=floor-::sectors;
      int score=0;
      for(const auto &r:hiSectors)
         if(r[0]==hiProbeKeys && r[1]==to){score=r[2];break;}
      for(const auto &r:hiEdges)
         if(r[0]==hiProbeKeys && r[1]==hiProbeSource && r[2]==to){score+=r[3];break;}
      return score;
   }

   bool hiInspectingAlternative=false;
   struct HiSpecialRoute {
      const sector_t *gate,*approach,*lift;
      const line_t *raise,*cross,*call;
      const BSubsec *target;
      const sector_t *destination;
      const line_t *action;
      int next, until, stage, attempts;
   } hiSpecialRoute;
   static void findHiSpecialRoutes()
   {
      hiSpecialRoute={};
      auto &q=hiSpecialRoute;
      for(int i=0;i<numsectors;i++)
      {
         const auto &s=sectors[i];
         if(!P_IsSecret(&s) || s.tag<=0) continue;
         for(int j=0;j<numlines;j++)
         {
            const auto &trigger=lines[j];
            if(trigger.tag!=s.tag || !trigger.frontsector) continue;
            // A repeatable use lift is best boarded at its low stop.
            if(trigger.special==62 && trigger.backsector==&s &&
               s.srf.floor.height>trigger.frontsector->srf.floor.height+24*FRACUNIT)
            {q.lift=&s;q.call=&trigger;}
            // Walk-open door embedded in a sunken tagged approach. Look for
            // a remote raise-to-next-floor switch controlling the approach.
            if(trigger.special!=2 || trigger.frontsector!=trigger.backsector ||
               trigger.frontsector->tag<=0 ||
               trigger.frontsector->srf.floor.height+24*FRACUNIT>=s.srf.floor.height) continue;
            bool adjacent=false;
            for(int k=0;k<s.linecount;k++)
               if(s.lines[k]->frontsector==trigger.frontsector || s.lines[k]->backsector==trigger.frontsector)
                  adjacent=true;
            if(!adjacent) continue;
            for(int k=0;k<numlines;k++)
               if(lines[k].special==20 && lines[k].tag==trigger.frontsector->tag)
               {q.gate=&s;q.approach=trigger.frontsector;q.raise=&lines[k];q.cross=&trigger;}
         }
      }
   }
   struct HiRouteSearch {
      Bot *bot;
      const sector_t *dest;
      const line_t *line;
      const line_t *hit;
   };
   static bool hiRouteGoal(const BSubsec &candidate,BotPathEnd &end,void *data)
   {
      auto &s=*static_cast<HiRouteSearch *>(data);
      if(!botMap->hasValidMid(candidate)) return false;
      auto sec=R_PointInSubsector(candidate.mid.x,candidate.mid.y)->sector;
      if(s.dest)
      {
         if(sec!=s.dest) return false;
         end.kind=BotPathEnd::KindCoord;
         end.coord=candidate.mid;
         return true;
      }
      if(s.line && EV_IsSwitchSpecial(*s.line))
      {
         auto entry=candidate.linelist.find(s.line);
         if(entry==candidate.linelist.end() || !B_checkSwitchReach(entry->second,*s.line)) return false;
         s.hit=s.line;
      }
      else if(s.line)
      {
         for(const auto &edge:candidate.neighs)
            if(edge.line && edge.line->specline==s.line && edge.otherss &&
               botMap->canPass(candidate,*edge.otherss,players[consoleplayer].mo->height))
               s.hit=s.line;
         if(!s.hit) return false;
      }
      else return false;
      end.kind=BotPathEnd::KindWalkLine;
      end.walkLine=s.hit;
      return true;
   }
   static int hiTriggerDistance(const line_t *l,const v2fixed_t &origin)
   {
      if(!l) return D_MAXINT;
      return (B_ProjectionOnSegment(origin,v2fixed_t(*l->v1),v2fixed_t(l->dx,l->dy),0)-origin).chebabs()/FRACUNIT;
   }


   // Use free planning windows. Keep search budgets separate for each life.
   struct HiArmorOpening {
      int probe, armorTries;
      const line_t *lift;
      const sector_t *deck;
   } hiArmor;
   static void findHiArmorLift()
   {
      hiArmor={};
      // A repeatable lift with a substantial armor pickup on its deck.
      for(int n=0;n<numlines;n++)
      {
         auto &l=lines[n];
         if(l.special!=62 || !l.frontsector || !l.backsector || l.tag<=0 ||
            l.tag!=l.backsector->tag || P_IsSecret(l.backsector)) continue;
         for(auto a=l.backsector->thinglist;a;a=a->snext)
         {
            if(!(a->flags&MF_SPECIAL) || !a->info) continue;
            auto fx=a->info->pickupfx ? a->info->pickupfx : E_PickupFXForSprNum(a->sprite);
            if(!fx)continue;
            for(unsigned j=0;j<fx->numEffects;j++)
            {
               auto e=fx->effects[j];
               if(e && e->getInt("class",ITEMFX_NONE)==ITEMFX_ARMOR &&
                  !(a->flags&MF_COUNTITEM)) { hiArmor.lift=&l;hiArmor.deck=l.backsector;return; }
            }
         }
      }
   }
   struct HiSecretSearch {
      int retry, attempts, lastCount, lastKeys, until, reexit;
      int liftBoardingTics;
      unsigned objectiveEpoch;
      const sector_t *manual;
   } hiSecrets;
   static void findHiManualSecret()
   {
      hiSecrets={};
      // A tagged secret door can have different actions on opposite sides.
      for(int n=0;n<numsectors;++n)
      {
         const sector_t &s=sectors[n];
         if(!P_IsSecret(&s) || s.tag<=0) continue;
         for(int j=0;j<s.linecount;j++)
         {
            const line_t *l=s.lines[j];
            if(l->backsector==&s && l->special==1) hiSecrets.manual=&s;
         }
      }
   }
   bool isHiKeyPickup(const Mobj *actor)
   {
      if(!actor || !(actor->flags & MF_SPECIAL) || !actor->info) return false;
      const auto fx=actor->info->pickupfx ? actor->info->pickupfx : E_PickupFXForSprNum(actor->sprite);
      if(!fx) return false;
      for(unsigned i=0;i<fx->numEffects;++i)
         for(size_t j=0;j<E_GetNumKeyItems();++j)
            if(fx->effects[i] && fx->effects[i]==E_KeyItemForIndex(j)) return true;
      return false;
   }

   // E1M3 has 177 sectors. These observations belong to the active life.
   std::bitset<177> hiVisitedSectors;
   bool hiProfileActive = false;
   int hiKeys = 0;

   bool hiVisited(const sector_t *sector)
   {
      return sector && unsigned(sector - ::sectors) < hiVisitedSectors.size() &&
             hiVisitedSectors[sector - ::sectors];
   }

   void resetHiNavigation()
   {
      hiProfileActive = false;
      hiVisitedSectors.reset();
      hiKeys = 0;
      hiSpecialRoute = {};
      hiArmor = {};
      hiSecrets = {};
   }

   struct FloorEscapeSearch
   {
      const BNeigh *blocked;
      const sector_t *excludedDry;
      fixed_t height;
      int group;
   };

   struct FloorTransitRouteGuard
   {
      const player_t *player = nullptr;
      const sector_t *previousDry = nullptr;
      const line_t *selectedAction = nullptr;
      const sector_t *waitFloor = nullptr;
      const sector_t *waitCeiling = nullptr;
      int poolGroup = -1;
      int poolDamage = 0;
      int poolDamageMask = 0;
      int poolLeakiness = 0;
      int poolFlags = 0;
      int landingGuardUntil = 0;
      int damageTaken = 0;
      bool poolValid = false;
   };

   struct FloorGoalSearch
   {
      const BSubsec *goal;
      BotPathEnd end;
      Bot *bot;
   };

   bool resumeFloorGoal(const BSubsec &subsector, BotPathEnd &goal, void *data)
   {
      const auto &search = *static_cast<const FloorGoalSearch *>(data);
      if(&subsector != search.goal || !botMap->hasValidMid(subsector) ||
         (search.end.kind == BotPathEnd::KindWalkLine && !search.end.walkLine))
         return false;
      goal = search.end;
      return true;
   }

   bool canCrossFloorEscapeEdge(const BNeigh &edge, void *data)
   {
      const auto &search = *static_cast<const FloorEscapeSearch *>(data);
      if(!edge.myss || !edge.otherss || !botMap->hasValidMid(*edge.myss) ||
         !botMap->hasValidMid(*edge.otherss))
         return false;
      const sector_t *floor = edge.otherss->msector->getFloorSector();
      if(&edge == search.blocked || !edge.d || !floor || floor->groupid != search.group ||
         (floor->damageflags & SDMG_EXITLEVEL))
         return false;

      // Ordinary walkover triggers can lead to dry ground. Exits and teleports
      // take control of the level or invalidate the route's destination.
      const line_t *line = edge.line ? edge.line->specline : nullptr;
      if(line && (line->portal || (line->flags & ML_BLOCKING) ||
                  (line->special && (EV_IsTeleportationSpecial(*line) ||
                   exitGoal(EV_ActionForSpecialOrGen(line->special)).stage))))
         return false;

      return botMap->canPassNow(*edge.myss, *edge.otherss, search.height) &&
             botMap->canPassNow(*edge.otherss, *edge.myss, search.height);
   }

   bool isDryFloor(v2fixed_t point, const sector_t *floor)
   {
      if(!floor || floor->damage > 0 || (floor->damageflags & SDMG_EXITLEVEL))
         return false;
      if(comp[comp_terrain])
         return true;
      const ETerrain *terrain = E_GetTerrainTypeForPt(point.x, point.y, surf_floor);
      return demo_version < terrain->minversion || terrain->damageamount <= 0;
   }

   bool floorHasDryClearance(v2fixed_t point, fixed_t radius)
   {
      for(const int x : { -1, 1 })
      {
         for(const int y : { -1, 1 })
         {
            const v2fixed_t corner = point + v2fixed_t{ radius * x, radius * y };
            if(!isDryFloor(corner, P_ExtremeSectorAtPoint(corner.x, corner.y, surf_floor)))
               return false;
         }
      }
      return true;
   }

   bool dryFloorGoal(const BSubsec &subsector, BotPathEnd &goal, void *data)
   {
      const auto &search = *static_cast<const FloorEscapeSearch *>(data);
      if(!botMap->hasValidMid(subsector))
         return false;
      const v2fixed_t point = subsector.mid;
      // The radius-expanded bot map can model the dry step while the
      // player's center is still over slime. Validate the actual floor.
      const sector_t *floor = P_ExtremeSectorAtPoint(point.x, point.y, surf_floor);
      if(!floor || floor == search.excludedDry || floor->groupid != search.group || !isDryFloor(point, floor))
         return false;

      goal.kind = BotPathEnd::KindCoord;
      goal.coord = point;
      return true;
   }

   bool floorDamageCanHurt(const player_t &player, int damage, bool endsGodMode = false)
   {
      const bool godMode = (player.cheats & CF_GODMODE) && !endsGodMode;
      return damage > 0 && !(godMode && !comp[comp_god]) &&
             (damage >= 1000 || (!godMode && !player.powers[pw_invulnerability]));
   }

   bool isTakingFloorDamage(const player_t &player, const sector_t *floor)
   {
      if(!enable_nuke)
         return false;

      const Mobj &mo = *player.mo;
      if(!floor || (floor->damageflags & SDMG_EXITLEVEL))
         return false;

      // Match the engine's contact and suit checks without drawing from its
      // damage RNG or waiting for the next scheduled damage tic.
      if(mo.z == floor->srf.floor.height && (!player.powers[pw_ironfeet] || floor->leakiness > 0) &&
         floorDamageCanHurt(player, floor->damage, comp[comp_god] && (floor->damageflags & SDMG_ENDGODMODE)))
         return true;

      const fixed_t terrainFloor = full_demo_version < make_full_version(339, 21) ?
                                   mo.subsector->sector->srf.floor.height : mo.zref.floor;
      return mo.z == terrainFloor && !comp[comp_terrain] &&
             floorDamageCanHurt(player, E_GetThingFloorType(player.mo, true)->damageamount);
   }

   bool floorWouldHurtAt(const player_t &player, v2fixed_t point, const sector_t *floor)
   {
      if(!floor || (floor->damageflags & SDMG_EXITLEVEL))
         return false;
      if(floor->damage > 0 && (!player.powers[pw_ironfeet] || floor->leakiness > 0) &&
         floorDamageCanHurt(player, floor->damage,
                            comp[comp_god] && (floor->damageflags & SDMG_ENDGODMODE)))
         return true;
      if(comp[comp_terrain])
         return false;
      const ETerrain *terrain = E_GetTerrainTypeForPt(point.x, point.y, surf_floor);
      return terrain && demo_version >= terrain->minversion &&
             floorDamageCanHurt(player, terrain->damageamount);
   }

   bool isOrdinaryTransitEdge(const BNeigh &edge, const player_t &player)
   {
      if(!edge.myss || !edge.otherss || !botMap->hasValidMid(*edge.myss) ||
         !botMap->hasValidMid(*edge.otherss))
         return false;

      const line_t *line = edge.line ? edge.line->specline : nullptr;
      return (!line || (!line->portal && !(line->flags & ML_BLOCKING) && !line->special)) &&
             botMap->canPassNow(*edge.myss, *edge.otherss, player.mo->height) &&
             botMap->canPassNow(*edge.otherss, *edge.myss, player.mo->height);
   }

   bool isDryTransitRefuge(const BSubsec &subsector, const sector_t *excluded,
                           const player_t &player)
   {
      if(!botMap->hasValidMid(subsector))
         return false;
      const v2fixed_t point = subsector.mid;
      const sector_t *floor = P_ExtremeSectorAtPoint(point.x, point.y, surf_floor);
      return floor && floor != excluded && floor->groupid == player.mo->groupid &&
             isDryFloor(point, floor) && floorHasDryClearance(point, player.mo->radius);
   }

   bool hasNearbyDryTransitExit(const BSubsec &source, const sector_t *excluded,
                                const player_t &player)
   {
      constexpr fixed_t maxDistance = 512 * FRACUNIT;
      if(!botMap->hasValidMid(source))
         return false;

      for(const BNeigh &first : source.neighs)
      {
         if(first.myss != &source || !first.otherss || !isOrdinaryTransitEdge(first, player))
            continue;
         const fixed_t firstDistance = (first.otherss->mid - source.mid).sqrtabs();
         if(firstDistance > maxDistance)
            continue;
         if(isDryTransitRefuge(*first.otherss, excluded, player))
            return true;

         for(const BNeigh &second : first.otherss->neighs)
         {
            if(second.myss != first.otherss || !second.otherss || second.otherss == &source ||
               !isOrdinaryTransitEdge(second, player))
               continue;
            const fixed_t distance = firstDistance + (second.otherss->mid - first.otherss->mid).sqrtabs();
            if(distance <= maxDistance && isDryTransitRefuge(*second.otherss, excluded, player))
               return true;
         }
      }
      return false;
   }

   bool matchesFloorTransitPool(const sector_t &floor, const FloorTransitRouteGuard &guard)
   {
      const int flags = floor.damageflags & (SDMG_IGNORESUIT | SDMG_ENDGODMODE | SDMG_EXITLEVEL);
      return floor.groupid == guard.poolGroup && floor.damage == guard.poolDamage &&
             floor.damagemask == guard.poolDamageMask && floor.leakiness == guard.poolLeakiness &&
             flags == guard.poolFlags;
   }

   bool isImmediateLiveTransit(const BNeigh &edge, const FloorTransitRouteGuard &guard)
   {
      if(!guard.player || !edge.myss || !edge.otherss ||
         edge.myss != &botMap->pointInSubsector(v2fixed_t(*guard.player->mo)))
         return false;

      const sector_t *floor = edge.otherss->msector->getFloorSector();
      if(floor && floor == guard.waitFloor)
      {
         const PlatThinker *plat = thinker_cast<const PlatThinker *>(floor->srf.floor.data);
         if(plat && plat->status != PlatThinker::in_stasis)
            return true;
      }

      const sector_t *ceiling = edge.otherss->msector->getCeilingSector();
      if(ceiling && ceiling == guard.waitCeiling)
      {
         const VerticalDoorThinker *door = thinker_cast<const VerticalDoorThinker *>(
            ceiling->srf.ceiling.data);
         if(door && (door->direction == plat_up || door->direction == plat_down ||
                     door->direction == plat_special || door->topcountdown > 0))
            return true;
      }
      return false;
   }

   bool canTraverseAfterFloorLanding(const BNeigh &edge, const FloorTransitRouteGuard &guard)
   {
      if(!guard.poolValid || !guard.landingGuardUntil || leveltime >= guard.landingGuardUntil)
         return true;
      if(!guard.player || !edge.myss || !edge.otherss || !botMap->hasValidMid(*edge.myss) ||
         !botMap->hasValidMid(*edge.otherss))
         return false;

      const sector_t *floor = edge.otherss->msector->getFloorSector();
      if(!floor || !matchesFloorTransitPool(*floor, guard) ||
         !floorWouldHurtAt(*guard.player, edge.otherss->mid, floor))
         return true;
      if(guard.damageTaken >= 12)
         return false;

      const line_t *line = edge.line ? edge.line->specline : nullptr;
      const bool selectedAction = line && line == guard.selectedAction && line->special;
      return selectedAction || isImmediateLiveTransit(edge, guard) ||
             hasNearbyDryTransitExit(*edge.otherss, guard.previousDry, *guard.player);
   }

   bool hasIrreversibleDamageEntry(const BotPath &path, const player_t &player)
   {
      for(const BNeigh *edge : path.inv)
      {
         if(!edge || !edge->myss || !edge->otherss ||
            !botMap->hasValidMid(*edge->myss) || !botMap->hasValidMid(*edge->otherss))
            return true;
         const BSubsec &destination = *edge->otherss;
         const sector_t *floor = destination.msector->getFloorSector();
         if(floorWouldHurtAt(player, destination.mid, floor) &&
            (!botMap->canPass(destination, *edge->myss, player.mo->height) ||
             !botMap->canPassNow(destination, *edge->myss, player.mo->height)))
            return true;
      }
      return false;
   }

   struct NavigationNudgeSearch
   {
      const BSubsec *source;
      const BSubsec *blockedFirstStep;
      const BSubsec *repeatFailedSource;
      const BNeigh *repeatFailedFirstEdge;
      v2fixed_t origin;
      fixed_t height;
   };

   int64_t positionDistance(v2fixed_t a, v2fixed_t b)
   {
      const int64_t dx = static_cast<int64_t>(a.x) - b.x;
      const int64_t dy = static_cast<int64_t>(a.y) - b.y;
      return std::max(dx < 0 ? -dx : dx, dy < 0 ? -dy : dy);
   }

   bool nudgeCanTraverse(const BNeigh &edge, void *data)
   {
      const auto &search = *static_cast<const NavigationNudgeSearch *>(data);
      if(!edge.myss || !edge.otherss || !botMap->hasValidMid(*edge.myss) ||
         !botMap->hasValidMid(*edge.otherss))
         return false;
      if(edge.myss == search.source && edge.otherss == search.blockedFirstStep)
         return false;
      if(search.repeatFailedSource && search.repeatFailedFirstEdge && edge.myss == search.source)
      {
         const BNeigh &failed = *search.repeatFailedFirstEdge;
         const bool sameLineDirection = edge.line && failed.line &&
            edge.line->specline && edge.line->specline == failed.line->specline &&
            edge.myss->msector == failed.myss->msector &&
            edge.otherss->msector == failed.otherss->msector;
         if(&edge == search.repeatFailedFirstEdge || sameLineDirection)
            return false;
      }
      const line_t *line = edge.line ? edge.line->specline : nullptr;
      const sector_t &floor = *edge.otherss->msector->getFloorSector();
      return (!line || !line->special) && !floor.damage && !(floor.damageflags & SDMG_EXITLEVEL) &&
             positionDistance(search.origin, edge.otherss->mid) <= 320 * FRACUNIT &&
             botMap->canPassNow(*edge.myss, *edge.otherss, search.height) &&
             botMap->canPassNow(*edge.otherss, *edge.myss, search.height);
   }

   bool nudgeWaypoint(const BSubsec &sector, BotPathEnd &goal, void *data)
   {
      const auto &search = *static_cast<const NavigationNudgeSearch *>(data);
      if(!botMap->hasValidMid(sector) || &sector == search.source ||
         positionDistance(search.origin, sector.mid) < 72 * FRACUNIT)
         return false;
      goal.kind = BotPathEnd::KindRecovery;
      goal.coord = sector.mid;
      return true;
   }
}

Bot::NavigationNudge Bot::tryNavigationNudge()
{
   const bool activeRouteWait = m_routeActionIntent || hasLiveRouteWait();
   const bool recentCombat = m_lastCombatTic >= 0 && leveltime - m_lastCombatTic < 2 * TICRATE;
   int deferReason = 0;
   const char *deferText = nullptr;
   if(!active || pl != &players[consoleplayer])
      deferReason = 1, deferText = "inactive";
   else if(wallpaperBotInCombat || recentCombat)
      deferReason = 2, deferText = "combat";
   else if(pl->damagecount)
      deferReason = 3, deferText = "damage";
   else if(gametic < m_userInputTimeout)
      deferReason = 4, deferText = "user-input";
   else if(m_combatSupplyActive)
      deferReason = 7, deferText = "combat-supply";
   else if(activeRouteWait)
      deferReason = 5, deferText = "route-wait";
   else if(m_deepPromise.isActive())
      deferReason = 6, deferText = "deep-promise";
   if(deferReason)
   {
      if(deferReason != m_repeatLastDeferReason)
      {
         const int goal = m_repeatRouteAttempt.goal.destination && botMap ?
            eindex(m_repeatRouteAttempt.goal.destination - &botMap->ssectors[0]) : -1;
         const int source = m_repeatRouteAttempt.source && botMap ?
            eindex(m_repeatRouteAttempt.source - &botMap->ssectors[0]) : -1;
         const int first = m_repeatRouteAttempt.firstEdge &&
                           m_repeatRouteAttempt.firstEdge->otherss && botMap ?
            eindex(m_repeatRouteAttempt.firstEdge->otherss - &botMap->ssectors[0]) : -1;
         fprintf(stderr, "DoomScape: repeat-recovery defer reason=%s goal=%d source=%d first=%d\n",
                 deferText, goal, source, first);
         m_repeatLastDeferReason = deferReason;
      }
      return NavigationNudge::Deferred;
   }
   m_repeatLastDeferReason = 0;

   refreshRepeatRecovery(true);
   recordRepeatRouteAttempt();

   const v2fixed_t origin(*pl->mo);
   const auto &source = botMap->pointInSubsector(origin);
   const BSubsec *blockedFirstStep = nullptr;
   const BSubsec *repeatFailedSource = nullptr;
   const BNeigh *repeatFailedFirstEdge = nullptr;
   if(m_hasPath)
   {
      for(const BNeigh *edge : m_path.inv)
      {
         if(edge && edge->myss == &source && edge->otherss)
         {
            blockedFirstStep = edge->otherss;
            break;
         }
      }
   }

   if(m_repeatRouteBlock.valid && m_repeatRouteBlock.goal.policyEpoch == m_policyObjectiveEpoch &&
      positionDistance(source.mid, m_repeatRouteBlock.source->mid) <= 256 * FRACUNIT)
   {
      repeatFailedSource = m_repeatRouteBlock.source;
      repeatFailedFirstEdge = m_repeatRouteBlock.firstEdge;
   }

   NavigationNudgeSearch search { &source, blockedFirstStep, repeatFailedSource,
                                  repeatFailedFirstEdge,
                                  origin, pl->mo->height };
   BotPath alternative;
   LevelStateStack::SetKeyPlayer(pl);
   if(!m_finder.FindNextGoal(origin, alternative, false, nudgeWaypoint, &search, nudgeCanTraverse))
      return NavigationNudge::NoAlternateRoute;

   settleRetainedCompletionEvents();
   B_EmptyTableAndDelete(goalTable);
   B_EmptyTableAndDelete(goalEvents);
   if(!m_deepPromise.pending)
      m_deepPromise.clear();
   // This short recovery route must not discard the policy goal it interrupted.
   m_policyInterrupted = m_policyDestination != nullptr;
   m_path = std::move(alternative);
   m_hasPath = true;
   m_goalRetrySS = nullptr;
   m_runfast = false;
   m_lostPathSS = nullptr;
   wallpaperNudgeDeadline = leveltime + 8 * TICRATE;
   return NavigationNudge::Rerouted;
}

bool Bot::hasLiveRouteWait() const
{
   if(!m_routeActionIntent)
      return false;
   if(m_routeWaitFloor)
   {
      const PlatThinker *plat = thinker_cast<const PlatThinker *>(m_routeWaitFloor->srf.floor.data);
      if(plat && plat->status != PlatThinker::in_stasis)
         return true;
   }
   if(m_routeWaitCeiling)
   {
      const VerticalDoorThinker *door = thinker_cast<const VerticalDoorThinker *>(
         m_routeWaitCeiling->srf.ceiling.data);
      if(door && (door->direction == plat_up || door->direction == plat_down ||
                  door->direction == plat_special || door->topcountdown > 0))
         return true;
   }
   return false;
}

bool Bot::sameRepeatGoalKey(const RepeatGoalKey &a, const RepeatGoalKey &b) const
{
   if(a.destination != b.destination || a.actor != b.actor || a.secret != b.secret ||
      a.policyEpoch != b.policyEpoch || a.kind != b.kind)
      return false;
   if(a.kind == BotPathEnd::KindWalkLine)
      return a.line == b.line;
   // A moving policy actor keeps its identity and objective epoch.
   return a.actor || a.secret || a.coord == b.coord;
}

bool Bot::currentRepeatGoalKey(RepeatGoalKey &key) const
{
   if(m_path.end.kind == BotPathEnd::KindRecovery)
   {
      if(m_repeatRouteAttempt.valid)
      {
         key = m_repeatRouteAttempt.goal;
         return true;
      }
      if(m_repeatRouteBlock.valid)
      {
         key = m_repeatRouteBlock.goal;
         return true;
      }
      return false;
   }
   if(!m_path.last)
      return false;

   key = {};
   key.policyEpoch = m_policyObjectiveEpoch; // item 1 owns this stable objective serial
   key.actor = m_policyDeadline ? m_policyActor : nullptr;
   key.secret = m_policyDeadline ? m_policySecret : nullptr;
   key.destination = m_policyDeadline && m_policyDestination ? m_policyDestination : m_path.last;
   key.kind = m_path.end.kind;
   if(key.kind == BotPathEnd::KindWalkLine)
   {
      if(!m_path.end.walkLine)
         return false;
      key.line = m_path.end.walkLine;
   }
   else if(key.kind == BotPathEnd::KindCoord)
      key.coord = m_path.end.coord;
   else
      return false;
   return true;
}

bool Bot::repeatGoalIsExit(const RepeatGoalKey &key)
{
   if(key.kind == BotPathEnd::KindWalkLine && key.line)
      return exitGoal(EV_ActionForSpecialOrGen(key.line->special)).announcement != nullptr;
   if(key.kind == BotPathEnd::KindCoord && key.destination &&
      goalTable.hasKey(BOT_FLOORSECTOR))
   {
      const sector_t *floor = key.destination->msector->getFloorSector();
      if(!floor || !(floor->damageflags & SDMG_EXITLEVEL))
         return false;
      const v2fixed_t exitTag{ static_cast<int>(floor - ::sectors), 0 };
      return goalTable.getV2Fixed(BOT_FLOORSECTOR, { D_MININT, D_MININT }) == exitTag;
   }
   return false;
}

uint64_t Bot::repeatEdgeWorldState(const BNeigh &edge) const
{
   uint64_t hash = 1469598103934665603ull;
   const auto mix = [&hash](uint64_t value) {
      hash ^= value;
      hash *= 1099511628211ull;
   };
   if(!botMap || !pl || !pl->mo || !edge.myss || !edge.otherss ||
      !botMap->hasValidMid(*edge.myss) || !botMap->hasValidMid(*edge.otherss))
      return 0;

   const int barrelType = E_ThingNumForDEHNum(MT_BARREL);
   const auto addSector = [&mix, &edge, barrelType](const BSubsec &ss) {
      const sector_t *floor = ss.msector->getFloorSector();
      const sector_t *ceiling = ss.msector->getCeilingSector();
      if(floor)
      {
         mix(static_cast<uint32_t>(floor->srf.floor.height));
         mix(static_cast<uint32_t>(floor->damage));
         mix(static_cast<uint32_t>(floor->damageflags));
         mix(static_cast<uint32_t>(floor->special));
         const PlatThinker *plat = thinker_cast<const PlatThinker *>(floor->srf.floor.data);
         mix(plat ? static_cast<uint32_t>(plat->status) : 0u);
         mix(plat && plat->wait > 0 ? 1u : 0u);
      }
      if(ceiling)
      {
         mix(static_cast<uint32_t>(ceiling->srf.ceiling.height));
         mix(static_cast<uint32_t>(ceiling->special));
         const VerticalDoorThinker *door = thinker_cast<const VerticalDoorThinker *>(
            ceiling->srf.ceiling.data);
         mix(door ? static_cast<uint32_t>(door->direction) : 0u);
         mix(door && door->topcountdown > 0 ? 1u : 0u);
      }
      // Only a solid barrel physically at this passage mouth is a dynamic
      // blocker witness. Nearby monsters and ordinary combat must not erase it.
      uint64_t barrel = 0;
      for(const Mobj *actor : ss.mobjlist)
         if(actor && actor->type == barrelType && (actor->flags & MF_SOLID))
         {
            const v2fixed_t position(*actor);
            const v2fixed_t mouth = B_ProjectionOnSegment(position, edge.v, edge.d, 0);
            if(positionDistance(position, mouth) <= actor->radius + 32 * FRACUNIT)
               barrel ^= static_cast<uint64_t>(reinterpret_cast<uintptr_t>(actor)) *
                         0x9e3779b185ebca87ull;
         }
      mix(barrel);
   };

   addSector(*edge.myss);
   addSector(*edge.otherss);
   mix(botMap->canPassNow(*edge.myss, *edge.otherss, pl->mo->height) ? 1u : 0u);
   mix(botMap->canPassNow(*edge.otherss, *edge.myss, pl->mo->height) ? 1u : 0u);
   const line_t *line = edge.line ? edge.line->specline : nullptr;
   mix(line ? static_cast<uint32_t>(line->flags) : 0u);
   mix(line ? static_cast<uint32_t>(line->special) : 0u);
   return hash;
}

void Bot::captureRepeatRouteWitnesses(const BotPath &path, RepeatEdgeWitness *witnesses,
                                      unsigned &count)
{
   count = 0;
   const unsigned length = path.inv.getLength();
   // inv is end-to-start; keep the bounded source-side corridor, where a
   // changed door, floor, or solid blocker can make the failed first step useful.
   for(unsigned i = length; i > 0 && count < RepeatWitnessLimit; --i)
   {
      const BNeigh *edge = path.inv[i - 1];
      if(edge)
         witnesses[count++] = { edge, repeatEdgeWorldState(*edge) };
   }
}

void Bot::captureRepeatRouteSelection()
{
   if(m_combatSupplyActive || !m_path.last || m_path.end.kind == BotPathEnd::KindRecovery ||
      !botMap || !pl || !pl->mo)
      return;
   RepeatGoalKey goal;
   if(!currentRepeatGoalKey(goal) || repeatGoalIsExit(goal))
      return; // never divert an exit route, including a late clear's final exit

   const BSubsec &source = botMap->pointInSubsector(m_path.start);
   const BNeigh *firstEdge = nullptr;
   for(const BNeigh *edge : m_path.inv)
      if(edge && edge->myss == &source)
      {
         firstEdge = edge;
         break;
      }
   if(!firstEdge)
      return;

   const bool sameAnchor = m_repeatRouteAttempt.valid && m_repeatRouteAttempt.source &&
      m_repeatRouteAttempt.progressEpoch == m_navigationProgressEpoch &&
      m_repeatRouteAttempt.traversalEpoch == m_navigationTraversalEpoch &&
      positionDistance(source.mid, m_repeatRouteAttempt.source->mid) <= 256 * FRACUNIT &&
      positionDistance(m_path.start, m_repeatRouteAttempt.origin) <= 256 * FRACUNIT;
   const bool same = sameAnchor;
   if(m_repeatRouteBlock.valid && !sameRepeatGoalKey(m_repeatRouteBlock.goal, goal))
      clearRepeatRouteBlock();
   if(!same)
   {
      m_repeatRouteAttempt = {};
      m_repeatRouteAttempt.valid = true;
   }
   m_repeatRouteAttempt.goal = goal;
   m_repeatRouteAttempt.source = &source;
   m_repeatRouteAttempt.firstEdge = firstEdge;
   m_repeatRouteAttempt.origin = m_path.start;
   m_repeatRouteAttempt.progressEpoch = m_navigationProgressEpoch;
   m_repeatRouteAttempt.traversalEpoch = m_navigationTraversalEpoch;
   captureRepeatRouteWitnesses(m_path, m_repeatRouteAttempt.witnesses,
                               m_repeatRouteAttempt.witnessCount);
}

void Bot::recordRepeatRouteAttempt()
{
   if(!m_repeatRouteAttempt.valid || !pl || !pl->mo || !botMap)
   {
      const int source = m_repeatRouteAttempt.source && botMap ?
         eindex(m_repeatRouteAttempt.source - &botMap->ssectors[0]) : -1;
      fprintf(stderr, "DoomScape: repeat-recovery nudge goal=-1 source=%d first=-1 returns=0 reason=no-route-snapshot\n",
              source);
      return;
   }

   const v2fixed_t origin(*pl->mo);
   const BSubsec &source = botMap->pointInSubsector(origin);
   if(m_repeatRouteAttempt.progressEpoch != m_navigationProgressEpoch ||
      m_repeatRouteAttempt.traversalEpoch != m_navigationTraversalEpoch)
   {
      m_repeatRouteAttempt.progressEpoch = m_navigationProgressEpoch;
      m_repeatRouteAttempt.traversalEpoch = m_navigationTraversalEpoch;
      m_repeatRouteAttempt.sameRouteFailures = 0;
   }
   if(!m_repeatRouteAttempt.source ||
      positionDistance(source.mid, m_repeatRouteAttempt.source->mid) > 256 * FRACUNIT ||
      positionDistance(origin, m_repeatRouteAttempt.origin) > 256 * FRACUNIT)
   {
      m_repeatRouteAttempt.sameRouteFailures = 0;
      fprintf(stderr, "DoomScape: repeat-recovery nudge goal=%d source=%d first=%d returns=0 reason=anchor-changed\n",
              eindex(m_repeatRouteAttempt.goal.destination - &botMap->ssectors[0]),
              eindex(m_repeatRouteAttempt.source - &botMap->ssectors[0]),
              m_repeatRouteAttempt.firstEdge && m_repeatRouteAttempt.firstEdge->otherss ?
                 eindex(m_repeatRouteAttempt.firstEdge->otherss - &botMap->ssectors[0]) : -1);
      return;
   }

   ++m_repeatRouteAttempt.sameRouteFailures;
   const int goal = eindex(m_repeatRouteAttempt.goal.destination - &botMap->ssectors[0]);
   const int start = eindex(m_repeatRouteAttempt.source - &botMap->ssectors[0]);
   const int first = m_repeatRouteAttempt.firstEdge && m_repeatRouteAttempt.firstEdge->otherss ?
      eindex(m_repeatRouteAttempt.firstEdge->otherss - &botMap->ssectors[0]) : -1;
   fprintf(stderr, "DoomScape: repeat-recovery nudge goal=%d source=%d first=%d returns=%u reason=no-progress-return\n",
           goal, start, first, m_repeatRouteAttempt.sameRouteFailures);

   // Two separate bridge no-progress returns in the same local anchor are
   // enough even if the goal or route edge changes between observations.
   // Preserve an existing block for this objective until its witness changes.
   if(m_repeatRouteAttempt.sameRouteFailures < 2 ||
      (m_repeatRouteBlock.valid &&
       sameRepeatGoalKey(m_repeatRouteBlock.goal, m_repeatRouteAttempt.goal)))
      return;

   m_repeatRouteBlock = {};
   m_repeatRouteBlock.valid = true;
   m_repeatRouteBlock.goal = m_repeatRouteAttempt.goal;
   m_repeatRouteBlock.source = m_repeatRouteAttempt.source;
   m_repeatRouteBlock.firstEdge = m_repeatRouteAttempt.firstEdge;
   m_repeatRouteBlock.traversalEpoch = m_navigationTraversalEpoch;
   m_repeatRouteBlock.witnessCount = m_repeatRouteAttempt.witnessCount;
   for(unsigned i = 0; i < m_repeatRouteBlock.witnessCount; ++i)
      m_repeatRouteBlock.witnesses[i] = m_repeatRouteAttempt.witnesses[i];
   fprintf(stderr, "DoomScape: repeat-recovery block goal=%d source=%d first=%d reason=two-returns-no-progress\n",
           goal, start, first);
}

void Bot::clearRepeatRouteBlock()
{
   if(!m_repeatRouteBlock.valid)
      return;
   m_repeatRouteBlock = {};
   ++m_repeatRecoveryWorldEpoch;
}

void Bot::setNavigationProgressEpoch(unsigned progressEpoch, unsigned traversalEpoch)
{
   if(m_navigationProgressEpoch != progressEpoch)
   {
      m_navigationProgressEpoch = progressEpoch;
      // New exploration/collection separates stalls, but never releases a
      // marked edge by itself.
      m_repeatRouteAttempt.sameRouteFailures = 0;
      if(m_repeatRouteAttempt.valid)
         m_repeatRouteAttempt.progressEpoch = progressEpoch;
   }
   if(m_navigationTraversalEpoch != traversalEpoch)
   {
      m_navigationTraversalEpoch = traversalEpoch;
      if(m_repeatRouteBlock.valid)
         clearRepeatRouteBlock();
      else
         ++m_repeatRecoveryWorldEpoch;
      if(m_repeatRouteAttempt.valid)
      {
         m_repeatRouteAttempt.traversalEpoch = traversalEpoch;
         m_repeatRouteAttempt.sameRouteFailures = 0;
      }
   }
}

void Bot::refreshRepeatRecovery(bool force)
{
   if(!force && !m_hasPath && m_goalRetrySS == ss && leveltime < m_goalRetryAt)
      return; // no pathfinder decision is due on this retry-delay tic
   if(!m_repeatRouteAttempt.valid && !m_repeatRouteBlock.valid)
      return;
   if(hasLiveRouteWait())
      return; // preserve evidence until the intentional lift/door wait resolves
   const unsigned previousWorldEpoch = m_repeatRecoveryWorldEpoch;

   RepeatGoalKey current;
   const bool hasCurrent = currentRepeatGoalKey(current);
   if(m_repeatRouteBlock.valid &&
      (m_repeatRouteBlock.goal.policyEpoch != m_policyObjectiveEpoch ||
       m_repeatRouteBlock.traversalEpoch != m_navigationTraversalEpoch ||
       (hasCurrent && !sameRepeatGoalKey(m_repeatRouteBlock.goal, current))))
      clearRepeatRouteBlock();
   if(m_repeatRouteAttempt.valid &&
      m_repeatRouteAttempt.traversalEpoch != m_navigationTraversalEpoch)
   {
      m_repeatRouteAttempt.traversalEpoch = m_navigationTraversalEpoch;
      m_repeatRouteAttempt.sameRouteFailures = 0;
   }
   if(m_repeatRouteAttempt.valid && hasCurrent &&
      !sameRepeatGoalKey(m_repeatRouteAttempt.goal, current))
   {
      // Objective changes release an edge block, but repeated local no-progress
      // evidence can span a goal-selection cycle in the same anchor region.
      m_repeatRouteAttempt.goal = current;
      if(m_repeatRecoveryWorldEpoch == previousWorldEpoch)
         ++m_repeatRecoveryWorldEpoch;
   }

   const auto witnessesChanged = [this](const RepeatEdgeWitness *witnesses, unsigned count) {
      for(unsigned i = 0; i < count; ++i)
         if(!witnesses[i].edge || repeatEdgeWorldState(*witnesses[i].edge) != witnesses[i].worldState)
            return true;
      return false;
   };
   if(m_repeatRouteBlock.valid &&
      witnessesChanged(m_repeatRouteBlock.witnesses, m_repeatRouteBlock.witnessCount))
   {
      clearRepeatRouteBlock();
      m_repeatRouteAttempt.sameRouteFailures = 0;
   }
   if(m_repeatRouteAttempt.valid &&
      witnessesChanged(m_repeatRouteAttempt.witnesses, m_repeatRouteAttempt.witnessCount))
   {
      m_repeatRouteAttempt = {};
      if(m_repeatRecoveryWorldEpoch == previousWorldEpoch)
         ++m_repeatRecoveryWorldEpoch;
   }
}

bool Bot::isRepeatedFailedFirstEdge(const BNeigh &edge) const
{
   if(!m_repeatRouteBlock.valid || !edge.myss || !edge.otherss ||
      !m_repeatRouteBlock.source || !m_repeatRouteBlock.firstEdge ||
      !m_repeatRouteBlock.firstEdge->myss || !m_repeatRouteBlock.firstEdge->otherss ||
      m_repeatRouteBlock.goal.policyEpoch != m_policyObjectiveEpoch ||
      positionDistance(edge.myss->mid, m_repeatRouteBlock.source->mid) > 256 * FRACUNIT)
      return false;
   const BNeigh &failed = *m_repeatRouteBlock.firstEdge;
   const bool sameLineDirection = edge.line && failed.line && edge.line->specline &&
      edge.line->specline == failed.line->specline &&
      edge.myss->msector == failed.myss->msector &&
      edge.otherss->msector == failed.otherss->msector;
   return &edge == &failed || sameLineDirection;
}

bool Bot::repeatRecoveryRouteEdge(const BNeigh &edge, void *data)
{
   Bot &self = *static_cast<Bot *>(data);
   if(!self.policyRouteEdge(edge, data))
      return false;
   if(self.m_policyRecoveryVetoSource && self.m_policyRecoveryVetoFirstHop &&
      !self.m_policyRecoveryAllowSameApproach &&
      edge.myss == self.m_policyRecoveryVetoSource &&
      edge.otherss == self.m_policyRecoveryVetoFirstHop)
      return false;
   return true;
}

//
// Bot::mapInit
//
// Initialize bot for new map. Mostly cleanup stuff from previous session
//
void Bot::mapInit(bool keepExitPreference)
{
   if(!keepExitPreference && this == &bots[consoleplayer])
   {
      failedOpeningSecret = {};
      resetHiNavigation();
#ifdef __ANDROID__
      hiProfileLogPending = true;
#endif
   }
   if(keepExitPreference)
      settleRetainedCompletionEvents();
   B_EmptyTableAndDelete(goalTable);   // remove all objectives
   B_EmptyTableAndDelete(goalEvents);  // remove all previously listed events
   if(!keepExitPreference || (m_retainedObjective.valid &&
      (m_retainedObjective.map != botMap || m_retainedObjective.mapNum != gamemap)))
      clearRetainedObjective();
   if(!keepExitPreference)
      resetWeaponChoiceHold();
   m_preferExit = keepExitPreference && (m_preferExit || m_searchstage >= SearchStage_ExitNormal);
   m_exitOnly = false;
   m_searchstage = SearchStage_Normal;
   m_goalRetrySS = nullptr;
   m_exitRetryAt = 0;
   m_policyReplan = false;
   m_policyRetryAt = 0;
   m_goalExitReason = "Level exit";
   if(keepExitPreference)
      m_policyInterrupted = m_policyDestination != nullptr;
   else
   {
      ++m_policyObjectiveEpoch;
      clearPolicyObjective();
      m_policySkipped.clear();
   }

   m_finder.SetMap(botMap);
   m_finder.SetPlayer(pl);
   m_hasPath = false;
   m_plannedWalkTrigger = nullptr;
   m_acceptedWalkTrigger = nullptr;
   m_plannedWalkTriggerCoord = { D_MININT, D_MININT };
   m_plannedWalkTriggerIsExit = false;

   // mapInit(true) is the same-map replan/nudge path. Keep repeat evidence
   // across it; a real map reset starts a new route history.
   if(!keepExitPreference)
   {
      m_repeatRouteAttempt = {};
      m_repeatRouteBlock = {};
      ++m_repeatRecoveryWorldEpoch;
      m_repeatLastDeferReason = 0;
   }

   m_lostPathSS = nullptr;

   m_deepTriedLines.clear();
   m_deepSearchMode = DeepNormal;
   m_deepAvailSsectors.clear();
   m_deepRepeat = nullptr;
   if(!keepExitPreference || !m_deepPromise.pending ||
      m_deepPromise.map != botMap || m_deepPromise.mapNum != gamemap)
      m_deepPromise.clear();
    m_justGotLost = false;
    m_intoSwitch = false;
    m_routeActionIntent = false;
    m_routeWaitFloor = nullptr;
    m_routeWaitHeight = 0;
    m_routeWaitTimer = -1;
    m_routePlatStatus = -1;
    m_routeWaitCeiling = nullptr;
    m_routeWaitCeilingHeight = 0;
    m_routeDoorTimer = -1;
    m_routeDoorDirection = 0;
    m_dropSS.clear();
    
    m_meleeApproachTic = -1;
    m_lastPosition.x = pl->mo->x;
    m_lastPosition.y = pl->mo->y;
    m_currentTargetMobj = nullptr;
    m_firedWeapon = nullptr;
    m_lastCombatDischarge = -1;
    m_weaponAimTic = -1;
    if(!keepExitPreference)
       m_rocketUnsafeUntil = 0;

   // mapInit(true) replans inside this live map. Keep the boss encounter
   // observation and failed-pickup backoff; a real map/death reset starts
   // both over. These retained fields contain only flags, coordinates, and
   // level tics, not pointers into the old route or map objects.
   if(!keepExitPreference)
   {
      m_bossEncounter = {};
      m_combatSupplyFailedCoord = {};
      m_combatSupplyRetryAt = 0;
      m_combatSupplyFailedUntil = 0;
   }

   // The route itself is transient. Drop object/subsector pointers and let
   // updateCombatSupply revalidate or find a supply route against the live map.
   m_combatSupplyPickup = nullptr;
   m_combatSupplySubsector = nullptr;
   m_combatSupplyWaypoint = {};
   m_combatSupplyProgressOrigin = {};
   m_combatSupplyUntil = 0;
   m_combatSupplyProgressAt = 0;
   m_combatSupplyForHealth = false;
   m_combatSupplyActive = false;

   m_movementState = MovementState::Navigation;
   m_rangedThreats = 0;
   m_projectileLaneLogged = false;
   m_pressureStart = -1;
   m_pressureUntil = m_damageWindowEnd = 0;
   m_recentDamage = 0;
   m_combatHealth = pl->health;
   m_combatArmor = pl->armorpoints;
   for(RetreatPoint &point : m_retreatTrail)
      point.tic = -1;
   m_nextRetreatPoint = 0;
   m_retreatAttemptAt = 0;
   m_combatManeuver = {};
   m_floorEscapePath.last = nullptr;
   m_floorEscapePath.inv.makeEmpty<true>();
   m_floorEscapePath.sss.clear();
   if(keepExitPreference && m_floorTransit.poolValid && m_floorTransit.landingGuardUntil)
      resetFloorTransitRoute();
   else
   {
      m_floorEscapeLastDry = nullptr;
      m_floorEscapeDryUntil = 0;
      m_floorTransit = {};
   }
   m_floorResumeGoal = false;
   m_floorEscapeWaypointValid = false;
   m_floorEscapeStep = m_floorEscapeBlocked = nullptr;
   m_floorEscapeRetryAt = m_floorEscapeProgressAt = m_floorEscapeBlockedUntil = 0;
   m_floorEscapeProgressOrigin = {};
   m_floorEscapeProgressActive = false;
   m_barrelDetourUntil = 0;
   m_barrelShotTarget = nullptr;
   m_barrelShotUntil = m_barrelFireUntil = 0;
   m_barrelCleanupTarget = nullptr;
   m_barrelCleanupUntil = m_barrelCleanupRetryAt = 0;
   m_lastCombatTic = -1;
   m_barrelCleanupPause = 0;
   m_barrelCombatGroup = 0;
   m_barrelBlocksRoute = false;
   m_barrelCleanupDestination = nullptr;
   m_barrelCleanupSwitch = nullptr;
   m_failedRouteBarrel = nullptr;
   m_failedBarrelDestination = nullptr;
   m_skippedExtraBarrel = nullptr;
   m_skipExtraBarrelUntil = 0;

   m_exitDelay = 0;
   m_lastHelpCry = 0;
   m_lastDunnoMessage = 0;
   m_lastExitMessage = 0;

   m_userInputTimeout = 0;
}

//
// Bot::capCommands
//
// Limits all movement tic commands within "legal" values, to prevent human's
// tic command from being added to bot's, resulting in an otherwise impossible
// to achieve running speed
//
void Bot::capCommands()
{
   fixed_t fm = pl->pclass->forwardmove[1];
   
   if(cmd->forwardmove > fm)      cmd->forwardmove = fm;
   else if(cmd->forwardmove < -fm)      cmd->forwardmove = -fm;
   
   if(cmd->sidemove > fm)      cmd->sidemove = fm;
   else if(cmd->sidemove < -fm)      cmd->sidemove = -fm;

   // Fix the SSG choice in vanilla mode
   if(demo_version < 401 && demo_compatibility &&
      (cmd->buttons & BT_WEAPONMASK) >> BT_WEAPONSHIFT ==
      wp_supershotgun)
   {
      cmd->buttons &= ~BT_WEAPONMASK;
      cmd->buttons |= wp_shotgun << BT_WEAPONSHIFT;
   }
}

struct DeepPromiseRouteSearch
{
   const std::unordered_set<const BSubsec *> &targets;
   const BotMap &map;
   fixed_t height;
};

static bool B_deepPromiseRouteGoal(const BSubsec &candidate, BotPathEnd &end, void *data)
{
   const DeepPromiseRouteSearch &search = *static_cast<const DeepPromiseRouteSearch *>(data);
   if(!search.targets.count(&candidate))
      return false;

   end.kind = BotPathEnd::KindCoord;
   end.coord = candidate.mid;
   return true;
}

static bool B_deepPromiseRouteEdge(const BNeigh &edge, void *data)
{
   const DeepPromiseRouteSearch &search = *static_cast<const DeepPromiseRouteSearch *>(data);
   return edge.myss && edge.otherss &&
          search.map.canPassNow(*edge.myss, *edge.otherss, search.height);
}

bool Bot::promisedRouteReachable()
{
   if(!ss || !botMap || !pl || !pl->mo || m_deepPromise.sss.empty() ||
      !LevelStateStack::IsClear())
      return false;

   DeepPromiseRouteSearch search { m_deepPromise.sss, *botMap, pl->mo->height };
   BotPath route;
   return m_finder.FindNextGoal(v2fixed_t(*pl->mo), route, false,
                                B_deepPromiseRouteGoal, &search, B_deepPromiseRouteEdge);
}

void Bot::resolveDeepPromiseConfirmation()
{
   if(!m_deepPromise.pending)
      return;
   if(m_deepPromise.map != botMap || m_deepPromise.mapNum != gamemap)
   {
      m_deepPromise.clear();
      return;
   }

   const auto confirm = [this]()
   {
      m_deepPromise.pending = false;
      m_deepPromise.confirmed = true;
      m_deepPromise.prereqcoord.x = D_MININT;
      m_deepPromise.prereqLine = nullptr;
      m_deepPromise.confirmationProbeAt = 0;
      m_deepPromise.confirmationExpiresAt = 0;
      B_Log("DeepPromise route confirmed after trigger");
   };

   // Physical arrival is direct evidence even if a temporary geometry probe is active.
   if(ss && m_deepPromise.sss.count(ss))
   {
      confirm();
      return;
   }
   if(leveltime >= m_deepPromise.confirmationExpiresAt)
   {
      B_Log("DeepPromise route confirmation expired");
      m_deepPromise.clear();
      return;
   }
   if(leveltime < m_deepPromise.confirmationProbeAt)
      return;

   m_deepPromise.confirmationProbeAt = leveltime + TICRATE;
   if(promisedRouteReachable())
      confirm();
}

//
// Bot::goalAchieved
//
// Returns true if current goal has been noticed in event table. Removes all
// unsought events
//
bool Bot::goalAchieved()
{
   if(m_combatSupplyActive)
      return false;

   v2fixed_t goalcoord;
   MetaV2Fixed *metaob = nullptr;
   
   if(!goalTable.getNumItems())
      return true;   // no goal existing, so just cancel trip
   
   while ((metaob = goalEvents.getNextTypeEx<MetaV2Fixed>(nullptr)))
   {
      goalcoord = goalTable.getV2Fixed(metaob->getKey(), { D_MAXINT, D_MAXINT });
      const bool walkTrigger = std::strcmp(metaob->getKey(), BOT_WALKTRIG) == 0;
      const bool chosenWalkTrigger = walkTrigger && m_plannedWalkTrigger &&
         m_acceptedWalkTrigger == m_plannedWalkTrigger &&
         goalcoord == m_plannedWalkTriggerCoord &&
         metaob->getValue() == m_plannedWalkTriggerCoord;

      if(goalcoord == metaob->getValue() && (!walkTrigger || chosenWalkTrigger))
      {
         if(std::strcmp(metaob->getKey(), BOT_PICKUP) == 0)
         {
            const bool retainedTouch = m_retainedObjective.valid &&
               m_retainedObjective.kind == RetainedObjective::Pickup &&
               m_retainedObjective.coord == goalcoord && m_retainedObjective.map == botMap &&
               m_retainedObjective.mapNum == gamemap && retainedPickupLive();
            if(retainedTouch)
            {
               // P_CheckPickUp also records a failed touch. Keep the route only
               // while the retained item remains eligible; otherwise let normal
               // completion handling release this no-longer-useful goal.
               goalEvents.removeObject(metaob);
               delete metaob;
               continue;
            }
         }
         // found a goal with the event's key and type
         // now do a case-by-case test
         if(goalcoord == m_deepPromise.prereqcoord && chosenWalkTrigger &&
            !m_deepPromise.pending)
         {
            if(m_deepPromise.prereqLine == m_acceptedWalkTrigger &&
               !m_plannedWalkTriggerIsExit && !m_deepPromise.sss.empty())
            {
               // The mover can remain closed for a while after acceptance.
               m_deepPromise.pending = true;
               m_deepPromise.confirmed = false;
               m_deepPromise.map = botMap;
               m_deepPromise.mapNum = gamemap;
               m_deepPromise.confirmationProbeAt = leveltime + TICRATE;
               m_deepPromise.confirmationExpiresAt = leveltime + 30 * TICRATE;
            }
            else
               m_deepPromise.clear();
         }
         B_EmptyTableAndDelete(goalEvents);
         B_EmptyTableAndDelete(goalTable);
         m_plannedWalkTrigger = nullptr;
         m_acceptedWalkTrigger = nullptr;
         m_plannedWalkTriggerCoord = { D_MININT, D_MININT };
         m_plannedWalkTriggerIsExit = false;
         return true;
      }
      goalEvents.removeObject(metaob);
      delete metaob;
   }
   return false;
}

PathResult Bot::reachableItem(const BSubsec& ss, void* v)
{
    Bot& self = *(Bot*)v;
    BotPathEnd dummy;

    bool result = false;
    if(self.m_deepSearchMode == DeepBeyond && !self.m_deepAvailSsectors.count(&ss) &&
       self.policyObjective(ss, dummy, &self))
    {
       self.m_deepPromise.flags |= DeepPromise::BENEFICIAL;
       result = true;
    }
    if(!result)
       result = objOfInterest(ss, dummy, &self);

   if(result && self.m_deepSearchMode == DeepBeyond)
   {
      self.m_deepPromise.sss.insert(&ss);
//      B_Log("Made a promise for %g %g", ss.mid.x/65536., ss.mid.y/65536.);
   }

	// for DeepCheckLosses objOfInterest will always return false
   return result ? (self.m_deepSearchMode == DeepBeyond ? PathDone : PathAdd) : PathNo;
}

bool Bot::checkDeadEndTrap(const BSubsec& targss)
{
    if(m_searchstage >= SearchStage_PitItems || m_deepSearchMode != DeepNormal
       || ss == &targss)
    {
        return true;
    }

    LevelStateStack::Clear();
    m_deepAvailSsectors.clear();

    m_deepSearchMode = DeepAvail;
    m_finder.AvailableGoals(*ss, &m_deepAvailSsectors, reachableItem, this);
    m_deepSearchMode = DeepCheckLosses;
    m_finder.AvailableGoals(targss, nullptr, reachableItem, this);
    m_deepSearchMode = DeepNormal;

    LevelStateStack::Clear();

    return m_deepAvailSsectors.empty();
}

Bot::SpecialChoice Bot::shouldUseSpecial(const line_t& line, const BSubsec& liness)
{
   const ev_action_t *action = EV_ActionForSpecialOrGen(line.special);
   if(!action)
      return SpecialChoice_no;

   if(const ExitGoal exit = exitGoal(action); exit.announcement)
   {
      if(m_searchstage < exit.stage)
         return SpecialChoice_no;

      if(useHiPolicy(*this) && m_deepSearchMode==DeepNormal && pl->secretcount>=4 &&
         pl->secretcount<totalsecret && pl->health>=35)
      {
         if(!hiSecrets.until)
         {
            hiSecrets.until=leveltime+100*TICRATE;
            hiSecrets.attempts=hiSecrets.retry=0;
         }
         if(hiSecrets.until>leveltime && hiSecrets.attempts<16) return SpecialChoice_no;
      }
      // Announce only after the exit action has been selected.
      m_pendingAnnouncement = exit.announcement;
      return SpecialChoice_favourable;
   }

   EVActionFunc func = action->action;

   // TODO: attached surface support. Without them, none of the ceiling lowering specials are useful
   // for the bot, except for rare combat or puzzle situations.

   // TODO: these might yet be useful if a pushable linedef surface depends on lowering ceiling
   if(EV_IsCeilingLoweringSpecial(line))
      return SpecialChoice_no;

   // These are always bad for the activator
   if(func == EV_ActionDamageThing || func == EV_ActionRadiusQuake)
      return SpecialChoice_no;

   // TODO: generalized and parameterized
   // These are more complex, so let's ignore them for now
   static const std::unordered_set<EVActionFunc> complex = {
      EV_ActionParamCeilingCrushStop,
      EV_ActionParamPlatStop,
      EV_ActionCeilingCrushStop,
      EV_ActionChangeOnly,
      EV_ActionChangeOnlyNumeric,
      EV_ActionPlatStop,
      EV_ActionStartLineScript,
   };

   // TODO: ceiling crush stop may be desired if it's permanent and can avoid blocking the player in
   // the future. For switches the timing is exact too.
   // TODO: change may be good if it removes slime (or harmful if it adds)
   // TODO: plat stop can be harmful if it's permanent
   // TODO: scripting is ultra complex. Maybe learn by trial and error?

   if(complex.count(func))
      return SpecialChoice_no;

   // The following are inconsequential to the computer. Maybe we should later add support if we
   // want better chance of passing the Turing test.
   static const std::unordered_set<EVActionFunc> inconsequential = {
      EV_ActionLightsVeryDark,
      EV_ActionLightTurnOn,
      EV_ActionLightTurnOn255,
      EV_ActionStartLightStrobing,
      EV_ActionTurnTagLightsOff,

      EV_ActionParamLightChangeToValue,
      EV_ActionParamLightFade,
      EV_ActionParamLightFlicker,
      EV_ActionParamLightGlow,
      EV_ActionParamLightLowerByValue,
      EV_ActionParamLightRaiseByValue,
      EV_ActionParamLightStrobe,
      EV_ActionParamLightStrobeDoom,
      EV_ActionParamSectorSetRotation,
      EV_ActionParamSectorSetFloorPanning,
      EV_ActionParamSectorSetCeilingPanning,
      EV_ActionParamSectorChangeSound,
   };
   if(inconsequential.count(func))
      return SpecialChoice_no;

   // Also avoid pillar builders
   if(func == EV_ActionPillarBuild || func == EV_ActionPillarBuildAndCrush)
      return SpecialChoice_no;
    
    // now that we got some lines out of the way, decide quickly to use once-
    // only types
   // TODO: also detect generalized specials
   bool stable = !EV_IsRepeatableSpecial(line);
   if(!stable)
      stable = LevelStateStack::Peek(line, *pl, nullptr) == LevelStateStack::PushResult_permanent;

    if(stable)
    {
        if(m_deepSearchMode == DeepNormal && m_searchstage < SearchStage_PitItems)
        {
			LevelStateStack::Clear();
			m_deepTriedLines.clear();
			m_deepAvailSsectors.clear();
			
			m_deepTriedLines.insert(&line);

			m_deepSearchMode = DeepAvail;
			m_finder.AvailableGoals(*ss, &m_deepAvailSsectors, reachableItem, this);
			m_deepSearchMode = DeepNormal;
					
			// Now apply the change
			if (!LevelStateStack::Push(line, *pl, nullptr))
				return SpecialChoice_no;
				
			// Now search again: see if anything is lost.
			m_deepSearchMode = DeepCheckLosses;
			m_finder.AvailableGoals(liness, nullptr, reachableItem, this);
			m_deepSearchMode = DeepNormal;
			
			LevelStateStack::Clear();
			
			// Return true if all available ssectors have been checked
			return m_deepAvailSsectors.empty() ? SpecialChoice_worth : SpecialChoice_no;
		}

       // FIXME: do not repeat this
        return LevelStateStack::Peek(line, *pl, nullptr) ? SpecialChoice_worth : SpecialChoice_no;
        // just push them, as long as they're not the blocking type and have any
        // effect
    }

    if (m_deepSearchMode == DeepNormal)
    {
        LevelStateStack::Clear();
        m_deepTriedLines.clear();
        m_deepAvailSsectors.clear();

        m_deepTriedLines.insert(&line);

        m_deepSearchMode = DeepAvail;
        m_finder.AvailableGoals(*ss, &m_deepAvailSsectors, reachableItem, this);
        m_deepSearchMode = DeepNormal;

       auto pushresult = LevelStateStack::Push(line, *pl, nullptr);
        // Now apply the change
        if (!pushresult)
            return SpecialChoice_no;

        m_deepSearchMode = DeepBeyond;

        // FIXME: this seems to trigger other problems, such as not using
        // some elevator triggers
        bool result = false, tempresult;
        const BSubsec* repsave = nullptr;
        do
        {
            m_deepRepeat = nullptr;
            tempresult = m_finder.AvailableGoals(repsave ? *repsave : liness,
                                             nullptr, reachableItem, this);
            repsave = m_deepRepeat;
            if(!m_deepRepeat)
                result |= tempresult;
        } while (m_deepRepeat);
        m_deepRepeat = nullptr;
        
        m_deepSearchMode = DeepNormal;

        LevelStateStack::Clear();
       if(result)
       {
          if(pushresult == LevelStateStack::PushResult_timed)
             m_deepPromise.flags |= DeepPromise::URGENT;
       }
        return result ? SpecialChoice_worth : SpecialChoice_no;
    }

    return SpecialChoice_no;
}

static bool BTR_switchReachTraverse(const intercept_t *in, void *parm, const divline_t &trace)
{
   const line_t &l = *in->d.line;
   if(&l == parm)
      return true;

   if(l.special)
      return !demo_compatibility && in->d.line->flags & ML_PASSUSE;

   // no special. Check if blocking.
   if(l.extflags & EX_ML_BLOCKALL || l.sidenum[1] == -1 ||
      l.frontsector->srf.floor.height >= l.frontsector->srf.ceiling.height ||
      l.backsector->srf.floor.height >= l.backsector->srf.ceiling.height ||
      l.frontsector->srf.floor.height >= l.backsector->srf.ceiling.height ||
      l.backsector->srf.floor.height >= l.frontsector->srf.ceiling.height)
   {
      return false;
   }

   return true;
}

static bool B_checkSwitchReach(v2fixed_t mopos, v2fixed_t coord, const line_t &swline)
{
   if((mopos - coord).sqrtabs() >= USERANGE)
      return false;
   return CAM_PathTraverse(mopos.x, mopos.y, coord.x, coord.y, CAM_ADDLINES,
                           const_cast<line_t *>(&swline), BTR_switchReachTraverse);
}

//
// This version checks if a line is by itself reachable, without assuming a user
//
static bool B_checkSwitchReach(v2fixed_t point, const line_t &swline)
{
   v2fixed_t mpos = v2fixed_t(*swline.v1) + v2fixed_t(swline.dx, swline.dy) / 2;

   return CAM_PathTraverse(point.x, point.y, mpos.x, mpos.y, CAM_ADDLINES,
                           const_cast<line_t *>(&swline), BTR_switchReachTraverse);
}

//
// This version checks if a line is by itself reachable, without assuming a user
//
bool Bot::checkGunSwitchReach(v2fixed_t point, const line_t &swline) const
{
   int side = P_PointOnLineSide(point.x, point.y, &swline);
   const sector_t *sector = side ? swline.backsector : swline.frontsector;
   if(!sector)
      return false;

   const BSubsec &ss = botMap->pointInSubsector(point);
   const MetaSector &msector = *ss.msector;
   fixed_t floorclip = msector.isInstanceOf(RTTI(ThingMSector)) ? 0 :
         E_SectorFloorClip(msector.getFloorSector());
   fixed_t z = CAM_getShootHeight(msector.getFloorHeight() + floorclip, *pl->mo->info);

   // FIXME: SSG reach, lookpitch reach
   if(z < sector->srf.floor.height || z > sector->srf.ceiling.height)
      return false;

   v2fixed_t mpos = v2fixed_t(*swline.v1) + v2fixed_t(swline.dx, swline.dy) / 2;

   struct Context
   {
      v2fixed_t point;
      const line_t &swline;
      const Bot &bot;
      fixed_t z;
   } context = { point, swline, *this, z };

   return CAM_PathTraverse(point.x, point.y, mpos.x, mpos.y, CAM_ADDLINES, &context,
                           [](const intercept_t *in, void *parm, const divline_t &trace)
   {
      const line_t &l = *in->d.line;
      const Context &context = *static_cast<Context *>(parm);

      // gun special

      if(&l == &context.swline)
         return true;

      int side = P_PointOnLineSide(context.point.x, context.point.y, &l);
      const sector_t *osector = side ? l.frontsector : l.backsector;
      return osector && context.z >= osector->srf.floor.height &&
         context.z < osector->srf.ceiling.height;
   });
}

//
// Checks if an item sprite is gettable
//
bool Bot::checkItemType(const Mobj *special) const
{
   spritenum_t sprite = special->sprite;
   if(sprite < 0 || sprite >= NUMSPRITES)
      return false;

   const e_pickupfx_t *pickup = special->info->pickupfx ?
   special->info->pickupfx : E_PickupFXForSprNum(sprite);
   if(!pickup || (pickup->flags & PFXF_COMMERCIALONLY && demo_version < 335 &&
                  GameModeInfo->id != commercial) || !pickup->numEffects)
   {
      return false;
   }

   bool dropped = !!(special->flags & MF_DROPPED);

   bool hadeffect = false;
   for(unsigned i = 0; i < pickup->numEffects; ++i)
   {
      const itemeffect_t *effect = pickup->effects[i];
      if(!effect)
         continue;
      hadeffect = true;
      switch(effect->getInt("class", ITEMFX_NONE))
      {
         case ITEMFX_HEALTH:
            if(B_CheckBody(pl, effect))
               return true;
            break;
         case ITEMFX_ARMOR:
            if(B_CheckArmour(pl, effect))
               return true;
            break;
         case ITEMFX_AMMO:
            if(B_CheckAmmoPickup(pl, effect, dropped, special->dropamount))
               return true;
            break;
         case ITEMFX_POWER:
            if(B_CheckPowerForItem(pl, effect))
               return true;
            break;
         case ITEMFX_WEAPONGIVER:
            if(B_CheckWeapon(pl, effect, dropped, special))
               return true;
            break;
         case ITEMFX_ARTIFACT:
            if(B_CheckInventoryItem(pl, effect))
               return true;
            break;
         default:
            break;
      }
   }

   if(!hadeffect)
      return false;

   if(pickup->flags & PFXF_GIVESBACKPACKAMMO && B_CheckBackpack(pl))
      return true;
   return false;
}

//
// Check if other bots already found the same goal
//
bool Bot::otherBotsHaveGoal(const char *key, v2fixed_t coord) const
{
   if(m_searchstage > SearchStage_NUM)
      return false;
   for(Bot &bot : bots)
   {
      if(&bot == this || !bot.active)
         continue;
      if(bot.goalTable.getV2Fixed(key, v2fixed_t{ D_MININT, D_MININT }) == coord)
         return true;
   }
   return false;
}

//
// Returns true if there's an object of interest (item, switch or anything else
// which can be a goal) in given subsector. Outputs the object's exact
// coordinates.
//
bool Bot::objOfInterest(const BSubsec& ss, BotPathEnd& coord, void* v)
{

    Bot& self = *(Bot*)v;

	auto ssit = self.m_deepAvailSsectors.find(&ss);
	if(ssit != self.m_deepAvailSsectors.end())
	{
		if(self.m_deepSearchMode == DeepBeyond)
			return false;
		if(self.m_deepSearchMode == DeepCheckLosses)
		{
			self.m_deepAvailSsectors.erase(ssit);
			return false;
		}
	}
	if(self.m_deepSearchMode == DeepCheckLosses)
		return false;
	
   if(self.m_deepSearchMode == DeepNormal && self.m_deepPromise.isActive())
   {
      if(!self.m_deepPromise.sss.count(&ss))
         return false;

      if(botMap->hasValidMid(ss))
         B_Log("Go to promise %g %g", ss.mid.x / 65536., ss.mid.y / 65536.);
      if(self.pl->health >= 30 && policyObjective(ss, coord, &self))
         return true;
   }

    if(self.m_searchstage >= SearchStage_ExitNormal)
    {
       const sector_t &floorsector = *ss.msector->getFloorSector();
       auto goaltag = v2fixed_t{(int)(&floorsector - ::sectors), 0};
       if(floorsector.damageflags & SDMG_EXITLEVEL && botMap->hasValidMid(ss) &&
          !self.otherBotsHaveGoal(BOT_FLOORSECTOR, goaltag))
       {
          if (self.m_deepSearchMode == DeepNormal)
          {
             coord.kind = BotPathEnd::KindCoord;
             coord.coord = ss.mid;
             self.goalTable.setV2Fixed(BOT_FLOORSECTOR, goaltag);
          }
          else if(self.m_deepSearchMode == DeepBeyond)
             self.m_deepPromise.flags |= DeepPromise::BENEFICIAL;
          return true;
       }
    }

    const Mobj* item;
    fixed_t fh;
    const Mobj& plmo = *self.pl->mo;
    for (auto it = ss.mobjlist.begin(); !self.m_exitOnly && it != ss.mobjlist.end(); ++it)
    {
        item = *it;
        if (item == &plmo)
            continue;
        fh = ss.msector->getFloorHeight();
       auto fitheight = [fh, item, &plmo](fixed_t plheight)
       {
          return fh + plheight > item->z && fh < item->z + item->height;
       };
        if (self.m_deepSearchMode == DeepNormal && !fitheight(plmo.height))
            continue;
        if (item->flags & MF_SPECIAL)
        {
           auto goaltag = v2fixed_t(*item);
           if(self.checkItemType(item) && !self.otherBotsHaveGoal(BOT_PICKUP, goaltag))
           {
              bool result = self.checkDeadEndTrap(ss);
              if(result)
              {
                 if (self.m_deepSearchMode == DeepNormal)
                 {
                    coord.kind = BotPathEnd::KindCoord;
                    coord.coord = goaltag;
                    self.goalTable.setV2Fixed(BOT_PICKUP, goaltag);
                 }
                 else if(self.m_deepSearchMode == DeepBeyond)
                    self.m_deepPromise.flags |= DeepPromise::BENEFICIAL;
              }
              return result;
           }
        }
       else
       {
          // TODO: boss specials
       }
    }

   // Memory only breaks ties among actions the normal search can reach here.
   // It does not make a locked, unsafe, or unhelpful action eligible.
   const bool useMemory = self.m_deepSearchMode == DeepNormal && !self.m_exitOnly &&
                          B_HasActionMemory();
   const auto &retained = self.m_retainedObjective;
   // Once normal replans fail, try other eligible triggers here first.
   // Keep the remembered trigger available if there is no alternative.
   const line_t *retryLast = nullptr;
   if(useMemory && !self.m_deepPromise.isActive() && retained.valid &&
      retained.kind == RetainedObjective::WalkLine && !retained.isExit && retained.line &&
      retained.failedReplans >= kRetainedGoalFailedReplans && B_RemembersAction(*retained.line))
      retryLast = retained.line;

   const auto chooseTrigger = [&](bool remembered, bool retryFailed = false)
   {
      const auto candidate = [&](const line_t &line)
      {
         if(retryFailed)
            return &line == retryLast;
         return &line != retryLast && (!useMemory || B_RemembersAction(line) == remembered);
      };
      const auto choose = [&](const line_t &line)
      {
         if(!self.handleLineGoal(ss, coord, line))
            return false;
         if(remembered)
            B_NoteRememberedAction(line);
         return true;
      };

      for(const BNeigh &neigh : ss.neighs)
      {
         const BotMap::Line *line = neigh.line;
         if(line && line->specline && candidate(*line->specline) &&
            botMap->canPass(*neigh.myss, *neigh.otherss, self.pl->mo->height) &&
            choose(*line->specline))
            return true;
      }

      for(const auto &entry : ss.linelist)
      {
         const line_t &line = *entry.first;
         if(!candidate(line) || line.frontsector->isShut())
            continue;
         if(EV_IsSwitchSpecial(line) && !B_checkSwitchReach(entry.second, line))
            continue;
         const v2fixed_t margin { FRACUNIT, FRACUNIT };
         if(EV_IsGunSpecial(line) && (!self.checkGunSwitchReach(entry.second, line) ||
                                     !self.checkGunSwitchReach(entry.second - margin, line) ||
                                     !self.checkGunSwitchReach(entry.second + margin, line)))
            continue;
         if(choose(line))
            return true;
      }
      return false;
   };
   return (useMemory && chooseTrigger(true)) || chooseTrigger(false) ||
          (retryLast && chooseTrigger(true, true));
}

//
// Bot::handleLineGoal
//
// Called by objOfInterest when it has to decide on a line
//
bool Bot::handleLineGoal(const BSubsec &ss, BotPathEnd &coord, const line_t& line)
{
   const bool isExit = exitGoal(EV_ActionForSpecialOrGen(line.special)).announcement != nullptr;
   if(m_exitOnly && !isExit)
      return false;

   // TODO: add support for the other activation types
   if(EV_IsNonPlayerSpecial(line) || (!isExit && EV_IsTeleportationSpecial(line)))
      return false;

     // OK, this might be viable. But check.
     // DeepCheckLosses not reached here
     if (m_deepSearchMode == DeepAvail)
     {
         m_deepTriedLines.insert(&line);
         return true;
     }
     if (m_deepSearchMode == DeepBeyond)
     {
         if (!m_deepTriedLines.count(&line))
         {
            SpecialChoice choice = shouldUseSpecial(line, ss);
            if(choice == SpecialChoice_favourable)
            {
               m_deepPromise.flags |= DeepPromise::BENEFICIAL;
               /*
                * The bot is committing to this line, so the deferred
                * announcement is now true. Speaking it here rather than at the
                * moment of willingness is what stops the bot claiming an exit
                * it has not found.
                */
               if(m_pendingAnnouncement && shouldChat(URGENT_CHAT_INTERVAL_SEC, m_lastExitMessage))
               {
                  m_lastExitMessage = gametic;
                  HU_Say(pl, m_pendingAnnouncement);
               }
               m_pendingAnnouncement = nullptr;
            }
             if (choice)
                 return true;
             m_deepTriedLines.insert(&line);

             // ONLY return true if pushing was useful.

             if(LevelStateStack::Push(line, *pl, ss.msector->getFloorSector()))
             {
                 m_deepRepeat = &ss;
                 return true;
             }
         }
         //return false;
     }
     else
     {
        auto goaltag = v2fixed_t(*line.v1);
        if (shouldUseSpecial(line, ss) && !otherBotsHaveGoal(BOT_WALKTRIG, goaltag))
        {
            coord.kind = BotPathEnd::KindWalkLine;
            coord.walkLine = &line;
            //crd.x += self.random.range(-16, 16) * FRACUNIT;
            //crd.y += self.random.range(-16, 16) * FRACUNIT;
            m_plannedWalkTrigger = &line;
            m_acceptedWalkTrigger = nullptr;
            m_plannedWalkTriggerCoord = goaltag; // v1 coordinate used by BOT_WALKTRIG
            m_plannedWalkTriggerIsExit = isExit;
            goalTable.setV2Fixed(BOT_WALKTRIG,goaltag);
           if((m_deepPromise.flags & DeepPromise::BENEFICIAL) && !m_deepPromise.pending)
           {
              m_deepPromise.prereqcoord = goaltag;
              m_deepPromise.prereqLine = &line;
           }
            return true;
        }
     }

    return false;
}

//
// Constructs a target from a Mobj
//
Bot::Target::Target(const Mobj &mobj, const Mobj &source, bool ismissile) :
type(ismissile ? TargetMissile : TargetMonster),
mobj(),  // vital to zero-init before setting target
coord(mobj)
{
   P_SetTarget(&this->mobj, &mobj);
   v2fixed_t delta = coord - v2fixed_t(source);
   dist = delta.sqrtabs();
   dangle = delta.angle() - source.angle;
}

//
// Constructs a target from a shootable line
//
Bot::Target::Target(const line_t &line, const Mobj &source) :
type(TargetLine),
gline(&line)
{
   coord = (v2fixed_t(*line.v1) + v2fixed_t(*line.v2)) / 2;
   angle_t lang = v2fixed_t(line.dx, line.dy).angle();
   lang -= ANG90;
   lang >>= ANGLETOFINESHIFT;
   coord.x += FixedMul(FRACUNIT, finecosine[lang]);
   coord.y += FixedMul(FRACUNIT, finesine[lang]);
   v2fixed_t delta = coord - v2fixed_t(source);
   dist = delta.sqrtabs();
   dangle = delta.angle() - source.angle;
}

//
// Move assignment
//
Bot::Target &Bot::Target::operator = (Bot::Target &&other)
{
   type = other.type;
   other.type = TargetMonster;
   switch(type)
   {
      case TargetMonster:
      case TargetMissile:
         mobj = other.mobj;
         other.mobj = nullptr;
         break;
      case TargetLine:
         gline = other.gline;
         other.gline = nullptr;
         break;
   }
   coord = other.coord;
   dist = other.dist;
   dangle = other.dangle;
   return *this;
}

static v2fixed_t B_barrelDelta(const Mobj &from, const Mobj &to)
{
   return { getThingX(&from, &to) - from.x, getThingY(&from, &to) - from.y };
}

// Estimate whether a straight moving projectile can reach the player's lane.
// The small fixed work per projectile keeps combat scoring bounded; linked
// portal groups are skipped because their momentum can be transformed.
static double B_projectilePathRisk(const Mobj &player, const Mobj &missile,
                                   v2fixed_t playerVelocity, int playerMoveTics, bool explosive)
{
   if(!(missile.flags & MF_MISSILE) || !missile.damage || !missile.info ||
      missile.groupid != player.groupid)
      return 0.0;

   const double relX = static_cast<double>(getThingX(&player, &missile) - player.x);
   const double relY = static_cast<double>(getThingY(&player, &missile) - player.y);
   const double relZ = static_cast<double>(getThingZ(&player, &missile) - player.z);
   const double relVx = static_cast<double>(missile.momx - playerVelocity.x);
   const double relVy = static_cast<double>(missile.momy - playerVelocity.y);
   const double relVz = static_cast<double>(missile.momz - player.momz);
   const int horizon = kProjectileThreatHorizon;
   const int movingTics = eclamp(playerMoveTics, 0, horizon);
   const fixed_t splashRange = explosive ? kExplosionRadius * FRACUNIT : 0;
   const double clearance = static_cast<double>(player.radius + missile.radius +
                                                kProjectileDodgeMargin + splashRange);
   const double clearanceSquared = clearance * clearance;
   const double verticalSplash = static_cast<double>(splashRange);

   const auto segmentRisk = [&](double startX, double startY, double startZ,
                                double velocityX, double velocityY, double velocityZ,
                                int startTic, int duration) -> double
   {
      if(duration < 0)
         return 0.0;
      const double speedSquared = velocityX * velocityX + velocityY * velocityY;
      double t = 0.0;
      if(speedSquared > 0.0)
         t = eclamp(-(startX * velocityX + startY * velocityY) / speedSquared,
                    0.0, static_cast<double>(duration));
      const double x = startX + velocityX * t;
      const double y = startY + velocityY * t;
      const double distanceSquared = x * x + y * y;
      if(distanceSquared >= clearanceSquared)
         return 0.0;

      const double z = startZ + velocityZ * t;
      const bool verticalOverlap = z + missile.height >= 0.0 && z <= player.height;
      const bool splashOverlap = splashRange > 0 &&
                                 z <= player.height + verticalSplash &&
                                 z + missile.height >= -verticalSplash;
      if(!verticalOverlap && !splashOverlap)
         return 0.0;

      const double distance = std::sqrt(distanceSquared);
      const double urgency = static_cast<double>(horizon + 1 - startTic - t) /
                             static_cast<double>(horizon + 1);
      return eclamp(((clearance - distance) / clearance) * urgency, 0.0, 1.0);
   };

   const double firstRisk = segmentRisk(relX, relY, relZ, relVx, relVy, relVz,
                                        0, movingTics);
   const double atStopX = relX + relVx * movingTics;
   const double atStopY = relY + relVy * movingTics;
   const double atStopZ = relZ + relVz * movingTics;
   const double secondRisk = segmentRisk(atStopX, atStopY, atStopZ,
                                         missile.momx, missile.momy, relVz,
                                         movingTics, horizon - movingTics);
   return emax(firstRisk, secondRisk);
}

static bool B_barrelExplodesFrom(const Mobj &barrel, statenum_t state)
{
   return B_StateEncounters(state, &barrel, nullptr,
      [](statenum_t sn, const mobjinfo_t &, void *) { return states[sn]->action == A_Explode; },
      true);
}

static bool B_barrelBlastPending(const Mobj &barrel)
{
   // State actions execute on entry. Only future states can still explode.
   return barrel.state && barrel.tics >= 0 && B_barrelExplodesFrom(barrel, barrel.state->nextstate);
}

static bool B_barrelHostile(const Mobj &actor, int barrelType)
{
   return actor.type != barrelType && actor.health > 0 && (actor.flags & MF_SHOOTABLE) &&
          !(actor.flags & (MF_FRIEND | MF_NOBLOCKMAP)) &&
          (sentient(&actor) || (actor.flags & MF_COUNTKILL) || (actor.player && deathmatch));
}

static int B_barrelSplashDamage(const Mobj &barrel, const Mobj &target)
{
   if(target.flags2 & (MF2_INVULNERABLE | MF2_DORMANT))
      return 0;
   if(((target.flags2 & MF2_BOSS) || (target.flags4 & MF4_NORADIUSDMG)) &&
      !(barrel.flags4 & MF4_FORCERADIUSDMG))
      return 0;

   const fixed_t distance = B_barrelDelta(barrel, target).chebabs();
   return emax(0, kExplosionRadius - (emax(0, distance - target.radius) >> FRACBITS));
}

static v2fixed_t B_barrelDrift(const player_t &pl, const ticcmd_t &cmd, angle_t angle)
{
   Mobj &player = *pl.mo;
   const int moveLimit = pl.pclass->forwardmove[1]; // Same limits as capCommands.
   int friction = ORIG_FRICTION;
   const int moveFactor = demo_version >= 203 ? P_GetMoveFactor(&player, &friction) : ORIG_FRICTION_FACTOR;
   const fixed_t driftTime = FixedDiv(FRACUNIT, emax(FRACUNIT / 16, FRACUNIT - friction));
   const fixed_t forward = eclamp<int>(cmd.forwardmove, -moveLimit, moveLimit) * moveFactor;
   const fixed_t side = eclamp<int>(cmd.sidemove, -moveLimit, moveLimit) * moveFactor;
   const v2fixed_t velocity = { player.momx + FixedMul(forward, B_AngleCosine(angle)) +
                                             FixedMul(side, B_AngleCosine(angle - ANG90)),
                                player.momy + FixedMul(forward, B_AngleSine(angle)) +
                                             FixedMul(side, B_AngleSine(angle - ANG90)) };
   return velocity.fixedmul(driftTime);
}

struct B_RocketImpactSearch
{
   const Mobj *owner;
   const mobjinfo_t *rocketInfo;
   v2fixed_t start;
   v2fixed_t end;
   fixed_t startZ;
   fixed_t zDelta;
   fixed_t zTicDelta;
   double firstFrac = 2.0;
   fixed_t impactX = 0;
   fixed_t impactY = 0;
   const char *impactKind = nullptr;
   std::unordered_set<const Mobj *> seenThings;
   std::unordered_set<const line_t *> seenLines;
};

static bool B_clipRocketAxis(double origin, double delta, double low, double high,
                             double &enter, double &leave)
{
   if(delta == 0.0)
      return origin >= low && origin <= high;

   double first = (low - origin) / delta;
   double last = (high - origin) / delta;
   if(first > last)
      std::swap(first, last);
   enter = emax(enter, first);
   leave = emin(leave, last);
   return enter <= leave;
}

static bool B_sweptRocketBoxHitsLine(const B_RocketImpactSearch &search, const line_t &line,
                                     double radius, double &enter, double &leave)
{
   const double sx = line.v1->x;
   const double sy = line.v1->y;
   const double ex = line.v2->x;
   const double ey = line.v2->y;
   const double dx = search.end.x - search.start.x;
   const double dy = search.end.y - search.start.y;
   const double lineDx = ex - sx;
   const double lineDy = ey - sy;

   enter = 0.0;
   leave = 1.0;
   if(!B_clipRocketAxis(search.start.x, dx, emin(sx, ex) - radius,
                        emax(sx, ex) + radius, enter, leave) ||
      !B_clipRocketAxis(search.start.y, dy, emin(sy, ey) - radius,
                        emax(sy, ey) + radius, enter, leave))
      return false;

   // Separating axis for the line segment. Expanding its projection by the
   // AABB radius gives the exact continuous swept-box/segment interval.
   const double nx = -lineDy;
   const double ny = lineDx;
   const double firstProjection = sx * nx + sy * ny;
   const double secondProjection = ex * nx + ey * ny;
   const double projectionRadius = radius * (std::fabs(nx) + std::fabs(ny));
   return B_clipRocketAxis(search.start.x * nx + search.start.y * ny,
                           dx * nx + dy * ny,
                           emin(firstProjection, secondProjection) - projectionRadius,
                           emax(firstProjection, secondProjection) + projectionRadius,
                           enter, leave);
}

static void B_considerRocketImpact(B_RocketImpactSearch &search, double fraction,
                                   const char *kind)
{
   if(fraction < 0.0 || fraction >= search.firstFrac)
      return;

   search.firstFrac = fraction;
   search.impactX = static_cast<fixed_t>(search.start.x +
      static_cast<double>(search.end.x - search.start.x) * fraction);
   search.impactY = static_cast<fixed_t>(search.start.y +
      static_cast<double>(search.end.y - search.start.y) * fraction);
   search.impactKind = kind;
}

static bool B_rocketActorIntercept(Mobj *thing, void *context)
{
   auto &search = *static_cast<B_RocketImpactSearch *>(context);
   if(!thing || thing == search.owner || !search.seenThings.insert(thing).second ||
      !(thing->flags & (MF_SOLID | MF_SHOOTABLE | MF_TOUCHY)) ||
      (search.owner->groupid != R_NOGROUP && thing->groupid != R_NOGROUP &&
       thing->groupid != search.owner->groupid) ||
      ((thing->flags3 & MF3_GHOST) && (search.rocketInfo->flags3 & MF3_THRUGHOST)))
      return true;

   const double halfWidth = static_cast<double>(thing->radius + search.rocketInfo->radius);
   double enter = 0.0;
   double leave = 1.0;
   const double dx = search.end.x - search.start.x;
   const double dy = search.end.y - search.start.y;
   if(!B_clipRocketAxis(search.start.x, dx, thing->x - halfWidth, thing->x + halfWidth,
                        enter, leave) ||
      !B_clipRocketAxis(search.start.y, dy, thing->y - halfWidth, thing->y + halfWidth,
                        enter, leave))
      return true;

   const fixed_t thingHeight = (demo_version >= 333 && !comp[comp_theights] &&
                                (thing->flags3 & MF3_3DDECORATION) && thing->info) ?
                                thing->info->height : thing->height;
   const double lowZ = static_cast<double>(thing->z - search.rocketInfo->height);
   const double highZ = static_cast<double>(thing->z + thingHeight);
   const double ticZ = D_abs(search.zTicDelta);
   if(!B_clipRocketAxis(search.startZ, search.zDelta, lowZ - ticZ, highZ + ticZ,
                        enter, leave))
      return true;

   B_considerRocketImpact(search, enter, "actor");
   return true;
}

static void B_considerRocketLine(B_RocketImpactSearch &search, const line_t &line,
                                 double enter, double leave)
{
   if(line.pflags & PS_PASSABLE)
      return; // Portal crossings remap the missile path; leave that behavior alone.

   const bool midTextureBlock = (line.flags & ML_3DMIDTEX) &&
                                !(line.extflags & EX_ML_3DMTPASSPROJ);
   if(!line.backsector || (line.extflags & EX_ML_BLOCKALL) || midTextureBlock)
   {
      B_considerRocketImpact(search, enter, "line");
      return;
   }

   lineopening_t opening;
   opening.calculate(&line);
   const double enterZ = search.startZ + static_cast<double>(search.zDelta) * enter;
   const double leaveZ = search.startZ + static_cast<double>(search.zDelta) * leave;
   const double ticZ = D_abs(search.zTicDelta);
   const double lowZ = emin(enterZ, leaveZ) - ticZ;
   const double highZ = emax(enterZ, leaveZ) + search.rocketInfo->height + ticZ;
   if(opening.openrange <= 0 || lowZ < opening.open.floor ||
      highZ > opening.open.ceiling)
      B_considerRocketImpact(search, enter, "line");
}

static void B_checkRocketLine(line_t *line, void *context)
{
   auto &search = *static_cast<B_RocketImpactSearch *>(context);
   if(!line || !search.seenLines.insert(line).second)
      return;

   const fixed_t margin = search.rocketInfo->radius * 2;
   if(line->bbox[BOXRIGHT] < emin(search.start.x, search.end.x) - margin ||
      line->bbox[BOXLEFT] > emax(search.start.x, search.end.x) + margin ||
      line->bbox[BOXTOP] < emin(search.start.y, search.end.y) - margin ||
      line->bbox[BOXBOTTOM] > emax(search.start.y, search.end.y) + margin)
      return;

   double enter = 0.0;
   double leave = 1.0;
   if(!B_sweptRocketBoxHitsLine(search, *line, search.rocketInfo->radius, enter, leave))
      return;
   B_considerRocketLine(search, *line, enter, leave);
}

static fixed_t B_floorOrCeilingAt(const surface_t &surface, fixed_t x, fixed_t y)
{
   return surface.slope ? P_GetZAt(surface.slope, x, y) : surface.height;
}

static fixed_t B_chebDistanceToSegment(v2fixed_t point, v2fixed_t drift)
{
   const double x0 = point.x;
   const double y0 = point.y;
   const double dx = -static_cast<double>(drift.x);
   const double dy = -static_cast<double>(drift.y);
   double fractions[6] = { 0.0, 1.0, 0.0, 0.0, 0.0, 0.0 };
   int count = 2;
   const auto addCrossing = [&](double origin, double delta)
   {
      if(delta != 0.0)
      {
         const double t = -origin / delta;
         if(t > 0.0 && t < 1.0 && count < 6)
            fractions[count++] = t;
      }
   };
   addCrossing(x0, dx);
   addCrossing(y0, dy);
   addCrossing(x0 - y0, dx - dy);
   addCrossing(x0 + y0, dx + dy);
   double clearance = std::numeric_limits<double>::max();
   for(int i = 0; i < count; ++i)
   {
      const double x = x0 + dx * fractions[i];
      const double y = y0 + dy * fractions[i];
      clearance = emin(clearance, emax(std::fabs(x), std::fabs(y)));
   }
   return static_cast<fixed_t>(clearance);
}

static bool B_rocketNearOriginImpact(const Mobj &owner, const mobjinfo_t &rocketInfo,
                                    angle_t angle, fixed_t slope, v2fixed_t playerDrift,
                                    const char **impactKind, fixed_t *impactClearance)
{
   if(owner.groupid != R_NOGROUP || !blockmap || !blockmaplump || !blocklinks ||
      bmapwidth <= 0 || bmapheight <= 0 ||
      !rocketInfo.radius || !rocketInfo.height)
      return false;

   const fixed_t blastBuffer = kExplosionRadius * FRACUNIT + owner.radius + 16 * FRACUNIT;
   const fixed_t scanRadius = blastBuffer + playerDrift.chebabs() + rocketInfo.radius;
   const fixed_t cosine = B_AngleCosine(angle);
   const fixed_t sine = B_AngleSine(angle);
   const fixed_t dominant = emax(D_abs(cosine), D_abs(sine));
   if(dominant <= 0)
      return false;

   // Scan only as far as an impact could still splash the player's projected
   // start-to-drift segment. The half-step spawn check lies inside this corridor.
   const fixed_t pathLength = FixedDiv(scanRadius, dominant);
   B_RocketImpactSearch search;
   search.owner = &owner;
   search.rocketInfo = &rocketInfo;
   search.start = { owner.x, owner.y };
   search.end = { owner.x + FixedMul(pathLength, cosine),
                  owner.y + FixedMul(pathLength, sine) };
   search.startZ = owner.z + 32 * FRACUNIT - owner.floorclip;
   search.zDelta = FixedMul(pathLength, slope);
   search.zTicDelta = FixedMul(rocketInfo.speed, slope);

   // Follow current sector floor and ceiling geometry along the short corridor.
   const fixed_t sectorStep = 4 * FRACUNIT;
   for(fixed_t distance = 0;;)
   {
      const fixed_t x = owner.x + FixedMul(distance, cosine);
      const fixed_t y = owner.y + FixedMul(distance, sine);
      const fixed_t z = search.startZ + FixedMul(distance, slope);
      const fixed_t planeMargin = rocketInfo.radius;
      const fixed_t xs[] = { x, x - planeMargin, x + planeMargin,
                             x - planeMargin, x + planeMargin };
      const fixed_t ys[] = { y, y - planeMargin, y - planeMargin,
                             y + planeMargin, y + planeMargin };
      for(int i = 0; i < 5; ++i)
      {
         const sector_t *sector = R_PointInSubsector(xs[i], ys[i])->sector;
         if(!sector)
            continue;
         const fixed_t ticZ = D_abs(search.zTicDelta);
         const bool floorBlocks = !(sector->srf.floor.pflags & PS_PASSABLE) &&
                                  z - ticZ < B_floorOrCeilingAt(sector->srf.floor, xs[i], ys[i]);
         const bool ceilingBlocks = !(sector->srf.ceiling.pflags & PS_PASSABLE) &&
                                   z + rocketInfo.height + ticZ >
                                      B_floorOrCeilingAt(sector->srf.ceiling, xs[i], ys[i]);
         if(floorBlocks || ceilingBlocks)
            B_considerRocketImpact(search, static_cast<double>(distance) / pathLength, "plane");
      }
      if(distance == pathLength)
         break;
      distance = emin(distance + sectorStep, pathLength);
   }

   const fixed_t thingMargin = rocketInfo.radius + MAXRADIUS;
   const int thingXL = (emin(search.start.x, search.end.x) - thingMargin - bmaporgx) >> MAPBLOCKSHIFT;
   const int thingXH = (emax(search.start.x, search.end.x) + thingMargin - bmaporgx) >> MAPBLOCKSHIFT;
   const int thingYL = (emin(search.start.y, search.end.y) - thingMargin - bmaporgy) >> MAPBLOCKSHIFT;
   const int thingYH = (emax(search.start.y, search.end.y) + thingMargin - bmaporgy) >> MAPBLOCKSHIFT;
   for(int bx = thingXL; bx <= thingXH; ++bx)
      for(int by = thingYL; by <= thingYH; ++by)
         P_BlockThingsIterator(bx, by, B_rocketActorIntercept, &search);

   const fixed_t lineMargin = rocketInfo.radius * 2;
   const int lineXL = eclamp((emin(search.start.x, search.end.x) - lineMargin - bmaporgx) >> MAPBLOCKSHIFT,
                             0, bmapwidth - 1);
   const int lineXH = eclamp((emax(search.start.x, search.end.x) + lineMargin - bmaporgx) >> MAPBLOCKSHIFT,
                             0, bmapwidth - 1);
   const int lineYL = eclamp((emin(search.start.y, search.end.y) - lineMargin - bmaporgy) >> MAPBLOCKSHIFT,
                             0, bmapheight - 1);
   const int lineYH = eclamp((emax(search.start.y, search.end.y) + lineMargin - bmaporgy) >> MAPBLOCKSHIFT,
                             0, bmapheight - 1);
   for(int bx = lineXL; bx <= lineXH; ++bx)
   {
      for(int by = lineYL; by <= lineYH; ++by)
      {
         const int offset = by * bmapwidth + bx;
         for(auto *link = polyblocklinks ? polyblocklinks[offset] : nullptr; link;
             link = link->dllNext)
         {
            polyobj_t *poly = (*link)->po;
            for(int i = 0; i < poly->numLines; ++i)
               B_checkRocketLine(poly->lines[i], &search);
         }

         const int *list = blockmaplump + *(blockmap + offset);
         if((!demo_compatibility && demo_version < 342) ||
            (demo_version >= 342 && skipblstart))
            ++list;
         for(; *list != -1; ++list)
            if(*list >= 0 && *list < numlines)
               B_checkRocketLine(&lines[*list], &search);
      }
   }

   if(search.firstFrac > 1.0)
      return false;

   const v2fixed_t impactFromPlayer = { search.impactX - owner.x, search.impactY - owner.y };
   const fixed_t clearance = B_chebDistanceToSegment(impactFromPlayer, playerDrift);
   if(clearance > blastBuffer)
      return false;
   if(impactKind)
      *impactKind = search.impactKind ? search.impactKind : "unknown";
   if(impactClearance)
      *impactClearance = clearance;
   return true;
}

static bool B_rocketShotSafe(player_t &pl, const ticcmd_t &cmd, angle_t angle, bool &unsafeImpact)
{
   static bool loggedNoIntercept = false;
   static bool loggedImpactBlocked = false;
   static bool loggedNearOriginBlocked = false;
   static bool loggedAllowed = false;
   Mobj &player = *pl.mo;
   if(player.groupid != R_NOGROUP)
      return true; // Do not veto shots where a linked portal may remap impact distance.
   Mobj *aimTarget = nullptr;
   angle_t missileAngle = angle;
   fixed_t missileSlope = P_PlayerPitchSlope(&pl);
   const fixed_t aimDistance = 16 * 64 * FRACUNIT;
   const angle_t aimOffset = 1u << 26;

   if(autoaim)
   {
      // Mirror the actual player-missile autoaim order and retain its aim angle.
      int mask = demo_version < 203 ? false : true;
      const bool hadmask = !!mask;
      const bool avoidfriendsideaim = demo_version >= 401 ||
         (ancient_demo && GameModeInfo->type == Game_Heretic);
      do
      {
         missileSlope = P_AimLineAttack(&player, missileAngle, aimDistance, mask);
         aimTarget = clip.linetarget;
         if(mask || !hadmask || !avoidfriendsideaim)
         {
            if(!clip.linetarget)
            {
               missileAngle += aimOffset;
               missileSlope = P_AimLineAttack(&player, missileAngle, aimDistance, mask);
               aimTarget = clip.linetarget;
            }
            if(!clip.linetarget)
            {
               missileAngle -= 2 * aimOffset;
               missileSlope = P_AimLineAttack(&player, missileAngle, aimDistance, mask);
               aimTarget = clip.linetarget;
            }
         }
         if(!clip.linetarget)
         {
            missileAngle = angle;
            missileSlope = P_PlayerPitchSlope(&pl);
            aimTarget = nullptr;
         }
      }
      while(mask && (mask = false, !clip.linetarget));
   }
   else
   {
      // With autoaim disabled, inspect only the read-only centerline target.
      P_AimLineAttack(&player, missileAngle, aimDistance, false);
      aimTarget = clip.linetarget;
      missileSlope = P_PlayerPitchSlope(&pl);
   }

   const int barrelType = E_ThingNumForDEHNum(MT_BARREL);
   if(!aimTarget || !B_barrelHostile(*aimTarget, barrelType) || !P_CheckSight(&player, aimTarget))
   {
      if(!loggedNoIntercept)
      {
         fprintf(stderr, "DoomScape: rocket-guard blocked map=%s tic=%d reason=no-hostile-aim-target\n",
                 gamemapname ? gamemapname : "?", leveltime);
         loggedNoIntercept = true;
      }
      return false;
   }

   const int rocketType = E_SafeThingType(MT_ROCKET);
   if(rocketType < 0 || rocketType >= NUMMOBJTYPES || !mobjinfo[rocketType])
      return false;

   const v2fixed_t drift = B_barrelDrift(pl, cmd, angle);
   const char *nearImpactKind = nullptr;
   fixed_t nearImpactClearance = 0;
   if(B_rocketNearOriginImpact(player, *mobjinfo[rocketType], missileAngle,
                               missileSlope, drift, &nearImpactKind,
                               &nearImpactClearance))
   {
      unsafeImpact = true;
      if(!loggedNearOriginBlocked)
      {
         fprintf(stderr, "DoomScape: rocket-guard blocked map=%s tic=%d reason=near-origin-impact kind=%s clearance=%d drift=%d,%d\n",
                 gamemapname ? gamemapname : "?", leveltime,
                 nearImpactKind ? nearImpactKind : "unknown",
                 nearImpactClearance >> FRACBITS,
                 drift.x >> FRACBITS, drift.y >> FRACBITS);
         loggedNearOriginBlocked = true;
      }
      return false;
   }

   // Keep the whole predicted player segment outside the intended target's
   // blast margin, not only its endpoint.
   const fixed_t clearance = B_chebDistanceToSegment(B_barrelDelta(player, *aimTarget), drift) -
                             mobjinfo[rocketType]->radius;
   const fixed_t requiredClearance = kExplosionRadius * FRACUNIT + player.radius + 16 * FRACUNIT;
   if(clearance <= requiredClearance)
   {
      unsafeImpact = true;
      if(!loggedImpactBlocked)
      {
         fprintf(stderr, "DoomScape: rocket-guard blocked map=%s tic=%d reason=impact-clearance target=%s clearance=%d required=%d drift=%d,%d\n",
                 gamemapname ? gamemapname : "?", leveltime,
                 aimTarget->info->name, clearance >> FRACBITS,
                 requiredClearance >> FRACBITS, drift.x >> FRACBITS, drift.y >> FRACBITS);
         loggedImpactBlocked = true;
      }
      return false;
   }

   if(!loggedAllowed)
   {
      fprintf(stderr, "DoomScape: rocket-guard allowed map=%s tic=%d target=%s clearance=%d required=%d aim-offset=%d\n",
              gamemapname ? gamemapname : "?", leveltime,
              aimTarget->info->name, clearance >> FRACBITS,
              requiredClearance >> FRACBITS,
              static_cast<int16_t>((missileAngle - angle) >> 16));
      loggedAllowed = true;
   }
   return true;
}

static bool B_barrelDriftIsSafe(v2fixed_t delta, v2fixed_t drift, fixed_t buffer)
{
   const v2fixed_t projected = delta - drift;
   // Keep the whole drift segment outside the blast buffer.
   return (delta.x > buffer && projected.x > buffer) || (delta.x < -buffer && projected.x < -buffer) ||
          (delta.y > buffer && projected.y > buffer) || (delta.y < -buffer && projected.y < -buffer);
}

static bool B_verifyBarrelExplosion(const Mobj &barrel)
{
   if(barrel.info->dmgspecial || barrel.info->xdeathstate != NullStateNum ||
      (barrel.flags & MF_BOUNCES) || barrel.special)
      return false;

   // Only model a finite death sequence with one standard radius attack.
   bool explodes = false;
   statenum_t state = barrel.info->deathstate;
   for(int statesLeft = 16; statesLeft > 0 && state != NullStateNum; --statesLeft)
   {
      const state_t &frame = *states[state];
      if(frame.action == A_Explode && !explodes)
         explodes = true;
      else if(frame.action && frame.action != A_Scream)
         return false;

      state = frame.tics < 0 ? NullStateNum : frame.nextstate;
   }
   return explodes && state == NullStateNum;
}

struct BarrelChain
{
   enum { MaxBarrels = 16, MaxHostiles = 64 };
   const Mobj *barrels[MaxBarrels] = {};
   const Mobj *hostiles[MaxHostiles] = {};
   int barrelDamage[MaxBarrels][MaxBarrels] = {};
   int hostileDamage[MaxBarrels][MaxHostiles] = {};
   int barrelCount = 0;
   int hostileCount = 0;
   int current = 0;
   int blocksLeft = 256;
   int thingsLeft = 1024;
   bool scoreHostiles = false;
   const Mobj *unsafeBarrel = nullptr;

   bool scan(const Mobj &first, const Mobj &player, v2fixed_t drift, fixed_t buffer, bool score)
   {
      scoreHostiles = score;
      barrels[barrelCount++] = &first;
      for(; current < barrelCount; ++current)
      {
         const Mobj &spot = *barrels[current];
         if(!B_verifyBarrelExplosion(spot))
            return false;
         if(!B_barrelDriftIsSafe(B_barrelDelta(player, spot), drift, buffer))
         {
            unsafeBarrel = &spot;
            return false;
         }

         const fixed_t range = kExplosionRadius * FRACUNIT + MAXRADIUS;
         fixed_t bounds[4];
         bounds[BOXTOP] = spot.y + range;
         bounds[BOXBOTTOM] = spot.y - range;
         bounds[BOXLEFT] = spot.x - range;
         bounds[BOXRIGHT] = spot.x + range;
         if(!P_TransPortalBlockWalker(bounds, spot.groupid, false, [this](int x, int y, int group)
         {
            if(blocksLeft-- == 0)
               return false;
            return P_BlockThingsIterator(x, y, group, [](Mobj *other, void *context)
            {
               return static_cast<BarrelChain *>(context)->recordHit(*other);
            }, this);
         }))
            return false;
      }
      return true;
   }

   bool recordHit(const Mobj &other)
   {
      if(thingsLeft-- == 0)
         return false;

      const Mobj &spot = *barrels[current];
      const bool isBarrel = other.type == spot.type;
      if(&other == &spot || other.health <= 0 || !(other.flags & (MF_SHOOTABLE | MF_BOUNCES)) ||
         (!isBarrel && (!scoreHostiles || !B_barrelHostile(other, spot.type))))
         return true;

      const int damage = B_barrelSplashDamage(spot, other);
      if(!damage || !P_CheckSight(&other, &spot))
         return true;

      if(isBarrel)
      {
         // Include partial hits in the safety scan because several blasts can finish a barrel.
         const auto end = barrels + barrelCount;
         const int index = std::find(barrels, end, &other) - barrels;
         if(index == barrelCount)
         {
            if(barrelCount == MaxBarrels)
               return false;
            barrels[barrelCount++] = &other;
         }
         barrelDamage[current][index] = damage;
      }
      else
      {
         const auto end = hostiles + hostileCount;
         const int index = std::find(hostiles, end, &other) - hostiles;
         if(index == hostileCount)
         {
            if(hostileCount == MaxHostiles)
               return false;
            hostiles[hostileCount++] = &other;
         }
         hostileDamage[current][index] = damage;
      }
      return true;
   }

   int hostileBenefit() const
   {
      int queue[MaxBarrels] = { 0 };
      bool ignited[MaxBarrels] = { true };
      int barrelTotals[MaxBarrels] = {};
      int hostileTotals[MaxHostiles] = {};
      int queued = 1;
      for(int next = 0; next < queued; ++next)
      {
         const int index = queue[next];
         for(int i = 1; i < barrelCount; ++i)
         {
            if(ignited[i])
               continue;
            barrelTotals[i] += barrelDamage[index][i];
            if(barrelTotals[i] >= barrels[i]->health)
            {
               ignited[i] = true;
               queue[queued++] = i;
            }
         }
         for(int i = 0; i < hostileCount; ++i)
            hostileTotals[i] += hostileDamage[index][i];
      }

      int benefit = 0;
      for(int i = 0; i < hostileCount; ++i)
         benefit += emin(hostiles[i]->health, hostileTotals[i]);
      return benefit;
   }
};

bool Bot::tryBarrelShot(const Collection<Target> &targets, const PODCollection<const Mobj *> &barrels,
                       angle_t shotAngle, const Mobj *cleanup, const Mobj **unsafeBarrel)
{
   Mobj &player = *pl->mo;
   const weaponinfo_t *weapon = pl->readyweapon;
   const auto *weaponState = pl->psprites[0].state;
   if(demo_version < 203 || !autoaim || !weapon || pl->pendingweapon || !weaponState ||
      !P_WeaponHasAmmo(pl, weapon) ||
      player.reactiontime || (player.flags & MF_JUSTATTACKED) || player.z > player.zref.floor ||
      (player.flags4 & MF4_FLY) || (!cleanup && m_hasPath && m_intoSwitch) || cmd->weaponID ||
      (demo_version < 401 && (cmd->buttons & BT_CHANGE)) ||
      (demo_version >= 401 && (cmd->buttons & BTN_ATTACK_ALT)) ||
      (cmd->buttons & (BT_USE | BT_SPECIAL)) ||
      (!cleanup && std::any_of(targets.begin(), targets.end(),
                              [](const Target &t) { return t.type == TargetLine; })))
      return false;

   const BotWeaponInfo &bwi = g_botweapons[pl->pclass][weapon];
   if(!(bwi.flags & BWI_HITSCAN) || (bwi.flags & (BWI_MISSILE | BWI_DANGEROUS)))
      return false;

   const bool ready = weaponState->action == A_WeaponReady;
   if((!ready && !m_barrelShotTarget && !cleanup) || m_movementState == MovementState::Retreat)
      return false;

   const ticcmd_t prior = *cmd;
   cmd->forwardmove = cmd->sidemove = 0;
   const bool avoidingLedge = stepLedges(true, {});
   *cmd = prior;
   if(avoidingLedge)
      return false;

   const int barrelType = E_ThingNumForDEHNum(MT_BARREL);
   const fixed_t buffer = kExplosionRadius * FRACUNIT + 2 * player.radius;
   Mobj *directTarget = nullptr;
   bool checkedDirect = !(cmd->buttons & BT_ATTACK);
   int candidatesLeft = 3;
   for(const Mobj *candidate : barrels)
   {
      if((cleanup && candidate != cleanup) || (m_barrelShotTarget && candidate != m_barrelShotTarget))
         continue;
      const Mobj &barrel = *candidate;
      const v2fixed_t delta = B_barrelDelta(player, barrel);
      if(delta.chebabs() <= buffer)
         continue;

      // Acquire a nearby angle and keep a verified target centered while the shot winds up.
      const angle_t reference = cleanup ? player.angle : shotAngle;
      const int16_t correction = static_cast<int16_t>((delta.angle() - reference + (1u << 15)) >> 16);
      const int turn = cleanup ? correction : cmd->angleturn + correction;
      // Let a safe, profitable chain shot earn a modest turn outside the old 11-degree cone.
      // Keep the total one-tic turn bounded so combat aim cannot swing behind the bot.
      if(!cleanup && ((!m_barrelShotTarget && std::abs(correction) > 3840) || std::abs(turn) > 5000))
         continue;

      const angle_t angle = reference + (static_cast<angle_t>(correction) << 16);
      if(candidatesLeft-- == 0)
         break;
      Mobj *aimedTarget = nullptr;
      CAM_AimLineAttack(&player, angle, MISSILERANGE / 2, false, &aimedTarget);
      if(aimedTarget != &barrel)
         continue;

      if(!cleanup && !checkedDirect)
      {
         CAM_AimLineAttack(&player, shotAngle, MISSILERANGE / 2, false, &directTarget);
         checkedDirect = true;
      }

      // Brake for the firing sequence and test the same movement that will actually run.
      const int commandTurn = cleanup ? eclamp(turn, -4096, 4096) : turn;
      const angle_t commandAngle = player.angle + (static_cast<angle_t>(commandTurn) << 16);
      moveUnderPressure({}, commandAngle);
      const ticcmd_t braking = *cmd;
      *cmd = prior;
      const v2fixed_t drift = B_barrelDrift(*pl, braking, commandAngle);
      BarrelChain chain;
      if(!chain.scan(barrel, player, drift, buffer, !cleanup))
      {
         if(unsafeBarrel)
            *unsafeBarrel = chain.unsafeBarrel;
         continue;
      }

      int directBenefit = 0;
      if(directTarget && B_barrelHostile(*directTarget, barrelType))
      {
         const int shotDamage = bwi.calcHitscanDamage(B_barrelDelta(player, *directTarget).sqrtabs(),
            directTarget->radius, directTarget->height, false, !pl->refire);
         directBenefit = emin(directTarget->health, shotDamage);
      }
      const int blastBenefit = cleanup ? 0 : chain.hostileBenefit();
      if(cleanup || (blastBenefit > 0 && blastBenefit >= directBenefit))
      {
         *cmd = braking;
         cmd->angleturn = commandTurn;
         m_movementState = MovementState::HoldRange;
         if(ready && turn == commandTurn)
         {
            if(!m_barrelShotTarget)
            {
               m_barrelShotTarget = &barrel;
               m_barrelShotUntil = leveltime + 2 * TICRATE;
            }
            m_barrelFireUntil = leveltime + bwi.timeToFire;
            cmd->buttons |= BT_ATTACK;
         }
         else
         {
            // Release through recovery so the next pistol shot uses first-shot accuracy.
            cmd->buttons &= ~BT_ATTACK;
         }
         return true;
      }
   }
   return false;
}

//
// Populates the target list, detects nearby barrels, and reports visible combat threats.
//
bool Bot::enemyVisible(Collection<Target> &targets, PODCollection<const Mobj *> &barrels,
                       PODCollection<const Mobj *> &solidBarrels, PODCollection<const Mobj *> &routeBarrels,
                       PODCollection<const Mobj *> &combatBlockers,
                       bool &barrelInRange, const Mobj *&dyingBarrel, const Mobj *&cleanupTarget)
{
    camsightparams_t cam;
    cam.setLookerMobj(pl->mo);

   bool combatThreat = false;
   const Mobj &player = *pl->mo;
   const int barrelType = E_ThingNumForDEHNum(MT_BARREL);
   const fixed_t blastRange = kExplosionRadius * FRACUNIT + player.radius;
   const v2fixed_t drift = m_realVelocity.fixedmul(DRIFT_TIME);
   // Leave room for the next movement tic while the barrel is still counting down.
   fixed_t nearestBlast = blastRange + player.radius;

   for(const Thinker *th = thinkercap.next; th != &thinkercap; th = th->next)
   {
      const Mobj *mo = thinker_cast<const Mobj *>(th);
      if(!mo)
         continue;
      if(mo != &player && mo->groupid == player.groupid && (mo->flags & MF_SOLID) &&
         !(mo->flags & (MF_NOBLOCKMAP | MF_NOCLIP)) &&
         positionDistance(v2fixed_t(*mo), m_lastPosition) < kRetreatRange + player.radius + mo->radius)
         combatBlockers.add(mo);

      if(mo->type == barrelType)
      {
         if(mo == m_barrelCleanupTarget && mo->groupid == player.groupid)
            cleanupTarget = mo;
         const v2fixed_t delta = B_barrelDelta(player, *mo);
         const fixed_t distance = delta.chebabs();
         if(mo->health > 0)
         {
            if(mo->groupid == player.groupid && (mo->flags & MF_SOLID) &&
               !(mo->flags & (MF_NOBLOCKMAP | MF_NOCLIP)) &&
               distance < 96 * FRACUNIT + player.radius + mo->radius)
               solidBarrels.add(mo);
            if((m_barrelRouteValid || (m_lastCombatTic >= 0 &&
                  leveltime - m_lastCombatTic - m_barrelCleanupPause <= 5 * TICRATE)) &&
               mo->groupid == player.groupid && distance < 320 * FRACUNIT &&
               (mo->flags & MF_SOLID) && (mo->flags & MF_SHOOTABLE) &&
               !(mo->flags & (MF_NOBLOCKMAP | MF_NOCLIP | MF_FRIEND)))
               routeBarrels.add(mo);

            // Intact barrels can block a shot or offer splash damage. Only hostiles drive combat movement.
            if(distance < blastRange)
               barrelInRange = true;
            else if((mo->flags & MF_SHOOTABLE) && !(mo->flags & (MF_NOBLOCKMAP | MF_FRIEND)) &&
                    distance < MISSILERANGE / 2 && delta.sqrtabs() < MISSILERANGE / 2)
            {
               cam.setTargetMobj(mo);
               if(CAM_CheckSight(cam))
                  barrels.add(mo);
            }
         }
         else
         {
            const fixed_t driftDistance = emin(distance, (delta - drift).chebabs());
            if(driftDistance < nearestBlast && P_CheckSight(&player, mo) && B_barrelBlastPending(*mo))
            {
               dyingBarrel = mo;
               nearestBlast = driftDistance;
            }
         }
         continue;
      }
      // Neither target type can pass the Euclidean range test when either axis is out of range.
      if((v2fixed_t(*mo) - v2fixed_t(player)).chebabs() >= MISSILERANGE / 2)
         continue;
      Target target;
      if(mo->flags & MF_SHOOTABLE && !(mo->flags & (MF_NOBLOCKMAP | MF_FRIEND)) && mo->health > 0 &&
         (!mo->player || deathmatch))
      {
         target = Target(*mo, *pl->mo, false);
      }
      else if(mo->flags & MF_MISSILE && mo->flags & MF_NOBLOCKMAP && mo->momx | mo->momy &&
              mo->damage && mo->target != pl->mo)
      {
         target = Target(*mo, *pl->mo, true);
      }
      if (target.mobj && target.dist < MISSILERANGE / 2)
      {
         cam.setTargetMobj(mo);
         if (CAM_CheckSight(cam))
         {
            combatThreat = true;
            targets.add(std::move(target));
            std::push_heap(targets.begin(), targets.end());
         }
      }
   }

   if(m_path.end.kind == BotPathEnd::KindWalkLine && EV_IsGunSpecial(*m_path.end.walkLine) &&
      ss->linelist.count(m_path.end.walkLine) &&
      checkGunSwitchReach(v2fixed_t(*pl->mo), *m_path.end.walkLine) &&
      (exitGoal(EV_ActionForSpecialOrGen(m_path.end.walkLine->special)).announcement ||
       LevelStateStack::Peek(*m_path.end.walkLine, *pl, nullptr)))
   {
      // Check if accessible
      targets.add({ *m_path.end.walkLine, *pl->mo });
      std::push_heap(targets.begin(), targets.end());
   }
   return combatThreat;
}

static bool B_hasWeaponChangeRequest(const player_t &player, const ticcmd_t &command)
{
   return player.pendingweapon || command.weaponID ||
          (demo_version < 401 && (command.buttons & BT_CHANGE));
}

static bool B_readyMeleeWeapon(const player_t &player)
{
   const weaponinfo_t *weapon = player.readyweapon;
   return weapon && (weapon->dehnum == wp_fist || weapon->dehnum == wp_chainsaw) &&
          player.psprites[0].state && player.psprites[0].state->action == A_WeaponReady;
}

static const weaponinfo_t *B_resolveWeaponChange(const player_t *player, const weaponinfo_t *weapon)
{
   if(!player || !weapon)
      return nullptr;

   if(demo_version < 401 && demo_compatibility)
   {
      if(weapon->dehnum == wp_supershotgun)
         return enable_ssg ? weapon : nullptr;
      if(weapon->dehnum == wp_shotgun && enable_ssg &&
         E_PlayerOwnsWeaponForDEHNum(player, wp_supershotgun) &&
         !E_WeaponIsCurrentDEHNum(player, wp_supershotgun))
         return E_WeaponForDEHNum(wp_supershotgun);
   }

   return weapon;
}

static bool B_weaponCanBeSelected(const player_t *player, const weaponinfo_t *weapon)
{
   const weaponinfo_t *selected = B_resolveWeaponChange(player, weapon);
   return selected && E_PlayerOwnsWeapon(player, selected) && P_WeaponHasAmmo(player, selected) &&
          (demo_version < 401 || E_FindFirstWeaponSlot(player, selected));
}

static bool B_requestWeaponChange(player_t *player, ticcmd_t *command, const weaponinfo_t *weapon)
{
   if(!B_weaponCanBeSelected(player, weapon))
      return false;
   const weaponinfo_t *selected = B_resolveWeaponChange(player, weapon);

   if(demo_version >= 401)
   {
      const weaponslot_t *slot = E_FindFirstWeaponSlot(player, selected);
      if(!slot)
         return false;
      command->weaponID = selected->id + 1;
      command->slotIndex = slot->slotindex;
   }
   else
   {
      command->weaponID = 0;
      command->slotIndex = 0;
      command->buttons &= ~BT_WEAPONMASK;
      command->buttons |= BT_CHANGE;
      const int dehnum = demo_compatibility && selected->dehnum == wp_supershotgun ?
                         wp_shotgun : selected->dehnum;
      command->buttons |= dehnum << BT_WEAPONSHIFT;
   }

   // Releasing attack alone does not stop an already queued missile state.
   command->buttons &= ~BT_ATTACK;
   return true;
}

void Bot::pickRandomWeapon(const Target &target)
{
   if(B_hasWeaponChangeRequest(*pl, *cmd))
      return;

   const bool closeLostSoul = target.type == TargetMonster && target.mobj &&
      target.mobj->type == E_ThingNumForDEHNum(MT_SKULL) && target.dist <= 4 * MELEERANGE;
   const weaponinfo_t *guns[NUMWEAPONS] = {};
   int num = 0;
   const auto add = [&](const weaponinfo_t *requested)
   {
      const weaponinfo_t *weapon = B_resolveWeaponChange(pl, requested);
      if(weapon && weapon != pl->readyweapon && B_weaponCanBeSelected(pl, weapon) &&
         std::find(guns, guns + num, weapon) == guns + num)
         guns[num++] = weapon;
   };

   // These are safe, non-explosive fallbacks. Rocket choice belongs to the
   // scorer and launch guard; BFG damage remains intentionally unmodelled.
   const weaponinfo_t *const ssg = E_WeaponForDEHNum(wp_supershotgun);
   const bool ownsSSG = ssg && E_PlayerOwnsWeapon(pl, ssg);
   if(closeLostSoul)
   {
      add(E_WeaponForDEHNum(ownsSSG ? wp_supershotgun : wp_shotgun));
      add(E_WeaponForDEHNum(wp_chaingun));
   }
   if(!ownsSSG)
      add(E_WeaponForDEHNum(wp_shotgun));
   add(E_WeaponForDEHNum(wp_chaingun));
   if(ownsSSG)
      add(ssg);
   add(E_WeaponForDEHNum(wp_pistol));

   if(!num)
      return;

   B_requestWeaponChange(pl, cmd, guns[random() % num]);
}

//
// Rough approximation of player health, counting also his armour
//
inline static int B_calcPlayerHealth(const player_t *pl)
{
   return pl->armordivisor ? pl->mo->health + emin(pl->armorpoints * pl->armorfactor / pl->armordivisor, pl->mo->health) : pl->mo->health;
}

//
// Whether the bot should chat, optionally limited by a timeout (with a given
// variable)
//
bool Bot::shouldChat(int intervalSec, int timekeeper) const
{
   // TODO: also check whether players[0] is not human-controlled
   return pl - players > 0 && (!intervalSec || !timekeeper ||
                               timekeeper + intervalSec * TICRATE < gametic);
}

static bool B_countedEnemy(const Mobj &actor)
{
   return actor.health > 0 && (actor.flags & MF_COUNTKILL) && (actor.flags & MF_SHOOTABLE) &&
          !(actor.flags & (MF_FRIEND | MF_NOBLOCKMAP)) && !actor.player;
}

static unsigned B_activeBossActorFlags()
{
   // Mirror a_doom.cpp's boss_specs table. A monster is a resupply target only
   // when its type flag and this level's enabled boss special agree.
   static const struct
   {
      unsigned thingFlag;
      unsigned levelFlag;
   } requiredBosses[] =
   {
      { MF2_MAP07BOSS1, BSPEC_MAP07_1 },
      { MF2_MAP07BOSS2, BSPEC_MAP07_2 },
      { MF2_E1M8BOSS,   BSPEC_E1M8 },
      { MF2_E2M8BOSS,   BSPEC_E2M8 },
      { MF2_E3M8BOSS,   BSPEC_E3M8 },
      { MF2_E4M6BOSS,   BSPEC_E4M6 },
      { MF2_E4M8BOSS,   BSPEC_E4M8 },
   };

   unsigned flags = 0;
   for(const auto &boss : requiredBosses)
      if(LevelInfo.bossSpecs & boss.levelFlag)
         flags |= boss.thingFlag;
   return flags;
}

static bool B_isActiveBossGate(const Mobj &actor)
{
   return B_countedEnemy(actor) && (actor.flags2 & B_activeBossActorFlags());
}

struct B_BossActorScan
{
   unsigned liveFlags = 0;
   unsigned deadFlags = 0;
};

static B_BossActorScan B_scanActiveBossActors(unsigned actorFlags)
{
   B_BossActorScan result;
   for(Thinker *thinker = thinkercap.next; thinker != &thinkercap; thinker = thinker->next)
   {
      Mobj *actor = thinker_cast<Mobj *>(thinker);
      if(!actor || !(actor->flags & MF_COUNTKILL) ||
         (actor->flags & (MF_FRIEND | MF_NOBLOCKMAP)) || actor->player)
         continue;

      const unsigned matches = actor->flags2 & actorFlags;
      if(!matches)
         continue;
      if(actor->health > 0 && (actor->flags & MF_SHOOTABLE))
         result.liveFlags |= matches;
      else if(actor->health <= 0)
         result.deadFlags |= matches;
   }
   return result;
}

const Bot::Target *Bot::pickBestTarget(const Collection<Target>& targets, CombatInfo &cinfo)
{
   double totalThreat = 0;
   size_t i = 0;
   for(; i < targets.getLength(); ++i)
      if(targets[i].type != TargetMissile)
         break;
   const Target* highestThreat = i < targets.getLength() ? &targets[i] : &targets[0];

   // Score only a bounded set of visible projectiles. A projectile counts as
   // combat pressure only when its current trajectory crosses the
   // player's projected lane within the half-second response window.
   int projectileChecks = 0;
   for(const Target &target : targets)
   {
      if(target.type != TargetMissile || projectileChecks >= CombatInfo::MaxProjectileThreats)
         continue;
      ++projectileChecks;
      const bool explosive = B_MobjDeathExplosion(*target.mobj) != 0;
      const double risk = B_projectilePathRisk(*pl->mo, *target.mobj, m_realVelocity,
                                                kProjectileThreatHorizon, explosive);
      if(risk <= 0.0)
         continue;
      cinfo.hasProjectileThreat = true;
      cinfo.projectileThreats[cinfo.projectileThreatCount] = &target;
      cinfo.projectileSplash[cinfo.projectileThreatCount] = explosive;
      ++cinfo.projectileThreatCount;
      ++cinfo.rangedThreats;
      if(risk > cinfo.projectileRisk)
      {
         cinfo.projectileRisk = risk;
         cinfo.mostDangerousProjectile = &target;
      }
   }
   /*
    * Count the skips.
    *
    * v1.8.8's target-selection defect is confirmed: the bot goes 181 tics under
    * fire with no target (round 85). Reading this initialisation (round 96) shows
    * the rating loop below is skipped entirely when `i` reaches the end of
    * `targets` -- which happens when every element is a missile. That is the
    * candidate mechanism, and this is the measurement that confirms or refutes it.
    *
    * Think rate, inside the function: a sampler cannot resolve an event shorter
    * than its own period (round 81). Rate-limited because this runs every think.
    */
   if (!(i < targets.getLength() && targets[i].type != TargetLine))
   {
      static unsigned skipCount = 0;
      if((++skipCount & 31u) == 1u)
      {
         fprintf(stderr, "DoomScape: target loop SKIPPED len=%u i=%u types=[",
                 (unsigned)targets.getLength(), (unsigned)i);
         for(size_t k = 0; k < targets.getLength() && k < 10; ++k)
            fprintf(stderr, "%d ", (int)targets[k].type);
         fprintf(stderr, "]\n");
      }
   }
   if (i < targets.getLength() && targets[i].type != TargetLine)
   {
      double highestThreatRating = -DBL_MAX, threat;
      fixed_t shortestDist = D_MAXINT;

      const Target* closestThreat = &targets[0];
      double closestThreatRating;

      const Target* currentTargetInSight = nullptr;
      double currentTargetRating;

      const Target *summonerThreat = nullptr;
      double summonerThreatRating = -DBL_MAX;

      for (const Target& target : targets)
      {
         if (target.type != TargetMonster)
            continue;
         if (sentient(target.mobj) && !(target.mobj->flags & MF_FRIEND) &&
            target.mobj->target != pl->mo)
         {
            continue;   // ignore monsters not hunting player
         }
         if (target.mobj == m_currentTargetMobj)
         {
            currentTargetInSight = &target;  // current target sighted
            currentTargetRating = B_GetMonsterThreatLevel(m_currentTargetMobj->info);
         }

         if(target.dist <= 4 * MELEERANGE && target.mobj->target == pl->mo)
            ++cinfo.nearbyCombatants;

         threat = B_GetMonsterThreatLevel(target.mobj->info);
         totalThreat += threat;

         // keep track of summoners and pick the worst one
         if(B_MobjIsSummoner(*target.mobj) && threat > summonerThreatRating)
         {
            summonerThreat = &target;
            summonerThreatRating = threat;
         }

         if(m_goalPolicy == GoalPolicy::HuntEnemies && B_countedEnemy(*target.mobj))
            threat *= 1.10;
         if (threat > highestThreatRating)
         {
            highestThreat = &target;
            highestThreatRating = threat;
         }
         if (target.dist < shortestDist)
         {
            closestThreat = &target;
            shortestDist = target.dist;
            closestThreatRating = B_GetMonsterThreatLevel(target.mobj->info);
         }

         // set combat info
         if (!target.mobj->player && B_MobjHasMissileAttack(*target.mobj))
         {
            cinfo.hasShooters = true;
            ++cinfo.rangedThreats;
            if(!cinfo.nearestRanged || target.dist < cinfo.nearestRanged->dist)
               cinfo.nearestRanged = &target;
         }
      }

      if(summonerThreat)   // always prioritize summoners
      {
         highestThreat = summonerThreat;
         highestThreatRating = summonerThreatRating;
      }

      if(shouldChat(URGENT_CHAT_INTERVAL_SEC, m_lastHelpCry) &&
         highestThreat->type == TargetMonster &&
         totalThreat >= B_calcPlayerHealth(pl))
      {
         m_lastHelpCry = gametic;
         qstring message;
         qstring name(highestThreat->mobj->info->name);
         VOC_AddSpaces(name);

         message << "Help! " << VOC_IndefiniteArticle(name.constPtr()) << " " <<
            name << " is killing me!";
         HU_Say(pl, message.constPtr());
      }

      // Keep shooting current monster but choose another one if it's more threatening
      if (currentTargetInSight && B_GetMonsterThreatLevel(m_currentTargetMobj->info) >= highestThreatRating)
      {
         highestThreat = currentTargetInSight;
         highestThreatRating = currentTargetRating;
      }

      // but prioritize close targets if not much weaker
      if (closestThreat->dist < highestThreat->dist / 2 &&
         (closestThreatRating > highestThreatRating / 4 || closestThreat->dist < 2 * MELEERANGE))
      {
         highestThreat = closestThreat;
      }
   }
   cinfo.totalThreat = totalThreat;
   return highestThreat;
}

static bool B_stockNormalBfgProfile(const weaponinfo_t *weapon, const BotWeaponInfo &info)
{
   itemeffect_t *cellAmmo = E_ItemEffectForName("AmmoCell");
   return weapon && weapon == E_WeaponForDEHNum(wp_bfg) && bfgtype == bfg_normal &&
          info.bfgCount == 1 && info.bfgSprayCount == 1 &&
          info.projectileDamage == 450 && info.explosionDamage == 0 &&
          !(info.flags & BWI_DANGEROUS) && (weapon->flags & WPF_DISABLEAPS) &&
          (weapon->flags & WPF_NOAUTOFIRE) && bfgcells > 0 &&
          weapon->ammopershot == bfgcells && weapon->ammo && weapon->ammo == cellAmmo;
}

static double B_normalBfgDamageRate(const player_t &player, const weaponinfo_t *weapon,
                                    const BotWeaponInfo &info, const Mobj &victim,
                                    fixed_t targetDist, bool first)
{
   if(first || !player.mo || !B_stockNormalBfgProfile(weapon, info) ||
      !P_WeaponHasAmmo(&player, weapon) ||
      E_GetItemOwnedAmount(&player, weapon->ammo) < bfgcells || info.refireRate <= 0 ||
      victim.health <= 0 || !(victim.flags & MF_SHOOTABLE) || victim.player ||
      (victim.flags & MF_FRIEND) || targetDist > 512 * FRACUNIT ||
      (!(victim.flags2 & MF2_BOSS) && victim.health < 1000))
      return -1.0;

   // Stock A_BFGSpray runs 40 direct-damage tracers over 90 degrees. Estimate
   // only the central target's angular width, cap it conservatively, and do not
   // treat the effect as a radius blast (boss radius immunity is irrelevant).
   constexpr double kRayStepRadians = 3.14159265358979323846 / 80.0;
   const fixed_t safeDist = targetDist > FRACUNIT ? targetDist : FRACUNIT;
   const double halfAngle = std::atan2(static_cast<double>(victim.radius),
                                       static_cast<double>(safeDist));
   int estimatedRays = static_cast<int>((2.0 * halfAngle) / kRayStepRadians);
   if(estimatedRays < 1)
      estimatedRays = 1;
   if(estimatedRays > 8)
      estimatedRays = 8;

   const int estimatedDamage = info.projectileDamage + estimatedRays * 67;
   // A 40-cell shot is reserved for a target expected to survive the shot; this
   // avoids spending the full cost on cleanup damage when health is already low.
   if(static_cast<double>(estimatedDamage) >= static_cast<double>(victim.health) * 0.75)
      return -1.0;

   const int availableCells = E_GetItemOwnedAmount(&player, weapon->ammo);
   const double reserveFactor = availableCells >= 3 * bfgcells ? 1.0 :
                                availableCells >= 2 * bfgcells ? 0.9 : 0.75;
   const double bossPreference = (victim.flags2 & MF2_BOSS) ? 1.15 : 1.0;
   return (estimatedDamage / static_cast<double>(info.refireRate)) *
          reserveFactor * bossPreference;
}

static double B_weaponDamageRate(const player_t &player, const ticcmd_t &command,
                                 const weaponinfo_t *weapon, const BotWeaponInfo &info,
                                 const Mobj &victim, fixed_t targetDist, bool first)
{
   if(!weapon || !player.mo || !P_WeaponHasAmmo(&player, weapon))
      return -1.0;

   const int rate = first ? info.oneShotRate : info.refireRate;
   if(rate <= 0)
      return -1.0;

   if(weapon->dehnum == wp_bfg && B_stockNormalBfgProfile(weapon, info))
      return B_normalBfgDamageRate(player, weapon, info, victim, targetDist, first);

   int damage = 0;
   if(weapon->dehnum == wp_missile)
   {
      if(first || targetDist > MISSILERANGE / 2)
         return -1.0;

      const int rocketType = E_ThingNumForDEHNum(MT_ROCKET);
      if(rocketType < 0 || rocketType >= NUMMOBJTYPES || !mobjinfo[rocketType])
         return -1.0;

      const angle_t angle = player.mo->angle + (static_cast<angle_t>(command.angleturn) << 16);
      const v2fixed_t delta = B_barrelDelta(*player.mo, victim);
      const v2fixed_t projected = delta - B_barrelDrift(player, command, angle);
      const fixed_t currentClearance = delta.chebabs() - mobjinfo[rocketType]->radius;
      const fixed_t projectedClearance = projected.chebabs() - mobjinfo[rocketType]->radius;
      const fixed_t required = kExplosionRadius * FRACUNIT + player.mo->radius + 16 * FRACUNIT;
      // Keep a small extra margin because later movement may change the command
      // drift, and do not let moving away make a very close rocket look usable.
      // B_rocketShotSafe remains authoritative at the actual launch.
      if(currentClearance <= required + 32 * FRACUNIT ||
         projectedClearance <= required + 32 * FRACUNIT)
         return -1.0;

      const bool forceRadius = mobjinfo[rocketType]->flags4 & MF4_FORCERADIUSDMG;
      const bool radiusImmune = (victim.flags2 & MF2_BOSS) || (victim.flags4 & MF4_NORADIUSDMG);
      damage = info.projectileDamage + (radiusImmune && !forceRadius ? 0 : info.explosionDamage);
   }
   else
   {
      if(info.flags & BWI_DANGEROUS)
         return -1.0;
      damage = info.calcHitscanDamage(targetDist, victim.radius, victim.height,
                                      !!player.powers[pw_strength], first);
   }

   double ratePerTic = damage / static_cast<double>(rate);
   static const double kEnemyPreference = 1.15;
   const bool cyberdemon = victim.type == E_ThingNumForDEHNum(MT_CYBORG);
   const bool lostSoul = victim.type == E_ThingNumForDEHNum(MT_SKULL);
   if(cyberdemon && weapon->dehnum == wp_plasma)
      ratePerTic *= kEnemyPreference;
   else if(lostSoul && targetDist <= 4 * MELEERANGE &&
           (weapon->dehnum == wp_shotgun || weapon->dehnum == wp_chaingun))
      ratePerTic *= kEnemyPreference;

   return ratePerTic;
}

static bool B_weaponStateInFireSequence(const weaponinfo_t *weapon, const state_t *weaponState)
{
   if(!weapon || !weaponState || !states)
      return false;

   const int wantedState = weaponState->index;
   const int attackStarts[] = { weapon->atkstate, weapon->holdstate };
   for(int start : attackStarts)
   {
      if(start <= 0 || start >= NUMSTATES)
         continue;

      int state = start;
      for(int step = 0; step < 64 && state > 0 && state < NUMSTATES; ++step)
      {
         if(state == weapon->readystate || state == weapon->upstate ||
            state == weapon->downstate || !states[state] ||
            states[state]->action == A_WeaponReady)
            break;
         if(state == wantedState)
            return true;
         const int next = states[state]->nextstate;
         if(next == state)
            break;
         state = next;
      }
   }
   return false;
}

void Bot::resetWeaponChoiceHold()
{
   m_weaponChoiceHoldWeapon = nullptr;
   m_weaponChoiceHoldRange = 0;
   m_weaponChoiceHoldUntil = 0;
   m_weaponChoiceHoldSawReady = false;
   m_weaponChoiceHoldSawAttack = false;
   m_weaponChoiceCloseCandidate = nullptr;
   m_weaponChoiceCloseSince = -1;
}

void Bot::noteWeaponDischarge()
{
   if(!active || demoplayback || m_rocketGuardTic != gametic || m_weaponAimTic != gametic ||
      !pl->mo || pl->health <= 0 || !pl->readyweapon ||
      !m_currentTargetMobj || m_currentTargetMobj->health <= 0)
      return;

   if(m_firedWeapon != pl->readyweapon)
   {
      // Confirm an aimed combat discharge before committing to this gun.
      // The sight line is independent of later spread and projectile travel.
      Mobj *aimTarget = nullptr;
      CAM_AimLineAttack(pl->mo, pl->mo->angle, MISSILERANGE, true, &aimTarget);
      if(!aimTarget || !B_barrelHostile(*aimTarget, E_ThingNumForDEHNum(MT_BARREL)))
         return;
      m_firedWeapon = pl->readyweapon;
   }
   m_lastCombatDischarge = gametic;
}

bool Bot::deferRocketPickupSwitch() const
{
   return active && !demoplayback && !demorecording &&
          m_rocketGuardTic == gametic && pl->health > 0 &&
          pl->readyweapon && pl->readyweapon->ammo && P_WeaponHasAmmo(pl, pl->readyweapon);
}

void Bot::pickBestWeapon(const Target &target, const CombatInfo &combat)
{
   if(target.type != TargetMonster || !target.mobj || B_hasWeaponChangeRequest(*pl, *cmd))
      return;

   const Mobj &t = *target.mobj;
   double maxDmgRate = -1.0;
   if(pl->readyweapon)
   {
      const BotWeaponInfo &currentInfo = g_botweapons[pl->pclass][pl->readyweapon];
      maxDmgRate = B_weaponDamageRate(*pl, *cmd, pl->readyweapon, currentInfo,
                                      *target.mobj, target.dist, false);
   }
   const bool rocketImpactUnsafe = leveltime < m_rocketUnsafeUntil;
   if(rocketImpactUnsafe && pl->readyweapon && pl->readyweapon->dehnum == wp_missile)
      maxDmgRate = -1.0;
   const double currentRate = maxDmgRate;
   const bool currentRocketUnsuitable = pl->readyweapon &&
      pl->readyweapon->dehnum == wp_missile && maxDmgRate < 0.0;
   const bool currentAmmoUnavailable = pl->readyweapon && !P_WeaponHasAmmo(pl, pl->readyweapon);
   if(m_firedWeapon != pl->readyweapon || currentRate <= 0.0 ||
      gametic - m_lastCombatDischarge > kWeaponEngagementTics)
      m_firedWeapon = nullptr;
   const bool engaged = m_firedWeapon != nullptr;
   const double currentKillTics = currentRate > 0.0 ? t.health / currentRate : 0.0;
   const bool underPressure = combat.nearbyCombatants >= 3 ||
                              (combat.nearbyCombatants >= 2 && m_recentDamage >= kHeavyDamage);
   const bool heavyFight = (t.flags2 & MF2_BOSS) || t.health >= 300 || underPressure;
   const bool strugglingAtRange = target.dist >= 8 * MELEERANGE &&
                                   currentKillTics >= 4 * TICRATE;
   const bool needsMoreFirepower = strugglingAtRange || (heavyFight && currentKillTics >= 2 * TICRATE);
   if(engaged && !needsMoreFirepower)
      return;
   bool weaponChoiceHoldActive = false;
   bool muchCloserThreat = false;
   if(m_weaponChoiceHoldWeapon)
   {
      if(pl->readyweapon != m_weaponChoiceHoldWeapon || currentAmmoUnavailable || maxDmgRate < 0.0)
         resetWeaponChoiceHold();
      else
      {
         const BotWeaponInfo &holdInfo = g_botweapons[pl->pclass][pl->readyweapon];
         const int holdTics = holdInfo.refireRate > TICRATE / 2 ?
                              holdInfo.refireRate : TICRATE / 2;
         const state_t *currentWeaponState = pl->psprites[0].state;
         const bool currentWeaponReady = currentWeaponState &&
            (currentWeaponState->action == A_WeaponReady ||
             currentWeaponState->index == pl->readyweapon->readystate);
         const bool weaponReady = currentWeaponReady;
         if(m_weaponChoiceHoldUntil < 0)
            m_weaponChoiceHoldUntil = leveltime + TICRATE;

         bool attackStarted = false;
         if(!m_weaponChoiceHoldSawAttack && !weaponReady)
         {
            if(!m_weaponChoiceHoldSawReady)
               attackStarted = currentWeaponState &&
                  (currentWeaponState->index == pl->readyweapon->atkstate ||
                   currentWeaponState->index == pl->readyweapon->holdstate);
            else
               attackStarted = B_weaponStateInFireSequence(pl->readyweapon, currentWeaponState);
         }
         if(!m_weaponChoiceHoldSawReady && weaponReady)
         {
            m_weaponChoiceHoldSawReady = true;
            m_weaponChoiceHoldUntil = leveltime + holdTics + 1;
         }
         else if(!m_weaponChoiceHoldSawReady && attackStarted)
         {
            // The weapon may reach A_WeaponReady and fire in the same engine
            // tic, before this thinker observes the ready state.
            m_weaponChoiceHoldSawReady = true;
            m_weaponChoiceHoldSawAttack = true;
            m_weaponChoiceHoldUntil = leveltime + holdTics + 1;
         }
         else if(m_weaponChoiceHoldSawReady && !m_weaponChoiceHoldSawAttack && !weaponReady &&
                 attackStarted)
         {
            // A late first shot still gets one complete attack cycle. This is
            // latched once because held fire can loop through A_ReFire without
            // returning to A_WeaponReady between attacks.
            m_weaponChoiceHoldSawAttack = true;
            m_weaponChoiceHoldUntil = leveltime + holdTics + 1;
         }

         muchCloserThreat = m_weaponChoiceHoldRange > 0 &&
                            target.dist <= m_weaponChoiceHoldRange / 2;
         if(leveltime < m_weaponChoiceHoldUntil)
            weaponChoiceHoldActive = true;
         else
            resetWeaponChoiceHold();
      }
   }
   const weaponinfo_t *maxWI = nullptr;
   const char *maxReason = "score";
   const auto requiredRate = [&]()
   {
      return engaged ? emax(1.75 * currentRate, maxDmgRate) :
                       g_weaponHystNum * maxDmgRate / g_weaponHystDen;
   };

   // Keep the existing damage-rate and tap-snipe layers; only their inputs
   // gain full-shot ammo checks, rocket safety/range gates, and small preferences.
   for(auto it = g_botweapons[pl->pclass].begin(); it != g_botweapons[pl->pclass].end(); ++it)
   {
      const weaponinfo_t *weapon = it->first;
      const BotWeaponInfo &info = it->second;
      if(!weapon || weapon == pl->readyweapon || weapon->dehnum == wp_fist ||
         weapon->dehnum == wp_chainsaw || B_resolveWeaponChange(pl, weapon) != weapon ||
         !B_weaponCanBeSelected(pl, weapon) ||
         ((info.flags & BWI_ULTIMATE) && weapon->dehnum != wp_bfg) ||
         (weapon->dehnum == wp_bfg && !B_stockNormalBfgProfile(weapon, info)) ||
         (weapon->dehnum == wp_missile &&
          (rocketImpactUnsafe || (currentRate > 0.0 && !needsMoreFirepower))) ||
         ((info.flags & BWI_DANGEROUS) && weapon->dehnum != wp_missile))
         continue;

      const double newDmgRate = B_weaponDamageRate(*pl, *cmd, weapon, info,
                                                   *target.mobj, target.dist, false);
      if(newDmgRate > 0.0 && newDmgRate > requiredRate())
      {
         maxDmgRate = newDmgRate;
         maxWI = weapon;
         maxReason = weapon->dehnum == wp_missile ? "rocket-score" : "score";
      }
      if(info.flags & BWI_TAP_SNIPE)
      {
         const double tapRate = B_weaponDamageRate(*pl, *cmd, weapon, info,
                                                   *target.mobj, target.dist, true);
         if(tapRate > 0.0 && tapRate > requiredRate())
         {
            maxDmgRate = tapRate;
            maxWI = weapon;
            maxReason = "tap-snipe";
         }
      }
   }

   if(weaponChoiceHoldActive)
   {
      if(!maxWI || !muchCloserThreat)
      {
         m_weaponChoiceCloseCandidate = nullptr;
         m_weaponChoiceCloseSince = -1;
         return;
      }

      // A brief visible target swap is not enough to break the ready hold.
      // Let a different gun win for consecutive tics against a target at least
      // twice as close as the target that started this choice.
      if(m_weaponChoiceCloseCandidate != maxWI ||
         leveltime != m_weaponChoiceCloseSince + 1)
      {
         m_weaponChoiceCloseCandidate = maxWI;
         m_weaponChoiceCloseSince = leveltime;
         return;
      }

      resetWeaponChoiceHold();
   }

   if(!maxWI || !B_requestWeaponChange(pl, cmd, maxWI))
      return;

   if(currentRocketUnsuitable && !currentAmmoUnavailable && !rocketImpactUnsafe)
      m_rocketUnsafeUntil = leveltime + kRocketReequipDelay;
   m_firedWeapon = nullptr;
   m_weaponChoiceHoldWeapon = maxWI;
   m_weaponChoiceHoldRange = target.dist;
   m_weaponChoiceHoldUntil = -1;
   m_weaponChoiceHoldSawReady = false;
   m_weaponChoiceHoldSawAttack = false;
   m_weaponChoiceCloseCandidate = nullptr;
   m_weaponChoiceCloseSince = -1;

   const bool cyberdemon = t.type == E_ThingNumForDEHNum(MT_CYBORG);
   const bool lostSoul = t.type == E_ThingNumForDEHNum(MT_SKULL);
   if(maxWI->dehnum == wp_bfg)
      maxReason = (t.flags2 & MF2_BOSS) ? "bfg-normal-boss-spray" : "bfg-normal-hard-target-spray";
   else if(maxWI->dehnum == wp_missile)
   {
      const int rocketType = E_ThingNumForDEHNum(MT_ROCKET);
      const bool forceRadius = rocketType >= 0 && rocketType < NUMMOBJTYPES && mobjinfo[rocketType] &&
                               (mobjinfo[rocketType]->flags4 & MF4_FORCERADIUSDMG);
      maxReason = ((t.flags2 & MF2_BOSS) || (t.flags4 & MF4_NORADIUSDMG)) && !forceRadius ?
                  "rocket-direct-only" : "rocket-splash-score";
   }
   else if(cyberdemon && maxWI->dehnum == wp_plasma)
      maxReason = "cyberdemon-plasma-preference";
   else if(lostSoul && target.dist <= 4 * MELEERANGE &&
           (maxWI->dehnum == wp_shotgun || maxWI->dehnum == wp_chaingun))
      maxReason = "close-lost-soul-preference";
   else if(currentAmmoUnavailable)
      maxReason = "current-ammo-unavailable";
   else if(currentRocketUnsuitable)
      maxReason = "rocket-unsafe-fallback";
   else if(engaged)
      maxReason = strugglingAtRange ? "engaged-range-upgrade" : "engaged-threat-upgrade";

   static const Mobj *lastLoggedTarget = nullptr;
   static int lastLoggedWeapon = -1;
   static int lastWeaponChoiceLogTic = -TICRATE;
   if(leveltime < lastWeaponChoiceLogTic ||
      ((lastLoggedTarget != &t || lastLoggedWeapon != maxWI->dehnum) &&
       leveltime - lastWeaponChoiceLogTic >= TICRATE))
   {
      fprintf(stderr, "DoomScape: weapon-choice map=%s tic=%d target=%s weapon=%d distance=%d rate=%.2f reason=%s\n",
              gamemapname ? gamemapname : "?", leveltime,
              t.info && t.info->name ? t.info->name : "?", maxWI->dehnum,
              target.dist >> FRACBITS, maxDmgRate, maxReason);
      lastLoggedTarget = &t;
      lastLoggedWeapon = maxWI->dehnum;
      lastWeaponChoiceLogTic = leveltime;
   }
}

void Bot::doCombatAI(const Collection<Target>& targets, CombatInfo &cinfo)
{
   m_meleeApproachTic = -1;
   v2fixed_t mpos, npos;
   mpos = v2fixed_t(*pl->mo);
   npos = targets[0].coord;

    // Find the most threatening monster enemy, if the first target is not a line

    const Target *highestThreat = pickBestTarget(targets, cinfo);

    if (!cinfo.hasShooters && !cinfo.hasProjectileThreat &&
        targets[0].dist > 5 * MELEERANGE && highestThreat->type != TargetLine)
       return; // if no shooters or incoming projectile, don't attack distant targets

    // A missile is movement pressure, never an aim target. Keep the current
    // navigation angle and let applyCombatMovement select a safe lane.
    if(highestThreat->type == TargetMissile)
    {
       if(cinfo.hasProjectileThreat)
       {
          m_movementState = MovementState::Combat;
          P_SetTarget<const Mobj>(&m_currentTargetMobj, nullptr);
       }
       return;
    }

    m_movementState = MovementState::Combat;

    // Save the threat
    const Mobj *aimMonster = highestThreat->type == TargetMonster ? highestThreat->mobj : nullptr;
    if(aimMonster != m_currentTargetMobj)
       P_SetTarget(&m_currentTargetMobj, aimMonster);
    if(aimMonster)
       m_weaponAimTic = gametic;

    angle_t highestTangle = (highestThreat->coord - mpos).angle();

    int16_t angleturn = (int16_t)(highestTangle >> 16) - (int16_t)(pl->mo->angle >> 16);
    angleturn >>= 2;
    //if (!angleturn)
    {
//            angleturn += random.range(-128, 128);

    }

    if (angleturn > 2500)
        angleturn = 2500;
    if (angleturn < -2500)
        angleturn = -2500;

    if (!m_intoSwitch)
        cmd->angleturn = angleturn * random.range(1, 2);
   // Use the existing turn limit. Leave interactions and navigation alone.
   const bool tracking = aimMonster && useHiPolicy(*this) && !m_intoSwitch &&
                         !m_routeActionIntent && !(cmd->buttons & BT_USE) &&
                         targets[0].type != TargetLine && !pl->mo->reactiontime;
   if(tracking && lanePolicy().turn)
   {
      const int delta = static_cast<int16_t>((highestTangle - pl->mo->angle) >> 16);
      cmd->angleturn = eclamp(delta * lanePolicy().turn / 100, -5000, 5000);
   }

   if(highestThreat->type == TargetMonster)
      pickBestWeapon(*highestThreat, cinfo);

   Mobj *linetarget = 0;
   // The game applies the turn before processing the button state.
   const angle_t checkAngle = tracking && lanePolicy().checkTurn ?
      pl->mo->angle + (static_cast<angle_t>(cmd->angleturn) << 16) : pl->mo->angle;
   CAM_AimLineAttack(pl->mo, checkAngle, MISSILERANGE / 2, true, &linetarget);

    if (linetarget && !linetarget->player && !(linetarget->flags & MF_FRIEND) && pl->readyweapon)
    {
       const BotWeaponInfo &bwi = g_botweapons[pl->pclass][pl->readyweapon];
       const Mobj &t = *linetarget;
       fixed_t dist = (v2fixed_t(t) - mpos).sqrtabs();

       const double currentDmgRate =
       bwi.calcHitscanDamage(dist, t.radius, t.height,
                             !!pl->powers[pw_strength], false) /
       (double)bwi.refireRate;

       cmd->buttons |= BT_ATTACK;
       if(bwi.flags & BWI_TAP_SNIPE)
       {
          if(bwi.calcHitscanDamage(dist, t.radius, t.height,
                                   !!pl->powers[pw_strength], true) /
             (double)bwi.oneShotRate > currentDmgRate)
          {
             // start aiming
             if(pl->psprites[0].state->action != A_WeaponReady)
             {
//                B_Log("aim");
                cmd->buttons &= ~BT_ATTACK;  // don't attack unless weaponready
             }
          }
       }
    }

    if(targets[0].type == TargetLine && pl->readyweapon)
    {
        angle_t vang[2];
        vang[0] = (v2fixed_t(*targets[0].gline->v1) - mpos).angle();
        vang[1] = (v2fixed_t(*targets[0].gline->v2) - mpos).angle();
        
        if(vang[1] - vang[0] > pl->mo->angle - vang[0] ||
           vang[0] - vang[1] > pl->mo->angle - vang[1])
        {
            const bool switchOrUse = B_hasWeaponChangeRequest(*pl, *cmd) || (cmd->buttons & BT_USE);
            const bool modernAltFire = demo_version >= 401 && (cmd->buttons & BTN_ATTACK_ALT);
            if(!switchOrUse && !modernAltFire)
            {
               const BotWeaponInfo &lineWeapon = g_botweapons[pl->pclass][pl->readyweapon];
               if(P_WeaponHasAmmo(pl, pl->readyweapon) && (lineWeapon.flags & BWI_HITSCAN) &&
                  !(lineWeapon.flags & (BWI_MISSILE | BWI_DANGEROUS)))
                  cmd->buttons |= BT_ATTACK;
               else
               {
                  cmd->buttons &= ~BT_ATTACK;
                    pickRandomWeapon(targets[0]);
               }
            }
        }
    }
//    else if (random.range(1, 300) == 1)
//    {
//        pickRandomWeapon(targets[0]);
//    }

    if(targets[0].type != TargetLine && pl->readyweapon)
    {

       int explosion = B_MobjDeathExplosion(*targets[0].mobj);

        if (B_readyMeleeWeapon(*pl))
        {
            if (highestThreat != &targets[0] || explosion > pl->health / 4)
            {
                pickRandomWeapon(targets[0]);
            }

           const bool heavyRangedPressure = cinfo.rangedThreats >= kHeavyRangedThreats ||
               (cinfo.rangedThreats && m_recentDamage >= kHeavyDamage);
           if(highestThreat->type == TargetMonster && highestThreat->mobj &&
              !highestThreat->mobj->player && !(highestThreat->mobj->flags & MF_FRIEND) &&
              !B_hasWeaponChangeRequest(*pl, *cmd) && !cinfo.hasProjectileThreat &&
              !heavyRangedPressure && !m_routeActionIntent && !m_intoSwitch &&
              !(cmd->buttons & (BT_USE | BT_SPECIAL)) && targets[0].type != TargetLine)
           {
              const v2fixed_t toTarget = highestThreat->coord - mpos;
              const fixed_t targetDistance = toTarget.sqrtabs();
              const int meleeExplosion = B_MobjDeathExplosion(*highestThreat->mobj);
              if(targetDistance > MELEERANGE && targetDistance <= 2 * MELEERANGE &&
                 meleeExplosion <= pl->health / 4)
              {
                 const fixed_t approachDistance = emin(32 * FRACUNIT,
                                                       targetDistance - MELEERANGE);
                 const v2fixed_t approachGoal = mpos +
                    toTarget.fixedmul(FixedDiv(approachDistance, targetDistance));
                 if(canRetreatTo(approachGoal, true) && !stepLedges(true, {}))
                 {
                    const fixed_t approachSpeed = emin(kCombatSpeed, approachDistance);
                    const auto priorForward = cmd->forwardmove;
                    const auto priorSide = cmd->sidemove;
                    moveUnderPressure(toTarget.fixedmul(FixedDiv(approachSpeed, targetDistance)),
                                      pl->mo->angle, true);
                    if(cmd->forwardmove != priorForward || cmd->sidemove != priorSide)
                       m_meleeApproachTic = leveltime;
                 }
              }
           }
        }
        else if(explosion)
        {
           // Preserve the close-range firing guard while movement chooses its own lane.
           const fixed_t backoffRange = (explosion + 128) * FRACUNIT +
                                       M_DoubleToFixed(cinfo.totalThreat * 3);
           const int blastDistance = emax(0, ((npos - mpos).chebabs() - pl->mo->radius) >> FRACBITS);
           if(targets[0].dist < backoffRange + targets[0].mobj->radius &&
              explosion - blastDistance > pl->health / 2)
              cmd->buttons &= ~BT_ATTACK;
        }
    }
}

const char *Bot::movementState() const
{
   switch(m_movementState)
   {
      case MovementState::Combat:       return "engage";
      case MovementState::HoldRange:    return "hold_range";
      case MovementState::Retreat:      return "retreat";
      case MovementState::BarrelEscape: return "barrel_escape";
      case MovementState::FloorEscape:  return "floor_escape";
      default:                         return "navigate";
   }
}

bool Bot::allowRocketFire()
{
   // This launch hook also runs for demos and human-owned players. Only a
   // completed bot think for this tic may veto its queued projectile actions.
   if(!active || demoplayback || m_rocketGuardTic != gametic || !pl || !cmd || !pl->mo ||
      (pl == &players[consoleplayer] && gametic < m_userInputTimeout) || !pl->readyweapon)
      return true;

   const bool rocket = pl->readyweapon->dehnum == wp_missile;
   const bool bfg = pl->readyweapon->dehnum == wp_bfg;
   if(!rocket && !bfg)
      return true;

   const bool switchRequested = pl->pendingweapon || cmd->weaponID ||
                                (demo_version < 401 && (cmd->buttons & BT_CHANGE));
   if(rocket)
   {
      if(switchRequested || (cmd->buttons & BT_USE))
         return false;
      bool unsafeImpact = false;
      const bool allowed = B_rocketShotSafe(*pl, *cmd, pl->mo->angle, unsafeImpact);
      if(unsafeImpact)
         m_rocketUnsafeUntil = leveltime + kRocketReequipDelay;
      return allowed;
   }

   const BotWeaponInfo &info = g_botweapons[pl->pclass][pl->readyweapon];
   // Leave unsupported DeHackEd/mod BFG variants on their native path.
   if(!B_stockNormalBfgProfile(pl->readyweapon, info))
      return true;
   if(switchRequested || (cmd->buttons & BT_USE))
      return false;

   Mobj *aimTarget = nullptr;
   CAM_AimLineAttack(pl->mo, pl->mo->angle, 16 * 64 * FRACUNIT, true, &aimTarget);
   if(!aimTarget)
      return false;
   const fixed_t distance = (v2fixed_t(*aimTarget) - v2fixed_t(*pl->mo)).sqrtabs();
   const double rate = B_normalBfgDamageRate(*pl, pl->readyweapon, info,
                                             *aimTarget, distance, false);
   if(rate < 0.0)
      return false;

   static const Mobj *lastLoggedBfgTarget = nullptr;
   static int lastBfgLogTic = -TICRATE;
   if(leveltime < lastBfgLogTic ||
      (lastLoggedBfgTarget != aimTarget && leveltime - lastBfgLogTic >= TICRATE))
   {
      fprintf(stderr, "DoomScape: weapon-choice map=%s tic=%d target=%s weapon=%d distance=%d rate=%.2f reason=%s\n",
              gamemapname ? gamemapname : "?", leveltime,
              aimTarget->info && aimTarget->info->name ? aimTarget->info->name : "?",
              pl->readyweapon->dehnum, distance >> FRACBITS, rate,
              (aimTarget->flags2 & MF2_BOSS) ? "bfg-normal-boss-spray" : "bfg-normal-hard-target-spray");
      lastLoggedBfgTarget = aimTarget;
      lastBfgLogTic = leveltime;
   }
   return true;
}

void Bot::updateCombatDamage()
{
   const int loss = emax(0, m_combatHealth - pl->health) + emax(0, m_combatArmor - pl->armorpoints);
   m_combatHealth = pl->health;
   m_combatArmor = pl->armorpoints;
   if(leveltime >= m_damageWindowEnd)
   {
      m_recentDamage = 0;
      if(loss)
         m_damageWindowEnd = leveltime + kDamageWindow;
   }
   m_recentDamage = emin(kHeavyDamage, m_recentDamage + loss);
}

void Bot::rememberRetreatPoint()
{
   const RetreatPoint &last = m_retreatTrail[(m_nextRetreatPoint + earrlen(m_retreatTrail) - 1) %
                                             earrlen(m_retreatTrail)];
   if(last.tic >= 0 && leveltime - last.tic < TICRATE && last.group == pl->mo->groupid &&
      positionDistance(last.position, m_lastPosition) < kTrailSpacing)
      return;

   m_retreatTrail[m_nextRetreatPoint] = { m_lastPosition, pl->mo->groupid, leveltime };
   m_nextRetreatPoint = (m_nextRetreatPoint + 1) % earrlen(m_retreatTrail);
}

static bool B_safeRetreatFloor(const BotMap::Line *line, const MetaSector *sector)
{
   const sector_t *floor = sector->getFloorSector();
   const sector_t *ceiling = sector->getCeilingSector();
   if(!floor || floor->damage || (floor->damageflags & SDMG_EXITLEVEL) || floor->srf.floor.data ||
      !ceiling || ceiling->srf.ceiling.data)
      return false;
   return !line || !line->specline ||
          (!line->specline->special && !line->specline->portal && !(line->specline->flags & ML_BLOCKING));
}

bool Bot::canRetreatTo(v2fixed_t destination, bool allowWallTangent) const
{
   const fixed_t height = pl->mo->height;
   const MetaSector *end = botMap->pointInSubsector(destination).msector;
   if(!B_safeRetreatFloor(nullptr, end) || end->getFloorHeight() == D_MAXINT ||
      end->getCeilingHeight() == D_MININT || end->getCeilingHeight() - end->getFloorHeight() < height)
      return false;

   // Bot-map boundaries already account for player radius. Require current,
   // two-way clearance so a retreat cannot commit to a drop or a closed door.
   return botMap->pathTraverse(divline_t::points(m_lastPosition, destination),
      [height, allowWallTangent, start = m_lastPosition, destination]
      (const BotMap::Line &line, const divline_t &trace, fixed_t)
      {
         const divline_t boundary = divline_t::points(*line.v[0], *line.v[1]);
         // The blockmap may nudge the start of the trace by one unit. Check
         // the original segment before rejecting exact travel along a wall.
         if(allowWallTangent &&
            ((!boundary.dx && start.x == boundary.x && destination.x == boundary.x) ||
             (!boundary.dy && start.y == boundary.y && destination.y == boundary.y)))
            return true;
         const int side = P_PointOnDivlineSidePrecise(trace.x, trace.y, boundary);
         const MetaSector *from = line.msec[side], *to = line.msec[side ^ 1];
         return B_safeRetreatFloor(&line, to) && botMap->canPassNow(from, to, height) &&
                botMap->canPassNow(to, from, height);
      });
}

bool Bot::findRetreatGoal(const Mobj &threat, const PODCollection<const Mobj *> &blockers)
{
   const Mobj &player = *pl->mo;
   camsightparams_t sight = {};
   sight.setLookerMobj(&threat);
   sight.setTargetMobj(&player);
   const v2fixed_t threatPos(threat);
   int64_t bestDistance = positionDistance(threatPos, m_lastPosition) + kTrailSpacing;
   bool found = false;
   for(unsigned age = 1; age <= earrlen(m_retreatTrail); ++age)
   {
      const RetreatPoint &point = m_retreatTrail[(m_nextRetreatPoint + earrlen(m_retreatTrail) - age) %
                                                earrlen(m_retreatTrail)];
      if(point.tic < 0 || leveltime - point.tic > 3 * TICRATE || point.group != player.groupid)
         continue;
      const int64_t travel = positionDistance(point.position, m_lastPosition);
      if(travel < kTrailSpacing || travel > kRetreatRange || !canUseCombatLane(point.position, blockers))
         continue;

      sight.tx = point.position.x;
      sight.ty = point.position.y;
      sight.tz = botMap->pointInSubsector(point.position).msector->getFloorHeight();
      if(!CAM_CheckSight(sight))
      {
         m_retreatGoal = point.position;
         return true;
      }
      const int64_t distance = positionDistance(threatPos, point.position);
      if(threat.groupid == player.groupid && distance > bestDistance)
      {
         bestDistance = distance;
         m_retreatGoal = point.position;
         found = true;
      }
   }
   return found;
}

void Bot::moveUnderPressure(v2fixed_t desiredVelocity, angle_t commandAngle, bool run)
{
   Mobj &player = *pl->mo;
   const int moveFactor = demo_version >= 203 ? P_GetMoveFactor(&player, nullptr) : ORIG_FRICTION_FACTOR;
   if(moveFactor <= 0)
      return;

   const v2fixed_t change = desiredVelocity - v2fixed_t(player.momx, player.momy);
   const fixed_t cosine = B_AngleCosine(commandAngle), sine = B_AngleSine(commandAngle);
   const int forward = (FixedMul(change.x, cosine) + FixedMul(change.y, sine)) / moveFactor;
   const int side = (FixedMul(change.x, sine) - FixedMul(change.y, cosine)) / moveFactor;
   cmd->forwardmove = eclamp(forward, -pl->pclass->forwardmove[run], pl->pclass->forwardmove[run]);
   cmd->sidemove = eclamp(side, -pl->pclass->sidemove[run], pl->pclass->sidemove[run]);
}

// Test the swept player center against a solid actor's square collision footprint.
static double B_solidIntercept(v2fixed_t start, v2fixed_t movement, const Mobj &actor, fixed_t radius)
{
   const v2fixed_t relative = start - v2fixed_t(actor);
   const fixed_t clearance = radius + actor.radius;
   if(relative.chebabs() < clearance &&
      (relative + movement).chebabs() >= clearance &&
      (relative + movement.fixedmul(FRACUNIT / 16)).chebabs() > relative.chebabs())
      return 1; // Allow a move out of an existing overlap.

   double enter = 0, leave = 1;
   const auto clip = [&](fixed_t origin, fixed_t delta)
   {
      if(!delta)
         return D_abs(origin) < clearance;
      const double first = (-static_cast<double>(clearance) - origin) / delta;
      const double second = (static_cast<double>(clearance) - origin) / delta;
      enter = std::max(enter, std::min(first, second));
      leave = std::min(leave, std::max(first, second));
      return enter < leave;
   };
   return clip(relative.x, movement.x) && clip(relative.y, movement.y) ? enter : 1;
}

static double B_firstSolidBarrel(v2fixed_t start, v2fixed_t movement, fixed_t radius,
                                const PODCollection<const Mobj *> &barrels,
                                const Mobj **obstruction = nullptr)
{
   double first = 1;
   for(const Mobj *barrel : barrels)
   {
      const double hit = B_solidIntercept(start, movement, *barrel, radius);
      if(hit >= first)
         continue;
      first = hit;
      if(obstruction)
         *obstruction = barrel;
   }
   return first;
}

const Mobj *Bot::avoidSolidBarrels(const PODCollection<const Mobj *> &barrels, angle_t commandAngle,
                                  bool duringCombat)
{
   Mobj &player = *pl->mo;
   const bool hasMove = cmd->forwardmove || cmd->sidemove;
   if(barrels.isEmpty() || !(player.flags & MF_SOLID) || (player.flags & MF_NOCLIP) ||
      player.reactiontime || player.z > player.zref.floor || (duringCombat && !hasMove))
   {
      m_barrelDetourUntil = 0;
      return nullptr;
   }

   if(leveltime < m_barrelDetourUntil && player.groupid == m_barrelDetourGroup)
   {
      const v2fixed_t toward = m_barrelDetour - m_lastPosition;
      if(toward.chebabs() > 4 * FRACUNIT &&
         B_firstSolidBarrel(m_lastPosition, toward, player.radius, barrels) == 1 &&
         canRetreatTo(m_barrelDetour, !duringCombat))
      {
         if(duringCombat)
            moveUnderPressure(v2fixed_t::polar(emin(8 * FRACUNIT, toward.chebabs()), toward.angle()), commandAngle);
         else
         {
            const fixed_t distance = toward.sqrtabs();
            moveUnderPressure(toward.fixedmul(FixedDiv(emin(8 * FRACUNIT, distance), distance)), commandAngle, true);
         }
         return nullptr;
      }
   }
   m_barrelDetourUntil = 0;
   if(!hasMove)
      return nullptr;

   const int limit = pl->pclass->forwardmove[1];
   const int moveFactor = demo_version >= 203 ? P_GetMoveFactor(&player, nullptr) : ORIG_FRICTION_FACTOR;
   const v2fixed_t thrust = v2fixed_t::polar(eclamp<int>(cmd->forwardmove, -limit, limit) * moveFactor,
                                            commandAngle) +
                            v2fixed_t::polar(eclamp<int>(cmd->sidemove, -limit, limit) * moveFactor,
                                            commandAngle - ANG90);
   const v2fixed_t velocity = v2fixed_t(player.momx, player.momy) + thrust;
   if(!velocity)
      return nullptr;

   const angle_t heading = velocity.angle();
   const v2fixed_t probe = v2fixed_t::polar(emin(32 * FRACUNIT, 8 * FRACUNIT + velocity.chebabs()),
                                          heading);
   const Mobj *obstruction = nullptr;
   const double hit = B_firstSolidBarrel(m_lastPosition, probe, player.radius, barrels, &obstruction);
   if(!obstruction || ((duringCombat || hit > 0) &&
      !canRetreatTo(m_lastPosition + probe.fixedmul(M_DoubleToFixed(hit)), !duringCombat)))
      return nullptr;

   // A sidestep needs enough room to continue past the barrel on the far side.
   // Merely finding an empty spot behind the player leads to repeated reversals.
   const v2fixed_t forward = v2fixed_t::polar(FRACUNIT, heading);
   const auto commit = [&](v2fixed_t bypass, angle_t direction)
   {
      const v2fixed_t goal = m_lastPosition + bypass;
      if(B_firstSolidBarrel(m_lastPosition, bypass, player.radius, barrels) < 1 ||
         !canRetreatTo(goal, !duringCombat))
         return false;
      if(!duringCombat)
      {
         const v2fixed_t toBarrel = v2fixed_t(*obstruction) - goal;
         const fixed_t along = FixedMul(toBarrel.x, forward.x) + FixedMul(toBarrel.y, forward.y);
         const v2fixed_t rejoin = forward.fixedmul(along + 2 * (player.radius + obstruction->radius));
         if(B_firstSolidBarrel(goal, rejoin, player.radius, barrels) < 1)
            return false;
      }
      m_barrelDetour = goal;
      m_barrelDetourGroup = player.groupid;
      m_barrelDetourUntil = leveltime + TICRATE;
      if(duringCombat)
         moveUnderPressure(v2fixed_t::polar(8 * FRACUNIT, direction), commandAngle);
      else
         moveUnderPressure(bypass.fixedmul(FixedDiv(8 * FRACUNIT, bypass.sqrtabs())), commandAngle, true);
      return true;
   };
   const int turns[] = { ANG45, -ANG45, ANG90, -ANG90, ANG90 + ANG45, -ANG90 - ANG45 };
   for(int range : { 48, 32, 16 })
   {
      if(range == 16 && !duringCombat)
         break;
      for(int turn : turns)
         if(commit(v2fixed_t::polar(range * FRACUNIT, heading + turn), heading + turn))
            return nullptr;
      if(duringCombat)
         continue;
      const fixed_t length = range * FRACUNIT;
      const v2fixed_t tangents[] = { { length, 0 }, { -length, 0 }, { 0, length }, { 0, -length } };
      for(const auto tangent : tangents)
         if(commit(tangent, 0))
            return nullptr;
   }

   moveUnderPressure({}, commandAngle);
   return obstruction;
}

bool Bot::escapeBarrel(const Mobj &barrel, const PODCollection<const Mobj *> &barrels,
                       angle_t commandAngle)
{
   const v2fixed_t fromBlast = B_barrelDelta(*pl->mo, barrel).fixedmul(-FRACUNIT);
   const angle_t away = fromBlast.angle();
   const angle_t escapeAngles[] = { away, away + ANG45, away - ANG45, away + ANG90,
                                   away - ANG90, away + ANG90 + ANG45, away - ANG90 - ANG45,
                                   0, ANG90, ANG180, ANG270 };
   v2fixed_t bestMove = {};
   int bestClearanceGain = 0;
   fixed_t bestRadialDistance = fromBlast.sqrtabs();
   for(angle_t angle : escapeAngles)
   {
      for(int range : { 32, 16, 8 })
      {
         const fixed_t length = range * FRACUNIT;
         v2fixed_t movement = v2fixed_t::polar(length, angle);
         // Exact cardinal directions can run along a wall without nudging into it.
         if(!(angle & (ANG90 - 1)))
         {
            const v2fixed_t cardinal[] = { { length, 0 }, { 0, length }, { -length, 0 }, { 0, -length } };
            movement = cardinal[angle / ANG90];
         }
         const v2fixed_t end = fromBlast + movement;
         // Prefer meaningful splash clearance. Use radial progress to keep
         // moving along a wall when turning back would gain only a few units.
         const int clearanceGain = (end.chebabs() - fromBlast.chebabs()) >> (FRACBITS + 2);
         if(clearanceGain < bestClearanceGain ||
            (clearanceGain == bestClearanceGain && end.sqrtabs() <= bestRadialDistance) ||
            (fromBlast + movement.fixedmul(FRACUNIT / 8)).chebabs() < fromBlast.chebabs() ||
            B_firstSolidBarrel(m_lastPosition, movement, pl->mo->radius, barrels) < 1 ||
            !canRetreatTo(m_lastPosition + movement, true))
            continue;
         bestClearanceGain = clearanceGain;
         bestRadialDistance = end.sqrtabs();
         bestMove = movement;
         break;
      }
   }
   const fixed_t speed = bestMove.sqrtabs();
   moveUnderPressure(speed > 16 * FRACUNIT ? bestMove.fixedmul(FixedDiv(16 * FRACUNIT, speed)) : bestMove,
                     commandAngle, true);
   return speed > 0;
}

bool Bot::skipFailedRouteBarrel(const Mobj &barrel) const
{
   return &barrel == m_failedRouteBarrel && m_path.last == m_failedBarrelDestination &&
          (m_lastPosition - m_failedBarrelFrom).chebabs() < 64 * FRACUNIT &&
          (v2fixed_t(barrel) - m_failedBarrelPosition).chebabs() < 16 * FRACUNIT;
}

const Mobj *Bot::findRouteBarrel(const PODCollection<const Mobj *> &barrels) const
{
   if(!m_barrelRouteValid || barrels.isEmpty())
      return nullptr;

   const Mobj &player = *pl->mo;
   const v2fixed_t toward = m_barrelRouteWaypoint - m_lastPosition;
   const fixed_t distance = toward.sqrtabs();
   if(distance)
   {
      const fixed_t reach = emin(288 * FRACUNIT, distance + 2 * player.radius);
      const v2fixed_t probe = toward.fixedmul(FixedDiv(reach, distance));
      const Mobj *obstruction = nullptr;
      B_firstSolidBarrel(m_lastPosition, probe, player.radius, barrels, &obstruction);
      if(obstruction && !skipFailedRouteBarrel(*obstruction) &&
         P_CheckSight(&player, obstruction) && B_verifyBarrelExplosion(*obstruction))
         return obstruction;
   }

   if(!m_barrelRouteSwitch)
      return nullptr;

   const line_t &line = *m_barrelRouteSwitch;
   const v2fixed_t start(*line.v1);
   const v2fixed_t direction(line.dx, line.dy);
   const Mobj *nearest = nullptr;
   fixed_t nearestDistance = 320 * FRACUNIT;
   for(const Mobj *barrel : barrels)
   {
      const v2fixed_t point(*barrel);
      const v2fixed_t projection = B_ProjectionOnSegment(point, start, direction, 0);
      const fixed_t fromPlayer = (point - m_lastPosition).chebabs();
      if(fromPlayer >= nearestDistance || (point - projection).chebabs() > 80 * FRACUNIT ||
         skipFailedRouteBarrel(*barrel) ||
         !P_CheckSight(&player, barrel) || !B_verifyBarrelExplosion(*barrel))
         continue;

      nearest = barrel;
      nearestDistance = fromPlayer;
   }
   return nearest;
}

static bool B_canShootBarrel(const player_t &player, const weaponinfo_t *weapon)
{
   if(!weapon || !P_WeaponHasAmmo(&player, weapon))
      return false;
   const auto flags = g_botweapons[player.pclass][weapon].flags;
   return (flags & BWI_HITSCAN) && !(flags & (BWI_MISSILE | BWI_DANGEROUS));
}

bool Bot::cleanUpBarrel(const Mobj *target, const Mobj *blockedBy,
                       const Collection<Target> &targets, const PODCollection<const Mobj *> &barrels,
                       const PODCollection<const Mobj *> &nearbyBarrels,
                       const PODCollection<const Mobj *> &blockers, angle_t commandAngle)
{
   const Mobj &player = *pl->mo;
   if(demo_version < 203 || !autoaim)
      return false;

   if(target && target->health <= 0 && B_barrelBlastPending(*target))
   {
      // Keep the route paused until the delayed blast has finished.
      moveUnderPressure({}, commandAngle);
      return true;
   }

   const bool routeChanged = m_barrelBlocksRoute &&
      (!m_hasPath || m_path.last != m_barrelCleanupDestination ||
       (m_barrelCleanupSwitch && (m_path.end.kind != BotPathEnd::KindWalkLine ||
                                  m_path.end.walkLine != m_barrelCleanupSwitch)));
   if(m_barrelCleanupTarget && (!target || target->health <= 0 || routeChanged ||
      leveltime >= m_barrelCleanupUntil ||
      B_barrelDelta(player, *target).chebabs() >= 320 * FRACUNIT))
   {
      const bool finished = target && target->health <= 0;
      if(m_barrelBlocksRoute && target && !finished && !routeChanged)
      {
         m_failedRouteBarrel = target;
         m_failedBarrelDestination = m_path.last;
         m_failedBarrelFrom = m_lastPosition;
         m_failedBarrelPosition = v2fixed_t(*target);
      }
      if(!m_barrelBlocksRoute && target && !finished)
      {
         m_skippedExtraBarrel = target;
         m_skipExtraBarrelUntil = leveltime + 2 * TICRATE;
      }
      m_barrelCleanupTarget = target = nullptr;
      m_barrelBlocksRoute = false;
      m_barrelCleanupRetryAt = leveltime + (finished ? 4 : TICRATE);
   }

   if(leveltime < m_barrelCleanupRetryAt || player.reactiontime ||
      player.z > player.zref.floor || (player.flags4 & MF4_FLY) ||
      (demo_version >= 401 && (cmd->buttons & BTN_ATTACK_ALT)) ||
      (cmd->buttons & (BT_ATTACK | BT_USE | BT_SPECIAL)))
      return false;

   const fixed_t buffer = kExplosionRadius * FRACUNIT + 2 * player.radius;
   if(blockedBy && !m_barrelBlocksRoute && !skipFailedRouteBarrel(*blockedBy) &&
      (blockedBy->flags & MF_SHOOTABLE) &&
      !(blockedBy->flags & MF_FRIEND) && B_verifyBarrelExplosion(*blockedBy))
   {
      m_barrelCleanupTarget = target = blockedBy;
      m_barrelCleanupUntil = leveltime + 4 * TICRATE;
      m_barrelBlocksRoute = true;
      m_barrelCleanupDestination = m_path.last;
      m_barrelCleanupSwitch = m_barrelRouteSwitch;
      m_barrelDetourUntil = 0;
   }
   else if(!target && m_lastCombatTic >= 0 && player.groupid == m_barrelCombatGroup &&
           leveltime - m_lastCombatTic - m_barrelCleanupPause >= 8 &&
           leveltime - m_lastCombatTic - m_barrelCleanupPause <= 5 * TICRATE)
   {
      // Clear nearby leftovers before moving on, with the same blast check
      // and safety space as an obstructing barrel.
      fixed_t nearest = 288 * FRACUNIT;
      for(const Mobj *barrel : nearbyBarrels)
      {
         if(barrel->groupid != player.groupid ||
            (barrel == m_skippedExtraBarrel && leveltime < m_skipExtraBarrelUntil))
            continue;
         const fixed_t distance = B_barrelDelta(player, *barrel).chebabs();
         if(distance < nearest && P_CheckSight(&player, barrel) && B_verifyBarrelExplosion(*barrel))
         {
            target = barrel;
            nearest = distance;
         }
      }
      if(target)
      {
         m_barrelCleanupTarget = target;
         m_barrelCleanupUntil = leveltime + 3 * TICRATE;
         m_barrelBlocksRoute = false;
      }
   }
   if(!target)
      return false;

   if(B_hasWeaponChangeRequest(*pl, *cmd))
   {
      moveUnderPressure({}, commandAngle);
      return true;
   }
   if(!B_canShootBarrel(*pl, pl->readyweapon))
   {
      for(const int type : { wp_pistol, wp_chaingun, wp_shotgun, wp_supershotgun })
      {
         const weaponinfo_t *weapon = B_resolveWeaponChange(pl, E_WeaponForDEHNum(type));
         if(B_canShootBarrel(*pl, weapon) && B_requestWeaponChange(pl, cmd, weapon))
         {
            moveUnderPressure({}, commandAngle);
            return true;
         }
      }
      return false;
   }

   const Mobj *unsafe = nullptr;
   if(B_barrelDelta(player, *target).chebabs() > buffer)
   {
      if(tryBarrelShot(targets, barrels, commandAngle, target, &unsafe))
         return true;
   }
   else
      unsafe = target;

   if(unsafe && P_CheckSight(&player, target))
   {
      const ticcmd_t prior = *cmd;
      cmd->forwardmove = cmd->sidemove = 0;
      if(stepLedges(true, {}) || escapeBarrel(*unsafe, blockers, commandAngle))
      {
         m_movementState = MovementState::Retreat;
         return true;
      }
      *cmd = prior;
   }
   if(!m_barrelBlocksRoute)
   {
      m_skippedExtraBarrel = target;
      m_skipExtraBarrelUntil = leveltime + 2 * TICRATE;
      m_barrelCleanupTarget = nullptr;
   }
   return false;
}

void Bot::resetFloorTransitRoute()
{
   m_floorTransit.goal = nullptr;
   m_floorTransit.steps = 0;
   m_floorTransit.remaining = 0;
   m_floorTransit.progressAt = 0;
   m_floorTransit.until = 0;
   m_floorTransit.waitFloor = nullptr;
   m_floorTransit.waitHeight = 0;
   m_floorTransit.waitTimer = -1;
   m_floorTransit.platStatus = -1;
   m_floorTransit.waitCeiling = nullptr;
   m_floorTransit.waitCeilingHeight = 0;
   m_floorTransit.doorTimer = -1;
   m_floorTransit.doorDirection = 0;
}

bool Bot::continueFloorTransit()
{
   // A refuge can be an island. Allow brief, measured progress toward the
   // existing objective, while keeping the damage and time budget across lips.
   FloorTransit &transit = m_floorTransit;
   if(!m_hasPath || m_path.end.kind == BotPathEnd::KindRecovery)
      return false;

   const bool activeWait = hasLiveRouteWait();
   const sector_t *floor = leveltime < transit.landingGuardUntil ?
      P_ExtremeSectorAtPoint(pl->mo, surf_floor) : nullptr;
   const FloorTransitRouteGuard guard { pl, m_floorEscapeLastDry, transit.selectedAction,
      transit.waitFloor, transit.waitCeiling, transit.poolGroup, transit.poolDamage,
      transit.poolDamageMask, transit.poolLeakiness, transit.poolFlags,
      transit.landingGuardUntil, transit.damageTaken, transit.poolValid };
   const bool landingGuard = transit.landingGuardUntil && leveltime < transit.landingGuardUntil &&
      floor && matchesFloorTransitPool(*floor, guard);
   const bool selectedAction = transit.selectedAction && transit.selectedAction->special &&
      m_path.end.kind == BotPathEnd::KindWalkLine && m_path.end.walkLine == transit.selectedAction;
   const bool authorizedTransit = landingGuard && (activeWait || selectedAction ||
      (ss && hasNearbyDryTransitExit(*ss, m_floorEscapeLastDry, *pl)));
   if(landingGuard && !authorizedTransit)
      return false;

   const bool canRestartWindow = landingGuard && authorizedTransit && transit.damageTaken < 12;
   if(transit.until && leveltime >= transit.until && canRestartWindow)
   {
      transit.until = 0;
      transit.goal = nullptr;
      transit.steps = 0;
      transit.remaining = 0;
      transit.progressAt = 0;
   }
   if((!transit.until && leveltime >= m_floorEscapeDryUntil && !activeWait && !canRestartWindow) ||
      (transit.until && leveltime >= transit.until) || transit.damageTaken >= 12 ||
      (m_floorEscapePath.last && !activeWait) ||
      (transit.until && transit.goal != m_path.last))
   {
      if(transit.damageTaken >= 12)
         B_Log("Floor transit stops at cumulative damage=%d", transit.damageTaken);
      return false;
   }

   const unsigned count = m_path.inv.getLength();
   unsigned steps = 0;
   v2fixed_t waypoint = {};
   if(ss != m_path.last)
   {
      for(unsigned i = 0; i < count; ++i)
      {
         const BNeigh *edgep = m_path.inv[i];
         if(!edgep || !edgep->myss || !edgep->otherss ||
            !botMap->hasValidMid(*edgep->myss) || !botMap->hasValidMid(*edgep->otherss))
            return false;
         const BNeigh &edge = *edgep;
         if(edge.myss != ss)
            continue;
         if(!botMap->canPassNow(*edge.myss, *edge.otherss, pl->mo->height))
         {
            const bool sameLift = activeWait && m_routeWaitFloor &&
               edge.otherss->msector->getFloorSector() == m_routeWaitFloor;
            const bool sameDoor = activeWait && m_routeWaitCeiling &&
               edge.otherss->msector->getCeilingSector() == m_routeWaitCeiling;
            if(!sameLift && !sameDoor)
               return false;
         }
         steps = i + 1;
         waypoint = B_ProjectionOnSegment(m_lastPosition, edge.v, edge.d, 0);
         break;
      }
      if(!steps)
         return false;
   }
   else if(m_path.end.kind == BotPathEnd::KindWalkLine)
   {
      const line_t &line = *m_path.end.walkLine;
      waypoint = B_ProjectionOnSegment(m_lastPosition, v2fixed_t(*line.v1), v2fixed_t(line.dx, line.dy), 0);
   }
   else
   {
      waypoint = m_path.end.coord;
      if(P_ExtremeSectorAtPoint(waypoint.x, waypoint.y, surf_floor) == m_floorEscapeLastDry)
         return false;
   }

   const fixed_t remaining = (waypoint - m_lastPosition).sqrtabs();
   bool progressed = false;
   if(!transit.until)
   {
      transit.goal = m_path.last;
      transit.steps = steps;
      transit.remaining = remaining;
      transit.progressAt = leveltime;
      transit.until = leveltime + 3 * TICRATE;
      B_Log("Floor transit start goal=%d damage=%d", eindex(m_path.last - &botMap->ssectors[0]),
            transit.damageTaken);
   }
   else if(transit.goal != m_path.last || steps > transit.steps)
      return false;
   else if(steps < transit.steps || transit.remaining - remaining >= 8 * FRACUNIT)
   {
      transit.steps = steps;
      transit.remaining = remaining;
      transit.progressAt = leveltime;
      progressed = true;
   }
   if(m_routeActionIntent && m_routeWaitFloor)
   {
      const bool sameWait = transit.waitFloor == m_routeWaitFloor;
      if(!sameWait || transit.waitHeight != m_routeWaitHeight ||
         (m_routeWaitTimer >= 0 && transit.waitTimer > m_routeWaitTimer) ||
         transit.platStatus != m_routePlatStatus)
         progressed = true;
      transit.waitFloor = m_routeWaitFloor;
      transit.waitHeight = m_routeWaitHeight;
      transit.waitTimer = m_routeWaitTimer;
      transit.platStatus = m_routePlatStatus;

      const bool sameDoorWait = transit.waitCeiling == m_routeWaitCeiling;
      if(!sameDoorWait || transit.waitCeilingHeight != m_routeWaitCeilingHeight ||
         (m_routeDoorTimer >= 0 && transit.doorTimer > m_routeDoorTimer) ||
         transit.doorDirection != m_routeDoorDirection)
         progressed = true;
      transit.waitCeiling = m_routeWaitCeiling;
      transit.waitCeilingHeight = m_routeWaitCeilingHeight;
      transit.doorTimer = m_routeDoorTimer;
      transit.doorDirection = m_routeDoorDirection;
   }
   if(progressed)
   {
      transit.progressAt = leveltime;
      transit.until = leveltime + 3 * TICRATE;
   }
   return leveltime - transit.progressAt < TICRATE / 2;
}

bool Bot::escapeDamagingFloor(const PODCollection<const Mobj *> &blockers, angle_t commandAngle, bool combatThreat)
{
   const Mobj &player = *pl->mo;
   const sector_t *floor = P_ExtremeSectorAtPoint(&player, surf_floor);
   const bool exposed = isTakingFloorDamage(*pl, floor);

   FloorTransit &transit = m_floorTransit;
   if(transit.poolValid && player.health < transit.lastHealth)
      transit.damageTaken += transit.lastHealth - player.health;
   transit.lastHealth = player.health;
   if(exposed && floor)
   {
      const int poolFlags = floor->damageflags & (SDMG_IGNORESUIT | SDMG_ENDGODMODE | SDMG_EXITLEVEL);
      const bool samePool = transit.poolValid && transit.poolGroup == floor->groupid &&
                            transit.poolDamage == floor->damage &&
                            transit.poolDamageMask == floor->damagemask &&
                            transit.poolLeakiness == floor->leakiness && transit.poolFlags == poolFlags;
      if(!samePool)
      {
         transit = {};
         transit.poolValid = true;
         transit.poolGroup = floor->groupid;
         transit.poolDamage = floor->damage;
         transit.poolDamageMask = floor->damagemask;
         transit.poolLeakiness = floor->leakiness;
         transit.poolFlags = poolFlags;
         transit.lastHealth = player.health;
         transit.goal = m_hasPath ? m_path.last : nullptr;
      }
   }
   const auto clearRoute = [this]()
   {
      m_floorEscapePath.last = nullptr;
      m_floorEscapeStep = m_floorEscapeBlocked = nullptr;
      m_floorEscapeRetryAt = m_floorEscapeBlockedUntil = 0;
      m_floorEscapeWaypointValid = false;
      // Floor transit owns its own bounded lift/door wait clock.
      m_floorEscapeProgressOrigin = {};
      m_floorEscapeProgressAt = 0;
      m_floorEscapeProgressActive = false;
   };
   const auto rememberDryLanding = [this, &transit](const sector_t *dry)
   {
      m_floorEscapeLastDry = dry;
      m_floorEscapeDryUntil = leveltime + 2 * TICRATE;
      // Ordinary shore and low-damage crossings use the existing escape logic.
      if(!transit.poolValid || transit.poolDamage < kSevereLiftReturnDamage)
         return false;
      const auto *lift = thinker_cast<const PlatThinker *>(dry->srf.floor.data);
      if(!lift || lift->status == PlatThinker::in_stasis)
         return false;
      // Returning to the same lift and nearby shore cannot keep renewing the guard.
      if(transit.landingGuardUntil &&
         (m_lastPosition - transit.landingGuardOrigin).chebabs() <= 256 * FRACUNIT)
         return false;
      transit.landingGuardOrigin = m_lastPosition;
      transit.landingGuardUntil = leveltime + 30 * TICRATE;
      transit.selectedAction = nullptr;
      if(m_path.end.kind == BotPathEnd::KindWalkLine && m_path.end.walkLine &&
         goalTable.hasKey(BOT_WALKTRIG) &&
         goalTable.getV2Fixed(BOT_WALKTRIG, { D_MININT, D_MININT }) ==
            v2fixed_t(*m_path.end.walkLine->v1) &&
         LevelStateStack::Peek(*m_path.end.walkLine, *pl, nullptr))
         transit.selectedAction = m_path.end.walkLine;
      fprintf(stderr, "DoomScape: dry lift landing map=%s tic=%d sector=%d return-hazard-damage=%d\n",
              gamemapname ? gamemapname : "?", leveltime, static_cast<int>(dry - ::sectors),
              transit.poolDamage);
      return true;
   };
   if(exposed && !combatThreat && continueFloorTransit())
   {
      clearRoute();
      return false;
   }
   if(!exposed && m_floorTransit.until && !m_floorEscapePath.last && floor != m_floorEscapeLastDry &&
      player.z == player.zref.floor && isDryFloor(m_lastPosition, floor) &&
      floorHasDryClearance(m_lastPosition, player.radius))
   {
      if(rememberDryLanding(floor))
      {
         if(m_hasPath && m_path.last && m_path.end.kind != BotPathEnd::KindRecovery)
         {
            m_floorResumeGoal = true;
            m_hasPath = false;
            m_goalRetrySS = nullptr;
         }
         cmd->forwardmove = cmd->sidemove = 0;
         return true;
      }
   }
   // Only contact starts an escape. Once underway, an 8-unit lip can
   // support the player before the center has crossed out of the hazard.
   if(!exposed && (!m_floorEscapePath.last || !enable_nuke || !floor ||
      (floor->damageflags & SDMG_EXITLEVEL) || player.z != player.zref.floor))
   {
      clearRoute();
      return false;
   }
   if(player.reactiontime)
      return false;

   const auto &edges = m_floorEscapePath.inv;
   const BNeigh *step = nullptr;
   if(m_floorEscapePath.last)
   {
      const v2fixed_t goal = m_floorEscapePath.end.coord;
      const sector_t *destination = P_ExtremeSectorAtPoint(goal.x, goal.y, surf_floor);
      if(!exposed && isDryFloor(m_lastPosition, floor))
      {
         const bool settled = floor == destination && floorHasDryClearance(m_lastPosition, player.radius);
         if(settled || (ss == m_floorEscapePath.last &&
                        positionDistance(m_lastPosition, goal) <= 6 * FRACUNIT))
         {
            const bool protectLanding = rememberDryLanding(floor);
            bool knownGoal = m_policyDeadline ||
                             (m_deepPromise.isActive() && m_deepPromise.sss.count(m_path.last));
            if(!knownGoal && m_path.last && m_path.end.kind == BotPathEnd::KindWalkLine &&
               m_path.end.walkLine && goalTable.hasKey(BOT_WALKTRIG))
               knownGoal = goalTable.getV2Fixed(BOT_WALKTRIG, { D_MININT, D_MININT }) ==
                           v2fixed_t(*m_path.end.walkLine->v1);
            if(!knownGoal && m_path.last && m_path.end.kind == BotPathEnd::KindCoord)
            {
               knownGoal = goalTable.hasKey(BOT_PICKUP) &&
                           goalTable.getV2Fixed(BOT_PICKUP, { D_MININT, D_MININT }) == m_path.end.coord;
               const sector_t *goalFloor = m_path.last->msector->getFloorSector();
               const v2fixed_t exitTag{ static_cast<int>(goalFloor - ::sectors), 0 };
               knownGoal |= (goalFloor->damageflags & SDMG_EXITLEVEL) && goalTable.hasKey(BOT_FLOORSECTOR) &&
                            goalTable.getV2Fixed(BOT_FLOORSECTOR, { D_MININT, D_MININT }) == exitTag;
            }
            m_floorResumeGoal = m_hasPath && m_path.last &&
                                m_path.end.kind != BotPathEnd::KindRecovery && knownGoal;
            if(m_floorResumeGoal)
               B_Log("Keep floor objective goal=%d kind=%d",
                     eindex(m_path.last - &botMap->ssectors[0]), static_cast<int>(m_path.end.kind));
            else
               resetFloorTransitRoute();
            clearRoute();
            m_hasPath = false;
            m_goalRetrySS = nullptr;
            if(protectLanding)
               cmd->forwardmove = cmd->sidemove = 0;
            return protectLanding;
         }
      }
      if(ss != m_floorEscapePath.last)
      {
         for(const BNeigh *edge : edges)
         {
            if(edge && edge->myss == ss && edge->otherss)
            {
               step = edge;
               break;
            }
         }
      }
   }

   FloorEscapeSearch search { leveltime < m_floorEscapeBlockedUntil ? m_floorEscapeBlocked : nullptr,
                              leveltime < m_floorEscapeDryUntil ? m_floorEscapeLastDry : nullptr,
                              player.height, player.groupid };
   if((!step && ss != m_floorEscapePath.last) || (step && !canCrossFloorEscapeEdge(*step, &search)))
   {
      if(leveltime < m_floorEscapeRetryAt)
         return false;
      m_floorEscapeRetryAt = leveltime + TICRATE / 4;
      m_floorEscapePath.last = nullptr;
      m_floorEscapeWaypointValid = false;
      LevelStateStack::SetKeyPlayer(pl);
      if(!m_finder.FindNextGoal(m_lastPosition, m_floorEscapePath, true, dryFloorGoal, &search,
                                canCrossFloorEscapeEdge, 512))
      {
         if(!search.excludedDry)
            return false;
         // The previous refuge can be the only reachable safe ground.
         search.excludedDry = nullptr;
         if(!m_finder.FindNextGoal(m_lastPosition, m_floorEscapePath, true, dryFloorGoal, &search,
                                   canCrossFloorEscapeEdge, 512))
            return false;
      }
      step = edges.isEmpty() ? nullptr : edges.back();
      if(!m_floorEscapeProgressActive)
      {
         m_floorEscapeProgressAt = leveltime;
         m_floorEscapeProgressOrigin = m_lastPosition;
         m_floorEscapeProgressActive = true;
      }
   }

   const auto clearOfActors = [this, &player, &blockers](v2fixed_t goal)
   {
      const v2fixed_t delta = goal - m_lastPosition;
      const fixed_t distance = delta.sqrtabs();
      const v2fixed_t probe = distance > kCombatLaneRange ?
                             delta.fixedmul(FixedDiv(kCombatLaneRange, distance)) : delta;
      for(const Mobj *actor : blockers)
      {
         if(B_solidIntercept(m_lastPosition, probe, *actor, player.radius) < 1)
            return false;
      }
      return true;
   };

   if(step != m_floorEscapeStep)
   {
      m_floorEscapeStep = step;
      m_floorEscapeWaypointValid = false;
   }
   if(!m_floorEscapeWaypointValid || !clearOfActors(m_floorEscapeWaypoint))
   {
      m_floorEscapeWaypointValid = false;
      if(step && step->myss && step->otherss && botMap->hasValidMid(*step->myss) &&
         botMap->hasValidMid(*step->otherss))
      {
         // Keep the closest usable opening. Steering for the middle of a
         // long edge can send the bot sideways along a damaging bank.
         const fixed_t edgeLength = step->d.sqrtabs();
         const v2fixed_t edgePadding = edgeLength > 2 * player.radius ?
            step->d.fixedmul(FixedDiv(player.radius, edgeLength)) : step->d / 2;
         const v2fixed_t crossing = B_ProjectionOnSegment(m_lastPosition, step->v + edgePadding,
                                                          step->d - edgePadding - edgePadding, 0);
         const v2fixed_t alternatives[] = { crossing, step->v + step->d / 2,
                                            step->v + step->d / 4, step->v + step->d - step->d / 4 };
         for(const v2fixed_t point : alternatives)
         {
            const v2fixed_t inward = step->otherss->mid - point;
            const fixed_t distance = inward.sqrtabs();
            const v2fixed_t waypoint = distance > 24 * FRACUNIT ?
               point + inward.fixedmul(FixedDiv(24 * FRACUNIT, distance)) : step->otherss->mid;
            if(&botMap->pointInSubsector(waypoint) == step->otherss && clearOfActors(waypoint))
            {
               m_floorEscapeWaypoint = waypoint;
               m_floorEscapeWaypointValid = true;
               break;
            }
         }
      }
      else if(!step)
      {
         m_floorEscapeWaypoint = m_floorEscapePath.end.coord;
         m_floorEscapeWaypointValid = clearOfActors(m_floorEscapeWaypoint);
      }
   }

   const v2fixed_t toward = m_floorEscapeWaypoint - m_lastPosition;
   const fixed_t remaining = toward.sqrtabs();
   if(m_floorEscapeWaypointValid && m_floorEscapeProgressActive)
   {
      // Compare both positions to the current waypoint so retargeting cannot
      // look like movement while real displacement survives waypoint changes.
      const fixed_t fromProgress = (m_floorEscapeWaypoint - m_floorEscapeProgressOrigin).sqrtabs();
      if(fromProgress - remaining >= 8 * FRACUNIT)
      {
         m_floorEscapeProgressAt = leveltime;
         m_floorEscapeProgressOrigin = m_lastPosition;
      }
   }
   if(m_floorEscapeProgressActive && leveltime - m_floorEscapeProgressAt >= TICRATE / 2)
   {
      m_floorEscapeBlocked = step;
      m_floorEscapeBlockedUntil = leveltime + TICRATE / 2;
      m_floorEscapePath.last = nullptr;
      m_floorEscapeWaypointValid = false;
      // A diagnosed stall earns one bounded window to try the alternate route.
      m_floorEscapeProgressAt = leveltime;
      m_floorEscapeProgressOrigin = m_lastPosition;
      return false;
   }
   if(!m_floorEscapeWaypointValid || !remaining)
      return false;

   m_combatManeuver = {};
   m_barrelDetourUntil = 0;
   m_movementState = MovementState::FloorEscape;
   cmd->forwardmove = cmd->sidemove = 0;
   if(!stepLedges(true, {}))
   {
      const fixed_t speed = emin(remaining, eclamp(remaining / 4, 3 * FRACUNIT, 12 * FRACUNIT));
      moveUnderPressure(toward.fixedmul(FixedDiv(speed, remaining)), commandAngle, true);
   }
   return true;
}

bool Bot::canUseCombatLane(v2fixed_t goal, const PODCollection<const Mobj *> &blockers) const
{
   const Mobj &player = *pl->mo;
   const v2fixed_t movement = goal - m_lastPosition;
   if(player.flags & MF_SOLID && !(player.flags & MF_NOCLIP))
   {
      for(const Mobj *actor : blockers)
      {
         if(B_solidIntercept(m_lastPosition, movement, *actor, player.radius) < 1)
            return false;
      }
   }
   return canRetreatTo(goal, true);
}

bool Bot::chooseCombatLane(const Target &threat, const CombatInfo &cinfo,
                           const PODCollection<const Mobj *> &blockers, angle_t commandAngle)
{
   CombatManeuver &maneuver = m_combatManeuver;
   const v2fixed_t delta = threat.coord - m_lastPosition;
   const angle_t bearing = delta ? delta.angle() : commandAngle;
   const fixed_t distance = delta.sqrtabs();
   const int laneCommitment = threat.type == TargetMissile ? kProjectileLaneCommitment :
                                                               kCombatCommitment;
   const auto select = [this, &maneuver, laneCommitment](v2fixed_t goal, angle_t heading,
                                                         bool retreating)
   {
      maneuver.goal = goal;
      maneuver.heading = heading;
      maneuver.until = leveltime + laneCommitment;
      maneuver.retreating = retreating;
      return true;
   };
   const auto stalled = [&maneuver](angle_t heading)
   {
      // Keep the failed direction out of the next choice, including nearby angled probes.
      return leveltime < maneuver.stalledUntil &&
             heading - maneuver.stalledHeading + ANG45 / 2 < ANG45;
   };

   if(threat.type == TargetMissile)
   {
      // Compare all eight local directions against every scored projectile path.
      // This permits a lateral move or an advance when it clears the trajectories;
      // retreat is only one candidate, never the mandatory response.
      const angle_t headings[] = { bearing + ANG90, bearing - ANG90,
                                   bearing + ANG45, bearing - ANG45,
                                   bearing + ANG90 + ANG45, bearing - ANG90 - ANG45,
                                   bearing, bearing + ANG180 };
      const angle_t reference = m_realVelocity.chebabs() > FRACUNIT ?
                                m_realVelocity.angle() : maneuver.heading;
      const auto scoreLane = [&](angle_t heading, int moveTics) -> double
      {
         const v2fixed_t desiredVelocity = v2fixed_t::polar(kCombatSpeed, heading);
         double exposure = 0.0;
         for(int i = 0; i < cinfo.projectileThreatCount; ++i)
         {
            const Target *projectile = cinfo.projectileThreats[i];
            if(projectile && projectile->mobj)
               exposure += B_projectilePathRisk(*pl->mo, *projectile->mobj,
                                                desiredVelocity, moveTics,
                                                cinfo.projectileSplash[i]);
         }
         const double turnCost = 0.05 *
            (1.0 - static_cast<double>(B_AngleCosine(heading - reference)) / FRACUNIT);
         return exposure + turnCost;
      };
      double bestScore = DBL_MAX;
      angle_t bestHeading = 0;
      v2fixed_t bestGoal;
      bool found = false;

      for(const fixed_t length : { kCombatLaneRange, kCombatLaneMinimum })
      {
         for(const angle_t heading : headings)
         {
            if(stalled(heading))
               continue;
            const v2fixed_t movement = v2fixed_t::polar(length, heading);
            const v2fixed_t goal = m_lastPosition + movement;
            if(!canUseCombatLane(goal, blockers))
               continue;

            const int moveTics = eclamp(length / kCombatSpeed, 1, kProjectileLaneLookahead);
            const double score = scoreLane(heading, moveTics);
            if(!found || score < bestScore)
            {
               bestScore = score;
               bestHeading = heading;
               bestGoal = goal;
               found = true;
            }
         }
      }

      // Keep a still-valid lane when its projected risk is close to the best
      // alternative. This avoids rotating away from a safe dodge every tic.
      const v2fixed_t currentRemaining = maneuver.goal - m_lastPosition;
      const bool currentLaneValid = leveltime < maneuver.until &&
         currentRemaining.chebabs() > 8 * FRACUNIT && !stalled(maneuver.heading) &&
         canUseCombatLane(maneuver.goal, blockers);
      if(currentLaneValid)
      {
         const int moveTics = eclamp(currentRemaining.sqrtabs() / kCombatSpeed,
                                     1, kProjectileLaneLookahead);
         const double currentScore = scoreLane(maneuver.heading, moveTics);
         if(!found || currentScore <= bestScore + 0.10)
         {
            if(!m_projectileLaneLogged)
            {
               fprintf(stderr, "DoomScape: projectile-response map=%s tic=%d paths=%d heading=%d score=%.3f retained=1\n",
                       gamemapname ? gamemapname : "?", leveltime, cinfo.projectileThreatCount,
                       static_cast<int16_t>(maneuver.heading >> 16), currentScore);
               m_projectileLaneLogged = true;
            }
            return select(maneuver.goal, maneuver.heading, maneuver.retreating);
         }
      }
      if(found)
      {
         const bool retreating = B_AngleCosine(bestHeading - bearing) < -FRACUNIT / 2;
         if(!m_projectileLaneLogged)
         {
            fprintf(stderr, "DoomScape: projectile-response map=%s tic=%d paths=%d heading=%d score=%.3f retained=0\n",
                    gamemapname ? gamemapname : "?", leveltime, cinfo.projectileThreatCount,
                    static_cast<int16_t>(bestHeading >> 16), bestScore);
            m_projectileLaneLogged = true;
         }
         return select(bestGoal, bestHeading, retreating);
      }
      return false;
   }

   // Incoming projectiles have already had first choice. Reuse only
   // points the ordinary trail, live geometry and solid-actor checks permit.
   const LanePolicy &lane = lanePolicy();
   const bool contact = useHiPolicy(*this) && threat.type == TargetMonster &&
                        cinfo.nearestRanged && cinfo.nearestRanged->mobj;
   if(contact && cinfo.rangedThreats >= lane.pressure && pl->health <= lane.health &&
      m_pressureStart >= 0 && leveltime - m_pressureStart >= lane.delay &&
      leveltime >= m_retreatAttemptAt)
   {
      m_retreatAttemptAt = leveltime + lane.retry;
      if(findRetreatGoal(*cinfo.nearestRanged->mobj, blockers))
      {
         const angle_t heading = (m_retreatGoal - m_lastPosition).angle();
         if(!stalled(heading))
            return select(m_retreatGoal, heading, true);
      }
   }

   const int explosion = B_MobjDeathExplosion(*threat.mobj);
   const fixed_t separation = (explosion ? (explosion + 128) * FRACUNIT : MELEERANGE) +
                              M_DoubleToFixed(cinfo.totalThreat * 3) + threat.mobj->radius;
   angle_t offsets[] = { ANG90, ANG45, ANG90 + ANG45, ANG180 };
   if(contact && (lane.backwards == 2 || (lane.backwards == 1 && cinfo.rangedThreats > 1)))
      std::swap(offsets[1], offsets[2]);
   for(const angle_t offset : offsets)
   {
      const bool retreating = offset > ANG90;
      const bool advancing = offset < ANG90;
      if(advancing && distance < separation + kCombatLaneMinimum)
         continue;

      // Continue the current direction when the two sides offer the same clearance.
      angle_t headings[] = { bearing + offset, bearing - offset };
      const angle_t reference = m_realVelocity.chebabs() > FRACUNIT ?
                                m_realVelocity.angle() : maneuver.heading;
      if(B_AngleCosine(headings[1] - reference) > B_AngleCosine(headings[0] - reference))
         std::swap(headings[0], headings[1]);

      const fixed_t laneRange = contact ? lane.lane * FRACUNIT : kCombatLaneRange;
      for(const fixed_t length : { laneRange, kCombatLaneMinimum })
      {
         for(unsigned i = 0; i < (offset == ANG180 ? 1u : 2u); ++i)
         {
            const angle_t heading = headings[i];
            if(stalled(heading))
               continue;
            const v2fixed_t movement = v2fixed_t::polar(length, heading);
            const fixed_t endDistance = (delta - movement).sqrtabs();
            if((advancing && endDistance < separation) ||
               (retreating && endDistance < distance + 12 * FRACUNIT))
               continue;

            const v2fixed_t goal = m_lastPosition + movement;
            if(canUseCombatLane(goal, blockers))
               return select(goal, heading, retreating);
         }
      }
   }

   // At a wall, both threat-relative sidesteps can point into obstacles.
   // An exact axis can follow the wall without drifting into it.
   const v2fixed_t axes[] = { { FRACUNIT, 0 }, { 0, FRACUNIT },
                             { -FRACUNIT, 0 }, { 0, -FRACUNIT } };
   for(const fixed_t length : { kCombatLaneRange, kCombatLaneMinimum })
   {
      int best = -1;
      fixed_t bestDistance = distance + 12 * FRACUNIT;
      for(unsigned i = 0; i < earrlen(axes); ++i)
      {
         const angle_t heading = i * static_cast<angle_t>(ANG90);
         const v2fixed_t movement = axes[i].fixedmul(length);
         const fixed_t endDistance = (delta - movement).sqrtabs();
         if(endDistance > bestDistance && !stalled(heading) &&
            canUseCombatLane(m_lastPosition + movement, blockers))
         {
            best = i;
            bestDistance = endDistance;
         }
      }
      if(best >= 0)
      {
         const angle_t heading = best * static_cast<angle_t>(ANG90);
         const bool retreating = B_AngleCosine(heading - bearing) < -FRACUNIT / 2;
         return select(m_lastPosition + axes[best].fixedmul(length), heading, retreating);
      }
   }

   // Sustained ranged pressure can make an earlier position worth revisiting.
   if(cinfo.nearestRanged && m_pressureStart >= 0 && leveltime < m_pressureUntil &&
      leveltime - m_pressureStart >= kRetreatDelay && leveltime >= m_retreatAttemptAt)
   {
      m_retreatAttemptAt = leveltime + TICRATE;
      if(findRetreatGoal(*cinfo.nearestRanged->mobj, blockers))
      {
         const angle_t heading = (m_retreatGoal - m_lastPosition).angle();
         if(!stalled(heading))
            return select(m_retreatGoal, heading, true);
      }
   }
   return false;
}

void Bot::applyCombatMovement(const CombatInfo &cinfo, const Target *threat, bool protectedMove,
                             const PODCollection<const Mobj *> &blockers, angle_t commandAngle)
{
   const bool heavyFire = cinfo.rangedThreats >= kHeavyRangedThreats ||
                         (cinfo.rangedThreats && m_recentDamage >= kHeavyDamage);
   if(heavyFire)
   {
      if(m_pressureStart < 0 || leveltime >= m_pressureUntil)
         m_pressureStart = leveltime;
      m_pressureUntil = leveltime + kPressureGrace;
   }
   // Keep a recent trail during contact, including lighter pressure.
   if(useHiPolicy(*this) && cinfo.nearestRanged &&
      cinfo.rangedThreats >= lanePolicy().pressure && pl->health <= lanePolicy().health)
   {
      if(m_pressureStart < 0 || leveltime >= m_pressureUntil)
         m_pressureStart = leveltime;
      m_pressureUntil = leveltime + kPressureGrace;
      rememberRetreatPoint();
   }
   if(leveltime >= m_pressureUntil)
   {
      m_pressureStart = -1;
      m_retreatAttemptAt = 0;
      rememberRetreatPoint();
   }
   if(!threat || protectedMove)
   {
      m_combatManeuver = {};
      return;
   }

   CombatManeuver &maneuver = m_combatManeuver;
   if(maneuver.group != pl->mo->groupid || pl->mo->reactiontime)
      maneuver = {};
   if(pl->mo->reactiontime)
      return;
   maneuver.group = pl->mo->groupid;

   cmd->forwardmove = cmd->sidemove = 0;
   if(stepLedges(true, {}))
   {
      m_combatManeuver = {};
      return;
   }

   // Measure actual player displacement in the chosen direction, including during collisions.
   const v2fixed_t traveled = m_lastPosition - maneuver.progressOrigin;
   const fixed_t progress = FixedMul(traveled.x, B_AngleCosine(maneuver.heading)) +
                            FixedMul(traveled.y, B_AngleSine(maneuver.heading));
   if(!maneuver.until || progress >= 12 * FRACUNIT)
   {
      maneuver.progressOrigin = m_lastPosition;
      maneuver.progressSince = leveltime;
   }
   else if(leveltime - maneuver.progressSince >= kCombatStall)
   {
      maneuver.stalledHeading = maneuver.heading;
      maneuver.stalledUntil = leveltime + kCombatStall;
      maneuver.until = 0;
      maneuver.progressOrigin = m_lastPosition;
      maneuver.progressSince = leveltime;
   }

   const v2fixed_t remaining = maneuver.goal - m_lastPosition;
   const bool committed = threat->type != TargetMissile &&
                          leveltime < maneuver.until && remaining.chebabs() > 8 * FRACUNIT &&
                          canUseCombatLane(maneuver.goal, blockers);
   const bool waitingToRetry = threat->type != TargetMissile && leveltime < maneuver.retryAt;
   if(!committed && (waitingToRetry ||
                      !chooseCombatLane(*threat, cinfo, blockers, commandAngle)))
   {
      maneuver.until = 0;
      if(leveltime >= maneuver.retryAt)
         maneuver.retryAt = leveltime + 3;
      m_movementState = MovementState::HoldRange;
      moveUnderPressure({}, commandAngle);
      return;
   }

   m_movementState = maneuver.retreating ? MovementState::Retreat : MovementState::Combat;
   const v2fixed_t toward = maneuver.goal - m_lastPosition;
   const fixed_t distance = toward.sqrtabs();
   const fixed_t laneSpeed = useHiPolicy(*this) && threat->type == TargetMonster &&
                             cinfo.nearestRanged ? lanePolicy().speed * FRACUNIT : kCombatSpeed;
   const fixed_t speed = emin(laneSpeed, distance);
   const v2fixed_t velocity = toward.x && toward.y ? v2fixed_t::polar(speed, toward.angle()) :
                              toward.fixedmul(FixedDiv(speed, distance));
   moveUnderPressure(velocity, commandAngle, true);
}

//
// True if given neigh goes into a sector that will open up soon, or if it's an incoming crusher.
//
bool Bot::shouldWaitSector(const BNeigh &neigh) const
{
   if(!neigh.myss || !neigh.otherss || !botMap->hasValidMid(*neigh.myss) ||
      !botMap->hasValidMid(*neigh.otherss))
      return true;
   if (!botMap->canPassNow(*ss, *neigh.otherss, pl->mo->height))
       return true;

    const sector_t* nsector = neigh.otherss->msector->getCeilingSector();
    const sector_t* msector = ss->msector->getCeilingSector();

    if(nsector != msector)
    {
       const CeilingThinker* ct = thinker_cast<const CeilingThinker*>(nsector->srf.ceiling.data);

       // TODO: actually try to stop asap
        if(ct && ct->crush > 0 && ct->direction == plat_down)
            return true;
    }
   return false;
}

//
// True if bot would like to open the door
//
static bool B_wantOpenDoor(const sector_t &sector)
{
   auto doorTh = thinker_cast<VerticalDoorThinker *>(sector.srf.ceiling.data);
   return (!doorTh &&
           sector.srf.ceiling.height < P_FindLowestCeilingSurrounding(&sector) - 4 * FRACUNIT) ||
   (doorTh && doorTh->direction == plat_down);
}

bool Bot::avoidIrreversibleDamageEntry(const BNeigh &edge, void *data)
{
   const Bot &bot = *static_cast<const Bot *>(data);
   const player_t &player = *bot.pl;
   if(!edge.myss || !edge.otherss || !botMap->hasValidMid(*edge.myss) ||
      !botMap->hasValidMid(*edge.otherss))
      return false;
   if(!navigationRouteEdge(edge, data))
      return false;
   const BSubsec &destination = *edge.otherss;
   const sector_t *floor = destination.msector->getFloorSector();
   return !floorWouldHurtAt(player, destination.mid, floor) ||
          (botMap->canPass(destination, *edge.myss, player.mo->height) &&
           botMap->canPassNow(destination, *edge.myss, player.mo->height));
}

void Bot::setGoalPolicy(GoalPolicy policy)
{
   if(m_goalPolicy == policy)
      return;
   settleRetainedCompletionEvents();
   m_goalPolicy = policy;
   ++m_policyObjectiveEpoch;
   m_policyReplan = true;
   clearRetainedObjective();
}

void Bot::clearPolicyObjective()
{
   m_policyDestination = nullptr;
   m_policyActor = nullptr;
   m_policySecret = nullptr;
   m_policyDeadline = 0;
   m_policyInterruptionTics = 0;
   m_policyInterrupted = false;
   m_policyRecoverySource = nullptr;
   m_policyRecoveryUsed = false;
   m_policyRecoveryVetoSource = nullptr;
   m_policyRecoveryVetoFirstHop = nullptr;
   m_policyRecoveryAllowSameApproach = false;
   m_policyRouteSource = nullptr;
   m_policyRouteFirstHop = nullptr;
}

void Bot::updateBossEncounter()
{
   const unsigned activeFlags = B_activeBossActorFlags();
   if(!activeFlags)
   {
      m_bossEncounter = {};
      cancelCombatSupply();
      return;
   }

   if(m_bossEncounter.active && m_bossEncounter.actorFlags != activeFlags)
   {
      m_bossEncounter = {};
      cancelCombatSupply();
   }

   if(!m_bossEncounter.active && m_currentTargetMobj && B_isActiveBossGate(*m_currentTargetMobj))
   {
      m_bossEncounter.active = true;
      m_bossEncounter.actorFlags = activeFlags;
      m_bossEncounter.scanAt = 0;
      m_bossEncounter.deadActorFlags = 0;
      fprintf(stderr, "DoomScape: boss gate engaged map=%s tic=%d type=%d health=%d\n",
              gamemapname ? gamemapname : "?", leveltime,
              m_currentTargetMobj->type, m_currentTargetMobj->health);
   }

   if(!m_bossEncounter.active || leveltime < m_bossEncounter.scanAt)
      return;

   m_bossEncounter.scanAt = leveltime + TICRATE;
   const B_BossActorScan scan = B_scanActiveBossActors(m_bossEncounter.actorFlags);
   m_bossEncounter.deadActorFlags |= scan.deadFlags;
   if(scan.liveFlags & m_bossEncounter.actorFlags)
      return;

   if((m_bossEncounter.deadActorFlags & m_bossEncounter.actorFlags) == m_bossEncounter.actorFlags)
      fprintf(stderr, "DoomScape: boss gate death confirmed map=%s tic=%d flags=%x\n",
              gamemapname ? gamemapname : "?", leveltime, m_bossEncounter.actorFlags);

   // A missing thinker without a sampled corpse is not proof of a boss kill.
   // Stop following the encounter, but leave completion verification to the
   // engine's actual exit/floor transition.
   m_bossEncounter = {};
   cancelCombatSupply();
}

bool Bot::hasUsefulBossWeapon() const
{
   B_AnalyzeWeapons(pl->pclass);
   const auto classWeapons = g_botweapons.find(pl->pclass);
   if(classWeapons == g_botweapons.end())
      return false;

   for(const auto &entry : classWeapons->second)
   {
      const weaponinfo_t *weapon = entry.first;
      if(!weapon || weapon->dehnum <= wp_pistol || !E_PlayerOwnsWeapon(pl, weapon) ||
         (entry.second.flags & BWI_MELEE_ONLY))
         continue;
      if(P_WeaponHasAmmo(pl, weapon))
         return true;
   }
   return false;
}

bool Bot::bossSupplyPickup(const Mobj &special, bool seekHealth, bool seekWeapon) const
{
   if(!(special.flags & MF_SPECIAL) || !special.info || !checkItemType(&special))
      return false;

   const e_pickupfx_t *pickup = special.info->pickupfx ? special.info->pickupfx :
                                E_PickupFXForSprNum(special.sprite);
   if(!pickup || !pickup->numEffects)
      return false;

   const bool dropped = !!(special.flags & MF_DROPPED);
   B_AnalyzeWeapons(pl->pclass);
   const auto classWeapons = g_botweapons.find(pl->pclass);
   for(unsigned i = 0; i < pickup->numEffects; ++i)
   {
      const itemeffect_t *effect = pickup->effects[i];
      if(!effect)
         continue;

      switch(effect->getInt("class", ITEMFX_NONE))
      {
      case ITEMFX_HEALTH:
         if(seekHealth && pl->health < 80 && B_CheckBody(pl, effect))
            return true;
         break;
      case ITEMFX_ARMOR:
         if(seekHealth && pl->armorpoints < 50 && B_calcPlayerHealth(pl) < 100 &&
            B_CheckArmour(pl, effect))
            return true;
         break;
      case ITEMFX_WEAPONGIVER:
      {
         const weaponinfo_t *weapon = E_WeaponForName(effect->getString("weapon", ""));
         if(seekWeapon && weapon && weapon->dehnum > wp_pistol &&
            B_CheckWeapon(pl, effect, dropped, &special))
            return true;
         break;
      }
      case ITEMFX_AMMO:
      {
         if(!seekWeapon || classWeapons == g_botweapons.end() ||
            !B_CheckAmmoPickup(pl, effect, dropped, special.dropamount))
            break;
         const itemeffect_t *ammo = E_ItemEffectForName(effect->getString("ammo", ""));
         if(!ammo)
            break;
         for(const auto &entry : classWeapons->second)
         {
            const weaponinfo_t *weapon = entry.first;
            if(!weapon || weapon->dehnum <= wp_pistol || (entry.second.flags & BWI_MELEE_ONLY) ||
               !E_PlayerOwnsWeapon(pl, weapon))
               continue;
            if(weapon->ammo == ammo)
               return true;
         }
         break;
      }
      default:
         break;
      }
   }
   return false;
}

bool Bot::bossSupplyObjective(const BSubsec &subsector, BotPathEnd &end, void *data)
{
   auto &search = *static_cast<BossSupplySearch *>(data);
   Bot &self = *search.bot;
   const sector_t *floor = subsector.msector->getFloorSector();
   if(!botMap->hasValidMid(subsector) || !floor ||
      floorWouldHurtAt(*self.pl, subsector.mid, floor))
      return false;

   const fixed_t floorHeight = subsector.msector->getFloorHeight();
   const Mobj *best = nullptr;
   int64_t bestDistance = std::numeric_limits<int64_t>::max();
   for(const Mobj *item : subsector.mobjlist)
   {
      if(!item || (search.requiredPickup && item != search.requiredPickup) ||
         !self.bossSupplyPickup(*item, search.seekHealth, search.seekWeapon))
         continue;

      const v2fixed_t position(*item);
      if(search.requiredPickup == nullptr && leveltime < self.m_combatSupplyFailedUntil &&
         position == self.m_combatSupplyFailedCoord)
         continue;
      if(floorHeight + self.pl->mo->height <= item->z || floorHeight >= item->z + item->height)
         continue;

      const int64_t distance = positionDistance(search.origin, position);
      if(distance > 1536 * FRACUNIT || distance >= bestDistance ||
         floorWouldHurtAt(*self.pl, position, floor))
         continue;
      bestDistance = distance;
      best = item;
   }
   if(!best || !self.checkDeadEndTrap(subsector))
      return false;

   end.kind = BotPathEnd::KindCoord;
   end.coord = v2fixed_t(*best);
   search.pickup = best;
   search.subsector = &subsector;
   return true;
}

bool Bot::bossSupplyRouteEdge(const BNeigh &edge, void *data)
{
   auto &search = *static_cast<BossSupplySearch *>(data);
   Bot &self = *search.bot;
   if(!edge.myss || !edge.otherss || !botMap->hasValidMid(*edge.myss) ||
      !botMap->hasValidMid(*edge.otherss))
      return false;

   const line_t *line = edge.line ? edge.line->specline : nullptr;
   const sector_t *floor = edge.otherss->msector->getFloorSector();
   return floor && (!line || !line->special) && !floorWouldHurtAt(*self.pl, edge.otherss->mid, floor) &&
          botMap->canPassNow(*edge.myss, *edge.otherss, self.pl->mo->height) &&
          botMap->canPassNow(*edge.otherss, *edge.myss, self.pl->mo->height) &&
          avoidIrreversibleDamageEntry(edge, search.bot);
}

void Bot::cancelCombatSupply(int retryDelay, bool blockedPickup)
{
   const Mobj *pickup = m_combatSupplyPickup;
   bool stillPresent = false;
   if(pickup && m_combatSupplySubsector)
      for(const Mobj *item : m_combatSupplySubsector->mobjlist)
         stillPresent |= item == pickup;

   if(pickup)
   {
      if(blockedPickup && stillPresent)
      {
         m_combatSupplyFailedCoord = v2fixed_t(*pickup);
         m_combatSupplyFailedUntil = leveltime + 20 * TICRATE;
      }

      // Keep the retained goal identity; the goal policy performs one safe
      // same-target replan after this temporary route is invalidated.
      m_hasPath = false;
      if(m_policyDestination)
         m_policyInterrupted = true;
   }

   m_combatSupplyPickup = nullptr;
   m_combatSupplySubsector = nullptr;
   m_combatSupplyWaypoint = {};
   m_combatSupplyForHealth = false;
   m_combatSupplyActive = false;
   m_combatSupplyUntil = 0;
   m_combatSupplyProgressAt = 0;

   if(retryDelay > 0)
      m_combatSupplyRetryAt = leveltime + retryDelay;
   else if(pickup)
      m_combatSupplyRetryAt = leveltime + (stillPresent ? 2 : 5) * TICRATE;
}

void Bot::updateCombatSupply()
{
   m_combatSupplyActive = false;
   if(!m_bossEncounter.active)
   {
      cancelCombatSupply();
      return;
   }

   const bool needHealth = pl->health < 80 || B_calcPlayerHealth(pl) < 100;
   const bool needWeapon = !hasUsefulBossWeapon();
   const bool unsafeToDetour = pl->health < 25 || m_floorEscapePath.last || m_floorTransit.goal ||
                               m_routeActionIntent || m_intoSwitch || m_policyReplan || m_floorResumeGoal ||
                               m_deepPromise.isActive() ||
                               isTakingFloorDamage(*pl, ss->msector->getFloorSector());
   if((!needHealth && !needWeapon) || unsafeToDetour)
   {
      if(m_combatSupplyPickup)
         cancelCombatSupply(2 * TICRATE);
      return;
   }

   if(m_combatSupplyPickup)
   {
      bool stillPresent = false;
      if(m_combatSupplySubsector)
         for(const Mobj *item : m_combatSupplySubsector->mobjlist)
            stillPresent |= item == m_combatSupplyPickup;
      if(!stillPresent)
      {
         cancelCombatSupply(5 * TICRATE);
         return;
      }

      const bool currentNeed = m_combatSupplyForHealth ? needHealth : needWeapon;
      if(!currentNeed || !bossSupplyPickup(*m_combatSupplyPickup,
                                           m_combatSupplyForHealth,
                                           !m_combatSupplyForHealth))
      {
         cancelCombatSupply(2 * TICRATE);
         return;
      }
      if((m_lastPosition - m_combatSupplyProgressOrigin).chebabs() >= 8 * FRACUNIT)
      {
         m_combatSupplyProgressOrigin = m_lastPosition;
         m_combatSupplyProgressAt = leveltime;
      }
      else if(leveltime - m_combatSupplyProgressAt >= 2 * TICRATE)
      {
         cancelCombatSupply(5 * TICRATE, true);
         return;
      }
      if(leveltime >= m_combatSupplyUntil)
      {
         cancelCombatSupply(5 * TICRATE, true);
         return;
      }
      if(!m_hasPath)
      {
         BossSupplySearch search;
         search.bot = this;
         search.origin = m_lastPosition;
         search.requiredPickup = m_combatSupplyPickup;
         search.seekHealth = m_combatSupplyForHealth;
         search.seekWeapon = !m_combatSupplyForHealth;
         BotPath supplyPath;
         LevelStateStack::SetKeyPlayer(pl);
         if(!m_finder.FindNextGoal(m_lastPosition, supplyPath, false, bossSupplyObjective, &search,
                                   bossSupplyRouteEdge, 512) || !search.pickup || !search.subsector)
         {
            cancelCombatSupply(5 * TICRATE, true);
            return;
         }
         m_path = std::move(supplyPath);
         m_hasPath = true;
         m_combatSupplySubsector = search.subsector;
      }
      m_combatSupplyActive = true;
      return;
   }

   if(leveltime < m_combatSupplyRetryAt)
      return;

   BossSupplySearch search;
   search.bot = this;
   search.origin = m_lastPosition;
   BotPath supplyPath;
   LevelStateStack::SetKeyPlayer(pl);
   bool found = false;
   if(needHealth)
   {
      search.seekHealth = true;
      found = m_finder.FindNextGoal(m_lastPosition, supplyPath, false, bossSupplyObjective, &search,
                                    bossSupplyRouteEdge, 512) && search.pickup && search.subsector;
   }
   if(!found && needWeapon)
   {
      search = BossSupplySearch{};
      search.bot = this;
      search.origin = m_lastPosition;
      search.seekWeapon = true;
      found = m_finder.FindNextGoal(m_lastPosition, supplyPath, false, bossSupplyObjective, &search,
                                    bossSupplyRouteEdge, 512) && search.pickup && search.subsector;
   }
   if(!found)
   {
      m_combatSupplyRetryAt = leveltime + 8 * TICRATE;
      return;
   }

   // Interrupt movement only. The original policy actor, secret, or goal
   // table remains available for a same-goal replan after resupply.
   if(m_policyDestination)
      m_policyInterrupted = true;
   m_path = std::move(supplyPath);
   m_hasPath = true;
   m_combatSupplyPickup = search.pickup;
   m_combatSupplySubsector = search.subsector;
   m_combatSupplyForHealth = search.seekHealth;
   m_combatSupplyUntil = leveltime + 8 * TICRATE;
   m_combatSupplyProgressAt = leveltime;
   m_combatSupplyProgressOrigin = m_lastPosition;
   m_combatSupplyRetryAt = 0;
   m_combatSupplyActive = true;
}

void Bot::moveTowardCombatSupply(angle_t commandAngle)
{
   const v2fixed_t toward = m_combatSupplyWaypoint - m_lastPosition;
   const fixed_t distance = toward.sqrtabs();
   if(distance <= 4 * FRACUNIT)
   {
      moveUnderPressure({}, commandAngle);
      return;
   }

   const fixed_t speed = emin(kCombatSpeed, distance);
   moveUnderPressure(toward.fixedmul(FixedDiv(speed, distance)), commandAngle, true);
}

bool Bot::policyObjectivesRemain() const
{
   if(m_goalPolicy == GoalPolicy::ExploreAndClear)
      return pl->killcount < totalkills || pl->itemcount < totalitems || pl->secretcount < totalsecret;
   return m_goalPolicy == GoalPolicy::HuntEnemies && pl->killcount < totalkills;
}


bool Bot::navigationRouteEdge(const BNeigh &edge, void *data)
{
   const Bot &self = *static_cast<const Bot *>(data);
   return (self.m_exitOnly || self.m_deepPromise.isActive() || !self.isRepeatedFailedFirstEdge(edge)) &&
          floorTransitRouteEdge(edge, data);
}

bool Bot::policyRouteEdge(const BNeigh &edge, void *data)
{
   const Bot &self = *static_cast<const Bot *>(data);
   return edge.otherss && botMap->hasValidMid(*edge.otherss) &&
          !floorWouldHurtAt(*self.pl, edge.otherss->mid, edge.otherss->msector->getFloorSector()) &&
          avoidIrreversibleDamageEntry(edge, data);
}

bool Bot::floorTransitRouteEdge(const BNeigh &edge, void *data)
{
   const Bot &bot = *static_cast<const Bot *>(data);
   const FloorTransit &transit = bot.m_floorTransit;
   if(!transit.poolValid || leveltime >= transit.landingGuardUntil)
      return true;
   const FloorTransitRouteGuard guard { bot.pl, bot.m_floorEscapeLastDry, transit.selectedAction,
      transit.waitFloor, transit.waitCeiling, transit.poolGroup, transit.poolDamage,
      transit.poolDamageMask, transit.poolLeakiness, transit.poolFlags,
      transit.landingGuardUntil, transit.damageTaken, transit.poolValid };
   return canTraverseAfterFloorLanding(edge, guard);
}

bool Bot::floorResumeRouteEdge(const BNeigh &edge, void *data)
{
   const auto &search = *static_cast<const FloorGoalSearch *>(data);
   return navigationRouteEdge(edge, search.bot);
}

bool Bot::policyObjective(const BSubsec &candidate, BotPathEnd &end, void *data)
{
   Bot &self = *static_cast<Bot *>(data);
   if(!self.policyObjectivesRemain() || !botMap->hasValidMid(candidate) ||
      self.m_policySkipped.count(&candidate))
      return false;

   const player_t &player = *self.pl;
   const sector_t *floor = candidate.msector->getFloorSector();
   if(floorWouldHurtAt(player, candidate.mid, floor))
      return false;

   const Mobj *selected = nullptr;
   const sector_t *secret = nullptr;
   v2fixed_t target = candidate.mid;
   const bool explore = self.m_goalPolicy == GoalPolicy::ExploreAndClear;
   const fixed_t height = candidate.msector->getFloorHeight();
   fixed_t bestDistance = D_MAXINT;
   for(const Mobj *actor : candidate.mobjlist)
   {
      const bool enemy = player.killcount < totalkills && B_countedEnemy(*actor);
      const bool item = explore && player.itemcount < totalitems && (actor->flags & MF_COUNTITEM) &&
                        (actor->flags & MF_SPECIAL) && self.checkItemType(actor);
      const bool key = hiInspectingAlternative && isHiKeyPickup(actor) && self.checkItemType(actor);
      if(!enemy && !item && !key) continue;
      if(hiInspectingAlternative && hiVisited(floor) && !key && (enemy || hiRouteRating(floor)<=hiProbeBaseline)) continue;
      if(height + player.mo->height <= actor->z || height >= actor->z + actor->height)
         continue;
      const v2fixed_t position(*actor);
      const auto distance = (position - v2fixed_t(*player.mo)).chebabs();
      if(distance >= bestDistance || &botMap->pointInSubsector(position) != &candidate ||
         floorWouldHurtAt(player, position, floor))
         continue;
      bestDistance = distance;
      selected = actor;
      target = position;
   }
   if(!selected)
   {
      if(!explore || player.secretcount >= totalsecret || !P_IsSecret(floor))
         return false;
      if(&self == &bots[consoleplayer] && failedOpeningSecret.modeled == floor &&
         !hasOpeningProgress(player) &&
         P_ExtremeSectorAtPoint(player.mo, surf_floor) == failedOpeningSecret.actual &&
         P_ExtremeSectorAtPoint(target.x, target.y, surf_floor) == failedOpeningSecret.actual)
         return false;
      secret = floor;
   }

   if(hiInspectingAlternative)
   {
      end.kind = BotPathEnd::KindCoord;
      end.coord = target;
      return true;
   }
   if(self.m_deepSearchMode == DeepNormal)
   {
      end.kind = BotPathEnd::KindCoord;
      end.coord = target;
      const bool sameObjective = self.m_policyDestination == &candidate &&
                                 self.m_policyActor == selected && self.m_policySecret == secret;
      if(!sameObjective)
      {
         self.clearPolicyObjective();
         self.m_policyDestination = &candidate;
         self.m_policyActor = selected;
         self.m_policySecret = secret;
         self.m_policyDeadline = leveltime + kPolicyPursuitTics;
         ++self.m_policyObjectiveEpoch;
         self.m_policyRecoverySource = nullptr;
         self.m_policyRecoveryWorldEpoch = self.repeatRecoveryWorldEpoch();
         self.m_policyRecoveryUsed = false;
         self.m_policyRouteSource = nullptr;
         self.m_policyRouteFirstHop = nullptr;
      }
   }
   return true;
}

bool Bot::retainedPolicyObjective(const BSubsec &candidate, BotPathEnd &end, void *data)
{
   const Bot &self = *static_cast<const Bot *>(data);
   return &candidate == self.m_policyDestination && self.policyObjectiveActive(end);
}

bool Bot::policyObjectiveActive(BotPathEnd &end) const
{
   if(!m_policyDestination || leveltime >= m_policyDeadline ||
      !botMap->hasValidMid(*m_policyDestination) || !policyObjectivesRemain())
      return false;

   if(m_policySecret)
   {
      if(m_goalPolicy != GoalPolicy::ExploreAndClear || pl->secretcount >= totalsecret ||
         !P_IsSecret(m_policySecret) ||
         floorWouldHurtAt(*pl, m_policyDestination->mid, m_policySecret))
         return false;
      end.kind = BotPathEnd::KindCoord;
      end.coord = m_policyDestination->mid;
      return true;
   }

   // Membership validates the pointer before reading an actor that could have
   // moved, died, or disappeared since the previous tic.
   for(const Mobj *actor : m_policyDestination->mobjlist)
   {
      if(actor != m_policyActor)
         continue;
      const bool enemy = pl->killcount < totalkills && B_countedEnemy(*actor);
      const bool item = m_goalPolicy == GoalPolicy::ExploreAndClear && pl->itemcount < totalitems &&
                        (actor->flags & MF_COUNTITEM) && (actor->flags & MF_SPECIAL) &&
                        checkItemType(actor);
      if(!enemy && !item && !(useHiPolicy(*this) && isHiKeyPickup(actor) && checkItemType(actor)))
         return false;
      const v2fixed_t position(*actor);
      if(&botMap->pointInSubsector(position) != m_policyDestination ||
         floorWouldHurtAt(*pl, position, m_policyDestination->msector->getFloorSector()))
         return false;
      end.kind = BotPathEnd::KindCoord;
      end.coord = position;
      return true;
   }
   return false;
}

bool Bot::policyObjectiveActive()
{
   if(m_combatSupplyActive)
      return true;
   if(!m_policyDestination)
      return false;
   if(m_path.end.kind == BotPathEnd::KindRecovery || m_deepPromise.isActive())
   {
      BotPathEnd current;
      return policyObjectiveActive(current);
   }
   if(m_path.last != m_policyDestination || m_path.end.kind != BotPathEnd::KindCoord)
      return false;
   BotPathEnd current;
   if(!policyObjectiveActive(current))
      return false;
   // An opening route reached its aim, but the floor under the player cannot
   // award the modeled secret. Suppress only that alias while on this floor.
   if(this == &bots[consoleplayer] && m_policySecret && ss == m_policyDestination &&
      (current.coord - v2fixed_t(*pl->mo)).chebabs() <= pl->mo->radius && !hasOpeningProgress(*pl))
   {
      const sector_t *actual = P_ExtremeSectorAtPoint(current.coord.x, current.coord.y, surf_floor);
      if(actual != m_policySecret && !P_IsSecret(actual) &&
         P_ExtremeSectorAtPoint(pl->mo, surf_floor) == actual && pl->mo->z == actual->srf.floor.height &&
         P_ExtremeSectorAtPoint(m_path.start.x, m_path.start.y, surf_floor) != actual)
      {
         failedOpeningSecret = {m_policySecret, actual};
         return false;
      }
   }
   m_path.end = current;
   return true;
}

void Bot::clearRetainedObjective()
{
   m_retainedObjective = {};
}

void Bot::captureRetainedObjective()
{
   if(!botMap || !pl || !pl->mo || !m_path.last || m_policyDeadline || m_policyDestination ||
      m_combatSupplyActive || m_deepPromise.isActive() ||
      m_path.end.kind == BotPathEnd::KindRecovery)
   {
      clearRetainedObjective();
      return;
   }

   RetainedObjective retained;
   retained.map = botMap;
   retained.mapNum = gamemap;
   retained.destination = m_path.last;
   retained.progressEpoch = m_navigationProgressEpoch;

   if(m_path.end.kind == BotPathEnd::KindWalkLine && m_path.end.walkLine &&
      goalTable.hasKey(BOT_WALKTRIG))
   {
      const line_t *line = m_path.end.walkLine;
      const v2fixed_t coord(*line->v1);
      if(goalTable.getV2Fixed(BOT_WALKTRIG, { D_MININT, D_MININT }) == coord)
      {
         const ExitGoal exit = exitGoal(EV_ActionForSpecialOrGen(line->special));
         retained.kind = RetainedObjective::WalkLine;
         retained.line = line;
         retained.coord = coord;
         retained.lineSpecial = line->special;
         retained.isExit = exit.announcement != nullptr;
         retained.exitStage = exit.stage;
         retained.exitModeValid = !retained.isExit || m_preferExit ||
                                  m_goalPolicy == GoalPolicy::ReachExit ||
                                  m_searchstage >= exit.stage;
      }
   }
   else if(m_path.end.kind == BotPathEnd::KindCoord)
   {
      const sector_t *floor = m_path.last->msector->getFloorSector();
      if(floor && (floor->damageflags & SDMG_EXITLEVEL) &&
         m_path.end.coord == m_path.last->mid && goalTable.hasKey(BOT_FLOORSECTOR))
      {
         const v2fixed_t tag{ static_cast<int>(floor - ::sectors), 0 };
         if(goalTable.getV2Fixed(BOT_FLOORSECTOR, { D_MININT, D_MININT }) == tag)
         {
            retained.kind = RetainedObjective::FloorExit;
            retained.coord = m_path.end.coord;
            retained.tag = tag;
            retained.isExit = true;
            retained.exitStage = SearchStage_ExitNormal;
            retained.exitModeValid = m_preferExit || m_goalPolicy == GoalPolicy::ReachExit ||
                                     m_searchstage >= SearchStage_ExitNormal;
         }
      }

      if(retained.kind == RetainedObjective::None && goalTable.hasKey(BOT_PICKUP) &&
         goalTable.getV2Fixed(BOT_PICKUP, { D_MININT, D_MININT }) == m_path.end.coord)
      {
         const fixed_t floorHeight = m_path.last->msector->getFloorHeight();
         const fixed_t playerHeight = pl->mo->height;
         for(const Mobj *item : m_path.last->mobjlist)
         {
            if(!item || !(item->flags & MF_SPECIAL) || !item->info ||
               v2fixed_t(*item) != m_path.end.coord ||
               floorHeight + playerHeight <= item->z || floorHeight >= item->z + item->height ||
               !checkItemType(item))
               continue;
            retained.kind = RetainedObjective::Pickup;
            retained.pickup = item;
            retained.pickupType = static_cast<int>(item->type);
            retained.pickupSprite = static_cast<int>(item->sprite);
            retained.coord = m_path.end.coord;
            break;
         }
      }
   }

   if(retained.kind == RetainedObjective::None)
   {
      clearRetainedObjective();
      return;
   }

   const bool sameGoal = m_retainedObjective.valid &&
      m_retainedObjective.map == retained.map && m_retainedObjective.mapNum == retained.mapNum &&
      m_retainedObjective.destination == retained.destination &&
      m_retainedObjective.kind == retained.kind &&
      (retained.kind == RetainedObjective::Pickup ?
         m_retainedObjective.pickup == retained.pickup :
       retained.kind == RetainedObjective::WalkLine ?
         m_retainedObjective.line == retained.line :
         m_retainedObjective.tag == retained.tag);
   if(sameGoal && m_retainedObjective.progressEpoch == m_navigationProgressEpoch)
      retained.failedReplans = m_retainedObjective.failedReplans;
   retained.valid = true;
   m_retainedObjective = retained;
}

bool Bot::retainedPickupLive()
{
   if(!m_retainedObjective.valid || m_retainedObjective.kind != RetainedObjective::Pickup ||
      !botMap || m_retainedObjective.map != botMap || m_retainedObjective.mapNum != gamemap ||
      !m_retainedObjective.destination || !botMap->hasValidMid(*m_retainedObjective.destination) ||
      !pl || !pl->mo || pl->health <= 0)
      return false;

   const Mobj *item = m_retainedObjective.pickup;
   if(!item || !m_retainedObjective.destination->mobjlist.count(item))
      return false;
   const fixed_t floorHeight = m_retainedObjective.destination->msector->getFloorHeight();
   const fixed_t playerHeight = pl->mo->height;
   return (item->flags & MF_SPECIAL) && item->info &&
          static_cast<int>(item->type) == m_retainedObjective.pickupType &&
          static_cast<int>(item->sprite) == m_retainedObjective.pickupSprite &&
          v2fixed_t(*item) == m_retainedObjective.coord &&
          floorHeight + playerHeight > item->z && floorHeight < item->z + item->height &&
          checkItemType(item);
}

void Bot::settleRetainedCompletionEvents()
{
   if(!m_retainedObjective.valid || !goalTable.getNumItems() || !goalEvents.getNumItems() ||
      !botMap || m_retainedObjective.map != botMap || m_retainedObjective.mapNum != gamemap)
      return;

   const char *key = nullptr;
   v2fixed_t value = {};
   switch(m_retainedObjective.kind)
   {
      case RetainedObjective::Pickup:
         key = BOT_PICKUP;
         value = m_retainedObjective.coord;
         break;
      case RetainedObjective::WalkLine:
         key = BOT_WALKTRIG;
         value = m_retainedObjective.coord;
         break;
      case RetainedObjective::FloorExit:
         key = BOT_FLOORSECTOR;
         value = m_retainedObjective.tag;
         break;
      default:
         return;
   }

   if(goalTable.hasKey(key) && goalTable.getV2Fixed(key, { D_MININT, D_MININT }) == value &&
      goalEvents.hasKey(key) && goalAchieved())
      clearRetainedObjective();
}

bool Bot::retainedObjectiveActive()
{
   if(!m_retainedObjective.valid || !botMap || m_retainedObjective.map != botMap ||
      m_retainedObjective.mapNum != gamemap || !m_retainedObjective.destination ||
      !botMap->hasValidMid(*m_retainedObjective.destination) || !pl || !pl->mo ||
      pl->health <= 0 || m_policyDestination || m_policyDeadline || m_combatSupplyActive ||
      m_deepPromise.isActive())
      return false;

   if(m_retainedObjective.progressEpoch != m_navigationProgressEpoch)
   {
      m_retainedObjective.progressEpoch = m_navigationProgressEpoch;
      m_retainedObjective.failedReplans = 0;
   }

   switch(m_retainedObjective.kind)
   {
      case RetainedObjective::Pickup:
         return retainedPickupLive();

      case RetainedObjective::WalkLine:
      {
         const line_t *line = m_retainedObjective.line;
         if(!line || (m_plannedWalkTrigger == line && m_acceptedWalkTrigger == line))
            return false;
         bool registered = m_retainedObjective.destination->linelist.count(line) != 0;
         if(!registered)
            for(const BNeigh &edge : m_retainedObjective.destination->neighs)
               if(edge.line && edge.line->specline == line)
               {
                  registered = true;
                  break;
               }
         if(!registered || line->special != m_retainedObjective.lineSpecial ||
            v2fixed_t(*line->v1) != m_retainedObjective.coord)
            return false;
         const ExitGoal exit = exitGoal(EV_ActionForSpecialOrGen(line->special));
         if((exit.announcement != nullptr) != m_retainedObjective.isExit ||
            exit.stage != m_retainedObjective.exitStage || EV_IsNonPlayerSpecial(*line) ||
            (!m_retainedObjective.isExit && EV_IsTeleportationSpecial(*line)) ||
            (m_retainedObjective.isExit && !m_retainedObjective.exitModeValid))
            return false;
         bool walkoverReachable = false;
         for(const BNeigh &edge : m_retainedObjective.destination->neighs)
            if(edge.line && edge.line->specline == line && edge.myss && edge.otherss &&
               botMap->canPass(*edge.myss, *edge.otherss, pl->mo->height))
            {
               walkoverReachable = true;
               break;
            }
         const auto lineEntry = m_retainedObjective.destination->linelist.find(line);
         if(!walkoverReachable && lineEntry != m_retainedObjective.destination->linelist.end())
         {
            if(EV_IsSwitchSpecial(*line) && !B_checkSwitchReach(lineEntry->second, *line))
               return false;
            if(EV_IsGunSpecial(*line))
            {
               const v2fixed_t margin{ FRACUNIT, FRACUNIT };
               if(!checkGunSwitchReach(lineEntry->second, *line) ||
                  !checkGunSwitchReach(lineEntry->second - margin, *line) ||
                  !checkGunSwitchReach(lineEntry->second + margin, *line))
                  return false;
            }
         }
         else if(!walkoverReachable)
            return false;
         if(m_retainedObjective.isExit)
            return true;
         LevelStateStack::SetKeyPlayer(pl);
         return static_cast<bool>(LevelStateStack::Peek(*line, *pl, nullptr));
      }

      case RetainedObjective::FloorExit:
      {
         const sector_t *floor = m_retainedObjective.destination->msector->getFloorSector();
         if(!floor || !(floor->damageflags & SDMG_EXITLEVEL))
            return false;
         const v2fixed_t tag{ static_cast<int>(floor - ::sectors), 0 };
         return tag == m_retainedObjective.tag && m_retainedObjective.isExit &&
                m_retainedObjective.exitModeValid &&
                m_retainedObjective.exitStage == SearchStage_ExitNormal;
      }

      default:
         return false;
   }
}

bool Bot::retainedOrdinaryObjective(const BSubsec &candidate, BotPathEnd &end, void *data)
{
   Bot &self = *static_cast<Bot *>(data);
   if(&candidate != self.m_retainedObjective.destination || !self.retainedObjectiveActive())
      return false;

   if(self.m_retainedObjective.kind == RetainedObjective::WalkLine)
   {
      end.kind = BotPathEnd::KindWalkLine;
      end.walkLine = self.m_retainedObjective.line;
   }
   else
   {
      end.kind = BotPathEnd::KindCoord;
      end.coord = self.m_retainedObjective.coord;
   }
   return true;
}

bool Bot::restoreRetainedObjective()
{
   settleRetainedCompletionEvents();
   if(!m_retainedObjective.valid)
      return false;
   if(!retainedObjectiveActive() || m_path.last != m_retainedObjective.destination)
      return false;

   if(m_retainedObjective.kind == RetainedObjective::WalkLine)
   {
      if(m_path.end.kind != BotPathEnd::KindWalkLine ||
         m_path.end.walkLine != m_retainedObjective.line)
         return false;
   }
   else if(m_path.end.kind != BotPathEnd::KindCoord ||
           m_path.end.coord != m_retainedObjective.coord)
      return false;

   B_EmptyTableAndDelete(goalTable);
   B_EmptyTableAndDelete(goalEvents);
   if(m_retainedObjective.kind == RetainedObjective::Pickup)
      goalTable.setV2Fixed(BOT_PICKUP, m_retainedObjective.coord);
   else if(m_retainedObjective.kind == RetainedObjective::WalkLine)
   {
      goalTable.setV2Fixed(BOT_WALKTRIG, m_retainedObjective.coord);
      m_plannedWalkTrigger = m_retainedObjective.line;
      m_acceptedWalkTrigger = nullptr;
      m_plannedWalkTriggerCoord = m_retainedObjective.coord;
      m_plannedWalkTriggerIsExit = m_retainedObjective.isExit;
   }
   else
      goalTable.setV2Fixed(BOT_FLOORSECTOR, m_retainedObjective.tag);
   return true;
}

void Bot::trackPolicyInterruption(bool interrupted)
{
   if(!m_policyDestination)
      return;

   if(interrupted)
   {
      m_policyInterrupted = true;
      if(m_policyInterruptionTics < kPolicyInterruptionTics)
      {
         ++m_policyInterruptionTics;
         ++m_policyDeadline;
      }
      return;
   }

   if(m_policyInterrupted && m_hasPath && m_path.last == m_policyDestination &&
      m_path.end.kind == BotPathEnd::KindCoord)
      m_policyInterrupted = false;
}

//
// Bot::doNonCombatAI
//
// Does whatever needs to be done when not fighting
//
void Bot::doNonCombatAI()
{
    if(m_policyReplan && !m_floorEscapePath.last && !m_routeActionIntent && !m_intoSwitch)
    {
       settleRetainedCompletionEvents();
       m_policyReplan = false;
       m_policyRetryAt = m_exitRetryAt = 0;
       m_goalRetrySS = nullptr;
       m_searchstage = SearchStage_Normal;
       m_preferExit = false;
       m_floorResumeGoal = false;
       if(!m_deepPromise.pending)
          m_deepPromise.clear();
       m_pendingAnnouncement = nullptr;
       m_goalExitReason = "Level exit";
       m_policySkipped.clear();
       clearRetainedObjective();
       clearPolicyObjective();
       B_EmptyTableAndDelete(goalTable);
       B_EmptyTableAndDelete(goalEvents);
       resetFloorTransitRoute();
       if(m_hasPath && m_path.end.kind != BotPathEnd::KindRecovery)
          m_hasPath = false;
    }
    if(m_hasPath && m_policyDeadline && !m_combatSupplyActive && !m_deepPromise.isActive() &&
       !m_routeActionIntent && !m_intoSwitch && !m_floorEscapePath.last && !policyObjectiveActive())
    {
       if(leveltime >= m_policyDeadline)
          m_policySkipped.insert(m_policyDestination);
       clearPolicyObjective();
       m_hasPath = false;
       m_goalRetrySS = nullptr;
       resetFloorTransitRoute();
    }
    m_intoSwitch = false;
    m_routeActionIntent = false;
    m_routeWaitFloor = nullptr;
    m_routeWaitHeight = 0;
    m_routeWaitTimer = -1;
    m_routePlatStatus = -1;
    m_routeWaitCeiling = nullptr;
    m_routeWaitCeilingHeight = 0;
    m_routeDoorTimer = -1;
    m_routeDoorDirection = 0;
    if(m_hasPath && m_path.end.kind == BotPathEnd::KindRecovery &&
       (leveltime >= wallpaperNudgeDeadline || pl->damagecount))
        m_hasPath = false;

    if (!m_hasPath)
    {
        if(m_policyDestination)
           m_policyInterrupted = true;
        // Let doCommand close a failed supply detour before replacing its route.
        if(m_combatSupplyActive)
           return;
        if(m_floorEscapePath.last)
           return;
        LevelStateStack::SetKeyPlayer(pl);
        const bool delaySearch = m_goalRetrySS == ss && leveltime < m_goalRetryAt;
        const v2fixed_t origin(*pl->mo);
        // An ordinary trigger or a lost path can reset the search stage. Once we
        // are ready to leave, keep looking for the exit across those replans.
        m_preferExit |= m_searchstage >= SearchStage_ExitNormal;
        bool found = false;
        const unsigned oldWorldEpoch = m_policyRecoveryWorldEpoch;
        refreshRepeatRecovery();
        const unsigned worldEpoch = repeatRecoveryWorldEpoch();
        const bool worldChanged = worldEpoch != oldWorldEpoch;
        m_policyRecoveryWorldEpoch = worldEpoch;
        if(worldChanged)
        {
           m_policyRecoveryUsed = false;
           m_policyRecoverySource = nullptr;
           m_policySkipped.clear();
        }
        if(m_policyDestination && m_policyInterrupted && !m_deepPromise.isActive())
        {
           if(delaySearch)
              return;

           const BSubsec *destination = m_policyDestination;
           BotPathEnd retained;
           if(leveltime >= m_policyDeadline || !policyObjectiveActive(retained))
           {
              if(leveltime >= m_policyDeadline)
                 m_policySkipped.insert(destination);
              clearPolicyObjective();
           }
           else if(pl->health < 30 ||
                   (m_policyRecoveryUsed && m_policyRecoverySource == ss && !worldChanged))
           {
              m_policySkipped.insert(destination);
              clearPolicyObjective();
           }
           else
           {
              if(m_lastCombatTic >= 0 && leveltime - m_lastCombatTic < 2 * TICRATE)
                 return;
              m_policyRecoveryUsed = true;
              m_policyRecoverySource = ss;
              m_policyRecoveryVetoSource = m_policyRouteSource;
              m_policyRecoveryVetoFirstHop = m_policyRouteFirstHop;
              m_policyRecoveryAllowSameApproach = worldChanged;
              found = m_finder.FindNextGoal(origin, m_path, false, retainedPolicyObjective, this,
                                            repeatRecoveryRouteEdge);
              m_policyRecoveryVetoSource = nullptr;
              m_policyRecoveryVetoFirstHop = nullptr;
              m_policyRecoveryAllowSameApproach = false;
              if(found && m_path.last != destination)
                 found = false;
              if(found)
              {
                 const BNeigh *firstEdge = m_path.inv.isEmpty() ? nullptr : m_path.inv.back();
                 fprintf(stderr, "DoomScape: policy-goal replan epoch=%u destination=%d source=%d "
                                 "first-hop=%d world=%u\n",
                         m_policyObjectiveEpoch,
                         static_cast<int>(destination - &botMap->ssectors[0]),
                         static_cast<int>(ss - &botMap->ssectors[0]),
                         firstEdge ? static_cast<int>(firstEdge->otherss - &botMap->ssectors[0]) : -1,
                         worldEpoch);
              }
              if(!found && m_floorResumeGoal && m_policyRouteSource != ss)
              {
                 BotPathEnd floorResume;
                 if(policyObjectiveActive(floorResume))
                 {
                    FloorGoalSearch resume { destination, floorResume, this };
                    found = m_finder.FindNextGoal(origin, m_path, m_deepPromise.isUrgent(),
                                                  resumeFloorGoal, &resume, floorResumeRouteEdge);
                 }
              }
              if(!found)
              {
                 m_policySkipped.insert(destination);
                 clearPolicyObjective();
                 resetFloorTransitRoute();
              }
              else
                 m_floorResumeGoal = false;
           }
        }
        if(!found && m_floorResumeGoal)
        {
           const BSubsec *resumeTarget = m_path.last;
           BotPathEnd resumeEnd = m_path.end;
           bool stillValid = resumeTarget && botMap->hasValidMid(*resumeTarget);
           if(m_policyDeadline)
           {
              stillValid = stillValid && policyObjectiveActive();
              resumeEnd = m_path.end;
           }
           else if(m_deepPromise.isActive())
              stillValid = stillValid && m_deepPromise.sss.count(resumeTarget);
           else
           {
              bool registered = false;
              if(resumeTarget && resumeEnd.kind == BotPathEnd::KindWalkLine && resumeEnd.walkLine &&
                 goalTable.hasKey(BOT_WALKTRIG) &&
                 goalTable.getV2Fixed(BOT_WALKTRIG, { D_MININT, D_MININT }) ==
                    v2fixed_t(*resumeEnd.walkLine->v1))
              {
                 registered = resumeTarget->linelist.count(resumeEnd.walkLine) != 0;
                 if(!registered)
                    for(const BNeigh &edge : resumeTarget->neighs)
                       if(edge.line && edge.line->specline == resumeEnd.walkLine)
                       {
                          registered = true;
                          break;
                       }
              }
              else if(resumeTarget && resumeEnd.kind == BotPathEnd::KindCoord)
              {
                 registered = goalTable.hasKey(BOT_PICKUP) &&
                              goalTable.getV2Fixed(BOT_PICKUP, { D_MININT, D_MININT }) == resumeEnd.coord;
                 if(registered)
                 {
                    bool itemStillThere = false;
                    for(const Mobj *item : resumeTarget->mobjlist)
                       if(item && (item->flags & MF_SPECIAL) && v2fixed_t(*item) == resumeEnd.coord)
                       {
                          itemStillThere = true;
                          break;
                       }
                    registered = itemStillThere;
                 }
                 const sector_t *goalFloor = resumeTarget ? resumeTarget->msector->getFloorSector() : nullptr;
                 if(goalFloor && (goalFloor->damageflags & SDMG_EXITLEVEL) &&
                    goalTable.hasKey(BOT_FLOORSECTOR))
                 {
                    const v2fixed_t exitTag{ static_cast<int>(goalFloor - ::sectors), 0 };
                    registered |= goalTable.getV2Fixed(BOT_FLOORSECTOR, { D_MININT, D_MININT }) == exitTag;
                 }
              }
              stillValid = stillValid && registered && !goalAchieved();
           }

           if(stillValid)
           {
              FloorGoalSearch resume { resumeTarget, resumeEnd, this };
              found = m_finder.FindNextGoal(origin, m_path, m_deepPromise.isUrgent(),
                                            resumeFloorGoal, &resume, floorResumeRouteEdge);
              if(found)
                 B_Log("Resume floor objective goal=%d", eindex(resumeTarget - &botMap->ssectors[0]));
           }
           if(!found)
           {
              B_Log("Discard floor objective; no longer reachable");
              resetFloorTransitRoute();
              clearPolicyObjective();
              if(m_deepPromise.isActive() && !m_deepPromise.pending &&
                 (!resumeTarget || !m_deepPromise.sss.count(resumeTarget)))
                 m_deepPromise.clear();
           }
           m_floorResumeGoal = false;
        }
        if(m_retainedObjective.valid && !found)
        {
           settleRetainedCompletionEvents();
        }
        if(m_retainedObjective.valid && !found)
        {
           if(!retainedObjectiveActive())
              clearRetainedObjective();
           else if(m_retainedObjective.failedReplans >= kRetainedGoalFailedReplans)
           {
              // Release a persistently blocked live goal to the ordinary
              // selector. The saturated count follows same-goal route picks.
              m_goalRetrySS = nullptr;
              m_goalRetryAt = 0;
           }
           else
           {
              if(delaySearch)
                 return;
              LevelStateStack::SetKeyPlayer(pl);
              found = m_finder.FindNextGoal(origin, m_path, false, retainedOrdinaryObjective,
                                            this, navigationRouteEdge);
              if(found && !restoreRetainedObjective())
                 found = false;
              if(!found && m_retainedObjective.valid)
              {
                 ++m_retainedObjective.failedReplans;
                 if(m_retainedObjective.failedReplans >= kRetainedGoalFailedReplans)
                 {
                    m_goalRetrySS = nullptr;
                    m_goalRetryAt = 0;
                 }
                 else
                 {
                    // Reuse the existing short no-path retry cadence.
                    m_goalRetrySS = ss;
                    m_goalRetryAt = leveltime + 4;
                    return;
                 }
              }
           }
        }
        if(useHiPolicy(*this))
        {
           auto &q=hiSpecialRoute;

           if(!found && !delaySearch && !m_deepPromise.isActive() && !m_policyDeadline &&
              !m_floorResumeGoal && !m_retainedObjective.valid && !m_preferExit && !m_exitOnly &&
              m_searchstage==SearchStage_Normal && !m_recentDamage && !hiKeys && !pl->secretcount &&
              (m_lastCombatTic<0 || leveltime-m_lastCombatTic>=8) && leveltime>=hiArmor.probe)
           {
              if(hiArmor.lift && hiArmor.armorTries<4 && pl->armorpoints<25 &&
                 pl->health>=20 && leveltime>kHiArmorOpeningTics && hiTriggerDistance(hiArmor.lift,origin)<720 &&
                 !hiVisited(hiArmor.deck))
              {
                 bool low=hiArmor.deck->srf.floor.height<=hiArmor.lift->frontsector->srf.floor.height+24*FRACUNIT;
                 HiRouteSearch req{this,low?hiArmor.deck:nullptr,low?nullptr:hiArmor.lift,nullptr};
                 hiArmor.probe=leveltime+TICRATE;
                 ++hiArmor.armorTries;
                 found=m_finder.FindNextGoal(origin,m_path,false,hiRouteGoal,&req,
                    [](const BNeigh &e,void *v){
                       auto b=static_cast<HiRouteSearch*>(v)->bot;
                       return Bot::navigationRouteEdge(e,b) && Bot::policyRouteEdge(e,b);
                    });
                 if(found)
                 {
                    B_EmptyTableAndDelete(goalTable);
                    B_EmptyTableAndDelete(goalEvents);
                    q.target=m_path.last;
                    q.destination=req.dest;
                    q.action=req.hit;
                    q.until=leveltime+12*TICRATE;
                    if(req.hit)
                    {
                       m_plannedWalkTrigger=req.hit;
                       m_acceptedWalkTrigger=nullptr;
                       m_plannedWalkTriggerCoord=v2fixed_t(*req.hit->v1);
                       m_plannedWalkTriggerIsExit=false;
                       goalTable.setV2Fixed(BOT_WALKTRIG,m_plannedWalkTriggerCoord);
                    }
                 }
              }
           }

           const bool allSecrets=totalsecret>0 && pl->secretcount>=totalsecret;
           if(allSecrets && !found && !delaySearch && !m_deepPromise.isActive() &&
              !m_policyDeadline && !m_floorResumeGoal && !m_retainedObjective.valid &&
              leveltime>=hiSecrets.reexit)
           {
              hiSecrets.reexit=leveltime+TICRATE;
              unsigned old=m_searchstage;
              m_searchstage=SearchStage_NUM;
              m_exitOnly=true;
              found=m_finder.FindNextGoal(origin,m_path,false,objOfInterest,this,navigationRouteEdge);
              m_exitOnly=false;
              if(!found) m_searchstage=old;
           }
           // After a confirmed remote raise, look up unclaimed secret doors and
           // missing access cards before committing to the exit branch.
           const bool early = q.gate && !q.raise->special && pl->secretcount >= 4;
           const bool late = hiSecrets.until > leveltime;
           if(!found && !delaySearch && !m_deepPromise.isActive() && !m_policyDeadline &&
              !m_floorResumeGoal && !m_retainedObjective.valid && !allSecrets && (early||late) &&
              leveltime>=hiSecrets.retry && hiSecrets.attempts<16 && !m_recentDamage && pl->health>=30 &&
              (m_lastCombatTic<0 || leveltime-m_lastCombatTic>=8))
           {
              bool missingDoor=hiSecrets.manual && P_IsSecret(hiSecrets.manual);
              bool other=false;
              for(int i=0;i<numsectors;i++)
                 if(&sectors[i]!=q.gate && &sectors[i]!=q.lift && P_IsSecret(&sectors[i]))other=true;
              bool accessReady=true;
              if(missingDoor && !late)
              {
                 for(int i=0;i<numsectors && accessReady;i++)
                    for(const Mobj *item=sectors[i].thinglist;item;item=item->snext)
                    {
                       if(!isHiKeyPickup(item) || !checkItemType(item)) continue;
                       if((v2fixed_t(*item)-origin).chebabs()/FRACUNIT>8192) accessReady=false;
                    }
              }
              if((missingDoor || other) && accessReady)
              {
                 ++hiSecrets.attempts;
                 hiSecrets.retry=leveltime+TICRATE*3;
                 struct Seek {
                    Bot *bot;
                    int mode;
                    const Mobj *actor;
                    const sector_t *secret;
                    const line_t *line;
                 } search{this,0};
                 auto goal=[](const BSubsec &c,BotPathEnd &end,void *v){
                    auto &s=*static_cast<Seek*>(v);
                    if(!botMap->hasValidMid(c)) return false;
                    const auto &player=*s.bot->pl;
                    const sector_t *floor=R_PointInSubsector(c.mid.x,c.mid.y)->sector;
                    if(floorWouldHurtAt(player,c.mid,floor)) return false;
                    if(s.mode==0)
                    {
                       if(floor!=hiSecrets.manual || !P_IsSecret(floor) || floor->isShut()) return false;
                       s.secret=floor;
                    }
                    else if(s.mode==1)
                    {
                       for(auto &entry:c.linelist)
                       {
                          const auto &l=*entry.first;
                          if(l.backsector!=hiSecrets.manual || !l.special || !EV_IsSwitchSpecial(l) ||
                             !B_checkSwitchReach(entry.second,l) || !hiSecrets.manual->isShut()) continue;
                          s.line=&l;
                          end.kind=BotPathEnd::KindWalkLine;
                          end.walkLine=s.line;
                          return true;
                       }
                       return false;
                    }
                    else if(s.mode==2)
                    {
                       for(const Mobj *actor:c.mobjlist)
                       {
                          if(!isHiKeyPickup(actor) || !s.bot->checkItemType(actor)) continue;
                          const v2fixed_t a(*actor);
                          if(&botMap->pointInSubsector(a)!=&c ||
                             floorWouldHurtAt(player,a,floor)) continue;
                          s.actor=actor;
                          end.kind=BotPathEnd::KindCoord;
                          end.coord=a;
                          return true;
                       }
                       return false;
                    }
                    else
                    {
                       if(floor==hiSpecialRoute.gate || floor==hiSpecialRoute.lift || !P_IsSecret(floor) ||
                          floor->isShut()) return false;
                       s.secret=floor;
                    }
                    end.kind=BotPathEnd::KindCoord;
                    end.coord=c.mid;
                    return true;
                 };
                 for(int m=missingDoor ? 0:3;m<=3&&!found;++m)
                 {
                    search.mode=m;
                    found=m_finder.FindNextGoal(origin,m_path,false,goal,&search,
                       [](const BNeigh &edge,void *v){
                          Bot *bot=static_cast<Seek*>(v)->bot;
                          return Bot::navigationRouteEdge(edge,bot) && Bot::policyRouteEdge(edge,bot);
                       });
                 }
                 if(found)
                 {
                    B_EmptyTableAndDelete(goalTable);
                    B_EmptyTableAndDelete(goalEvents);
                    if(search.line)
                    {
                       m_plannedWalkTrigger=search.line;
                       m_acceptedWalkTrigger=nullptr;
                       m_plannedWalkTriggerCoord=v2fixed_t(*search.line->v1);
                       m_plannedWalkTriggerIsExit=false;
                       goalTable.setV2Fixed(BOT_WALKTRIG,m_plannedWalkTriggerCoord);
                       q.action=search.line;
                       q.target=m_path.last;
                       q.destination=nullptr;
                       hiSecrets.retry=leveltime+TICRATE;
                    }
                    else
                    {
                       clearPolicyObjective();
                       m_policyDestination=m_path.last;
                       m_policyActor=search.actor;
                       m_policySecret=search.secret;
                       m_policyDeadline=leveltime+35*TICRATE;
                       hiSecrets.objectiveEpoch = ++m_policyObjectiveEpoch;
                       m_policyRecoveryWorldEpoch=repeatRecoveryWorldEpoch();
                    }
                 }
              }
           }
           if(!found && !delaySearch && !m_deepPromise.isActive() &&
              !m_policyDeadline && !m_retainedObjective.valid && !m_floorResumeGoal &&
              !m_recentDamage && (m_lastCombatTic<0 || leveltime-m_lastCombatTic>=10) &&
              leveltime>=q.next && pl->health>=35 && !m_exitOnly)
           {
              HiRouteSearch request{this,nullptr,nullptr,nullptr};
              int stage=0;
              if(q.gate && P_IsSecret(q.gate))
              {
                 if(q.raise->special && hiTriggerDistance(q.raise,origin)<1400 &&
                    (pl->health>=65 || pl->armorpoints>=30) &&
                    (hiKeys || pl->itemcount>=20 || hiTriggerDistance(q.raise,origin)<500))
                 {request.line=q.raise;stage=1;}
                 else if(!q.raise->special && q.approach->srf.floor.height+24*FRACUNIT>=q.gate->srf.floor.height)
                 {
                    if(q.cross->special) {request.line=q.cross;stage=2;}
                    else {request.dest=q.gate;stage=3;}
                 }
              }
              if(!stage && q.lift && P_IsSecret(q.lift))
              {
                 if(q.lift->srf.floor.height<=q.call->frontsector->srf.floor.height+24*FRACUNIT &&
                    hiTriggerDistance(q.call,origin)<512)
                 {request.dest=q.lift;stage=5;}
                 else if(hiTriggerDistance(q.call,origin)<1250 && (!q.gate || !P_IsSecret(q.gate)))
                 {request.line=q.call;stage=4;}
              }
              if(stage && (stage!=q.stage || q.attempts<8))
              {
                 if(stage!=q.stage) {q.attempts=0;q.stage=stage;}
                 q.attempts++;
                 q.next=leveltime+2*TICRATE;
                 found=m_finder.FindNextGoal(origin,m_path,false,hiRouteGoal,&request,
                    [](const BNeigh &edge,void *v){
                       auto &r=*static_cast<HiRouteSearch *>(v);
                       return Bot::navigationRouteEdge(edge,r.bot) && Bot::avoidIrreversibleDamageEntry(edge,r.bot);
                    });
                 if(found)
                 {
                    B_EmptyTableAndDelete(goalTable);
                    B_EmptyTableAndDelete(goalEvents);
                    q.target=m_path.last;
                    q.destination=request.dest;
                    q.action=request.hit;
                    q.until=leveltime+25*TICRATE;
                    if(request.hit)
                    {
                       m_plannedWalkTrigger=request.hit;
                       m_acceptedWalkTrigger=nullptr;
                       m_plannedWalkTriggerCoord=v2fixed_t(*request.hit->v1);
                       m_plannedWalkTriggerIsExit=false;
                       goalTable.setV2Fixed(BOT_WALKTRIG,m_plannedWalkTriggerCoord);
                    }
                 }
                 else q.next=leveltime+4*TICRATE;
              }
           }
        }
        // A confirmed switch promise and a retained floor objective must be
        // allowed to finish before choosing a new destination.
        if(!found && !delaySearch && !m_deepPromise.isActive() &&
           leveltime >= m_policyRetryAt && policyObjectivesRemain() && pl->health >= 30)
        {
           m_policyRetryAt = leveltime + TICRATE;
           found = m_finder.FindNextGoal(origin, m_path, false, policyObjective, this, policyRouteEdge);
           if(useHiPolicy(*this) && found && m_policyActor && B_countedEnemy(*m_policyActor) &&
              !m_exitOnly && !m_preferExit && m_searchstage==SearchStage_Normal &&
              !m_recentDamage && (m_lastCombatTic<0 || leveltime-m_lastCombatTic>=8) &&
              !P_CheckSight(pl->mo,const_cast<Mobj *>(m_policyActor)))
           {
              const auto *oldFloor=m_path.last->msector->getFloorSector();
              // Keep HI's bounded second search. It updates the shared pathfinder
              // even when the original route wins. Dropping it changed replay paths.
              hiProbeSource = pl->mo->subsector->sector - ::sectors;
              hiProbeKeys = hiKeys;
              hiProbeBaseline = hiRouteRating(oldFloor);
              hiInspectingAlternative=true;
              BotPath alternative;
              m_finder.FindNextGoal(origin,alternative,false,policyObjective,this,policyRouteEdge,512);
              hiInspectingAlternative=false;
           }
        }
        if(!found && !delaySearch && (m_preferExit || m_goalPolicy == GoalPolicy::ReachExit) &&
           !m_deepPromise.isActive() && leveltime >= m_exitRetryAt)
        {
           const unsigned stage = m_searchstage;
           m_searchstage = emax(stage, static_cast<unsigned>(SearchStage_ExitNormal));
           m_exitOnly = true;
           found = m_finder.FindNextGoal(origin, m_path, false, objOfInterest, this, navigationRouteEdge);
           m_exitOnly = false;
           if(!found)
           {
              // Fall back to ordinary goals, including switches needed to open
              // the route, before repeating a failed exit search.
              m_searchstage = stage;
              m_exitRetryAt = leveltime + TICRATE;
           }
        }
        if(!found && !delaySearch)
           found = m_finder.FindNextGoal(origin, m_path, m_deepPromise.isUrgent(),
                                         objOfInterest, this, navigationRouteEdge);
        if(found && hasIrreversibleDamageEntry(m_path, *pl))
        {
           bool recoverableAction = false;
           if(m_path.end.kind == BotPathEnd::KindWalkLine && m_path.end.walkLine &&
              goalTable.hasKey(BOT_WALKTRIG))
           {
              const line_t &line = *m_path.end.walkLine;
              recoverableAction = goalTable.getV2Fixed(BOT_WALKTRIG, { D_MININT, D_MININT }) ==
                                  v2fixed_t(*line.v1);
           }
           if(m_path.end.kind == BotPathEnd::KindCoord && m_path.last &&
              goalTable.hasKey(BOT_FLOORSECTOR))
           {
              const sector_t *goalFloor = m_path.last->msector->getFloorSector();
              const v2fixed_t tag{ static_cast<int>(goalFloor - ::sectors), 0 };
              recoverableAction |= (goalFloor->damageflags & SDMG_EXITLEVEL) &&
                                   goalTable.getV2Fixed(BOT_FLOORSECTOR, { D_MININT, D_MININT }) == tag;
           }
           if(!recoverableAction)
           {
              B_Log("Avoid irreversible damaging route; search for safe objective");
              settleRetainedCompletionEvents();
              B_EmptyTableAndDelete(goalTable);
              B_EmptyTableAndDelete(goalEvents);
              clearPolicyObjective();
              found = m_finder.FindNextGoal(origin, m_path, m_deepPromise.isUrgent(),
                                            objOfInterest, this, avoidIrreversibleDamageEntry);
           }
        }
        if(!found)
        {
           if(!delaySearch)
           {
              // Other-bot goals are ignored only after SearchStage_NUM. Allow that search
              // and the earlier widening stages immediately before pacing full retries.
              if(m_deepPromise.pending)
              {
                 m_goalRetrySS = ss;
                 m_goalRetryAt = leveltime + TICRATE;
              }
              else
              {
                 m_goalRetrySS = m_searchstage > SearchStage_NUM && !m_deepPromise.isActive() ? ss : nullptr;
                 m_goalRetryAt = leveltime + 4;
              }
           }
            ++m_searchstage;
           if(m_searchstage >= SearchStage_NUM && m_deepPromise.isActive() &&
              !m_deepPromise.pending)
           {
              m_deepPromise.clear();
              B_Log("Lose promise");
           }
            cmd->sidemove += random.range(-pl->pclass->sidemove[0], pl->pclass->sidemove[0]);
            cmd->forwardmove += random.range(-pl->pclass->forwardmove[0], pl->pclass->forwardmove[0]);
           if(m_searchstage > DUNNO_CONCESSION_SEC * TICRATE &&
              shouldChat(IDLE_CHAT_INTERVAL_SEC, m_lastDunnoMessage))
           {
              m_lastDunnoMessage = gametic;
              HU_Say(pl, "Dunno where to go now...");
           }
            return;
        }
        if(m_policyDeadline && !m_combatSupplyActive)
        {
           B_EmptyTableAndDelete(goalTable);
           B_EmptyTableAndDelete(goalEvents);
           if(!m_deepPromise.pending)
              m_deepPromise.clear();
        }
        const bool lineExit = m_path.end.kind == BotPathEnd::KindWalkLine &&
           exitGoal(EV_ActionForSpecialOrGen(m_path.end.walkLine->special)).announcement;
        const bool floorExit = m_path.end.kind == BotPathEnd::KindCoord && m_path.last &&
           goalTable.hasKey(BOT_FLOORSECTOR) &&
           (m_path.last->msector->getFloorSector()->damageflags & SDMG_EXITLEVEL);
        if(lineExit || floorExit)
        {
           if(m_goalPolicy == GoalPolicy::ExploreAndClear || m_goalPolicy == GoalPolicy::HuntEnemies)
              m_goalExitReason = policyObjectivesRemain() ? "Continuing to exit" : "Clear goals met";
           else
              m_goalExitReason = "Route to exit";
        }
        else
           m_goalExitReason = "Level exit";
        if(m_floorTransit.goal && m_floorTransit.goal != m_path.last)
           resetFloorTransitRoute();
        if(m_policyDestination && m_path.last == m_policyDestination &&
           m_path.end.kind == BotPathEnd::KindCoord)
        {
           m_policyRouteSource = &botMap->pointInSubsector(m_path.start);
           const BNeigh *firstEdge = m_path.inv.isEmpty() ? nullptr : m_path.inv.back();
           m_policyRouteFirstHop = firstEdge ? firstEdge->otherss : nullptr;
        }
        captureRetainedObjective();
        m_hasPath = true;
        captureRepeatRouteSelection();
        m_goalRetrySS = nullptr;
        m_runfast = false;
       m_lastDunnoMessage = 0;   // will reset here so new events appear
    }

    // found path to exit
   v2fixed_t mpos = v2fixed_t(*pl->mo);
   v2fixed_t npos;
    bool dontMove = false;
    const BSubsec* doorss = nullptr;

    v2fixed_t endCoord;
   const line_t *swline = nullptr;
    const bool recovering = m_path.end.kind == BotPathEnd::KindRecovery;
    if (m_path.end.kind == BotPathEnd::KindCoord || recovering)
        endCoord = m_path.end.coord;
    else if (m_path.end.kind == BotPathEnd::KindWalkLine)
    {
        swline = m_path.end.walkLine;
        endCoord = B_ProjectionOnSegment(mpos, v2fixed_t(*swline->v1),
                                         v2fixed_t(swline->dx, swline->dy), pl->mo->radius);
    }
    else
        endCoord = { 0, 0 };

    if (ss == m_path.last)
    {
       npos = endCoord;
       m_lostPathSS = ss;
    }
    else
    {
        // from end to path to beginning
        bool onPath = false;
       bool haveplat = false;
        for (const BNeigh* neigh : m_path.inv)
        {
            if(!neigh || !neigh->myss || !neigh->otherss ||
               !botMap->hasValidMid(*neigh->myss) || !botMap->hasValidMid(*neigh->otherss))
               break;
            if(m_combatSupplyActive ?
               !botMap->canPassNow(*neigh->myss, *neigh->otherss, pl->mo->height) :
               !botMap->canPass(*neigh->myss, *neigh->otherss, pl->mo->height))
                break;

           const PlatThinker* pt = thinker_cast<const PlatThinker*>
            (neigh->otherss->msector->getFloorSector()->srf.floor.data);

             if(pt && pt->wait > 0)
             {
                if(!m_runfast)
                {
                   B_Log("Run fast");
                }
                m_runfast = true;
                haveplat = true;
             }

           const sector_t &sector = *neigh->otherss->msector->getCeilingSector();
           if(botMap->sectorFlags[&sector - ::sectors].door.valid && B_wantOpenDoor(sector))
              doorss = neigh->otherss;
           if(neigh->myss != ss)
              continue;

           if(!haveplat && m_runfast)
           {
              m_runfast = false;
              B_Log("stop running fast");
           }

           npos = B_ProjectionOnSegment(mpos, neigh->v, neigh->d, pl->mo->radius);
           dontMove = shouldWaitSector(*neigh);
           m_routeActionIntent |= dontMove;
           if(dontMove)
           {
              m_routeWaitFloor = neigh->otherss->msector->getFloorSector();
              m_routeWaitHeight = m_routeWaitFloor->srf.floor.height;
              const PlatThinker *waitPlat = thinker_cast<const PlatThinker *>
                 (m_routeWaitFloor->srf.floor.data);
              m_routeWaitTimer = waitPlat ? waitPlat->count : -1;
              m_routePlatStatus = waitPlat ? waitPlat->status : -1;
              m_routeWaitCeiling = neigh->otherss->msector->getCeilingSector();
              m_routeWaitCeilingHeight = m_routeWaitCeiling->srf.ceiling.height;
              const VerticalDoorThinker *waitDoor = thinker_cast<const VerticalDoorThinker *>
                 (m_routeWaitCeiling->srf.ceiling.data);
              m_routeDoorTimer = waitDoor ? waitDoor->topcountdown : -1;
              m_routeDoorDirection = waitDoor ? waitDoor->direction : 0;
           }

           m_lostPathSS = ss;

             if(random() % 64 == 0 && m_dropSS.count(ss))
             {
                 B_Log("Removed goner %d", (int)(ss - &botMap->ssectors[0]));
                 m_dropSS.erase(ss);
             }
             onPath = true;
             break;

        }
        
        if (!onPath)
        {
            // not on path, so reset
            if (m_lostPathSS && !botMap->canPassNow(*ss, *m_lostPathSS, pl->mo->height))
            {
                 B_Log("Inserted goner %d", eindex(m_lostPathSS - &botMap->ssectors[0]));
                 m_dropSS.insert(m_lostPathSS);
                 for (const BNeigh& n : m_lostPathSS->neighs)
                 {
                    // Also add nearby subsectors to increase the slowdown area
                     if (n.otherss && botMap->hasValidMid(*n.otherss) && botMap->hasValidMid(*m_lostPathSS) &&
                         (n.otherss->mid - m_lostPathSS->mid).sqrtabs() < 128 * FRACUNIT)
                         m_dropSS.insert(n.otherss);
                 }
            }
           m_lostPathSS = nullptr;
            m_searchstage = SearchStage_Normal;
            m_hasPath = false;
            if (random() % 3 == 0)
                m_justGotLost = true;
            return;
        }
    }

   if(swline && ss->linelist.count(swline) && EV_IsGunSpecial(*swline))
      npos = ss->linelist.find(swline)->second;

    if (goalTable.hasKey(BOT_WALKTRIG) && m_path.end.kind == BotPathEnd::KindWalkLine &&
        EV_IsSwitchSpecial(*m_path.end.walkLine) && B_checkSwitchReach(mpos, endCoord, *swline))
    {
        m_intoSwitch = true;
        m_barrelRouteUse = true;
        if(gametic % 2 == 0)
            cmd->buttons |= BT_USE;
    }
    else if(doorss)
    {
        LevelStateStack::UseRealHeights(true);
        const sector_t& doorsec = *doorss->msector->getCeilingSector();
        LevelStateStack::UseRealHeights(false);

       const BotMap::SectorTrait &trait = botMap->sectorFlags[&doorsec - ::sectors];

       if(trait.door.valid && B_wantOpenDoor(doorsec))
       {
          const line_t *choice = nullptr;
          for(const line_t *line : trait.doorlines)
          {
             const v2fixed_t point = B_ProjectionOnSegment(mpos, v2fixed_t(*line->v1),
                                                            v2fixed_t(line->dx, line->dy), 0);
             if((point - mpos).sqrtabs() >= USERANGE)
                continue;
             if(!choice)
                choice = line;
             if(!B_HasActionMemory() || B_RemembersAction(*line))
             {
                choice = line;
                break;
             }
          }
          if(choice)
          {
             m_intoSwitch = true;
             if(gametic % 2 == 0)
             {
                cmd->buttons |= BT_USE;
                if(B_HasActionMemory())
                   B_NoteRememberedAction(*choice);
             }
          }
       }
    }

    const bool hiRoute = useHiPolicy(*this);
    const bool hiDestination = hiRoute && hiSpecialRoute.destination && hiSpecialRoute.target &&
        m_path.last == hiSpecialRoute.target && m_path.end.kind == BotPathEnd::KindCoord &&
        m_path.end.coord == hiSpecialRoute.target->mid && !m_policyDeadline && !m_combatSupplyActive;
    if(hiDestination ? (pl->mo->subsector->sector == hiSpecialRoute.destination || leveltime >= hiSpecialRoute.until) :
       recovering ? (ss == m_path.last && positionDistance(mpos, endCoord) < 32 * FRACUNIT) :
                    (!m_policyDeadline && goalAchieved()))
    {
        if(hiDestination || (hiRoute && hiSpecialRoute.action && m_path.end.kind == BotPathEnd::KindWalkLine &&
           m_path.end.walkLine == hiSpecialRoute.action))
        {
           hiSpecialRoute.target = nullptr;
           hiSpecialRoute.action = nullptr;
           hiSpecialRoute.next = leveltime + 2;
        }
        if(!recovering)
           clearRetainedObjective();
        m_floorResumeGoal = false;
        resetFloorTransitRoute();
        m_searchstage = SearchStage_Normal;
        m_hasPath = false;
        return;
    }

    if(!recovering && !dontMove && !m_combatSupplyActive)
    {
       m_barrelRouteWaypoint = npos;
       m_barrelRouteValid = true;
       if(swline && (ss == m_path.last || ss->linelist.count(swline)) &&
          goalTable.hasKey(BOT_WALKTRIG) &&
          (EV_IsSwitchSpecial(*swline) || EV_IsGunSpecial(*swline)) &&
          (endCoord - mpos).chebabs() < 320 * FRACUNIT)
          m_barrelRouteSwitch = swline;
    }

    bool moveslow = false;
    if(m_justGotLost)
    {
        moveslow = m_justGotLost && (mpos - m_path.start).sqrtabs() < pl->mo->radius * 2;
        
        if(!moveslow)
            m_justGotLost = false;
    }
    moveslow |= m_dropSS.count(ss) ? true : false;

   if(m_combatSupplyActive)
      m_combatSupplyWaypoint = npos;
    
    angle_t tangle = (npos - mpos).angle();
    angle_t dangle = tangle - pl->mo->angle;

   bool avoidturn = dangle > ANG45 && dangle < ANG270 + ANG45 &&
         (npos - mpos).sqrtabs() < 32 * FRACUNIT;


//   bool runfast = m_runfast || (/*dangle > ANG90 && dangle < ANG270 && */(npos - mpos).sqrtabs() < 32 * FRACUNIT);

    if (random() % 128 == 0)
        m_straferunstate = random.range(-2, 2) / 2;
    if (!m_intoSwitch)
        tangle += ANG45 * m_straferunstate;

    int16_t angleturn = (int16_t)(tangle >> 16) - (int16_t)(pl->mo->angle >> 16);
    angleturn >>= 2;

    if (angleturn > 2500)
        angleturn = 2500;
    if (angleturn < -2500)
        angleturn = -2500;

    if (!dontMove && ((endCoord - mpos).sqrtabs() >= 16 * FRACUNIT || D_abs(angleturn) <= 300 ||
                      !m_realVelocity))
    {
        if(m_runfast && !m_intoSwitch)
            cmd->forwardmove += FixedMul((moveslow ? 1 : 2)
                                         * pl->pclass->forwardmove[moveslow ? 0 : 1],
                                         B_AngleCosine(dangle));
        if (m_intoSwitch /*&& ss == m_path.last && cmd->forwardmove < 0*/)
        {
            cmd->forwardmove += FixedMul(pl->pclass->forwardmove[0] / 4, B_AngleCosine(dangle));
        }
        else
        {
            if(!m_runfast)
                cruiseControl(npos, moveslow);
            else
                cmd->sidemove -= FixedMul((moveslow ? 1 : 2)
                                          * pl->pclass->sidemove[moveslow ? 0 : 1],
                                          B_AngleSine(dangle));
        }
    }

    if ((!m_runfast && !avoidturn) || m_intoSwitch)
       cmd->angleturn += angleturn;

    // If not moving while trying to, budge a bit to avoid stuck moments
    if ((cmd->sidemove || cmd->forwardmove) && m_realVelocity.chebabs() < FRACUNIT)
    {
        cmd->sidemove += random.range(-pl->pclass->sidemove[1], pl->pclass->sidemove[1]);
        cmd->forwardmove += random.range(-pl->pclass->forwardmove[1], pl->pclass->forwardmove[1]);
    }
//   printf("%d\n", angleturn);
}

//
// Checks if the bot is about to fall into a pit, and recovers before falling
// nx and ny are the intended destination coordinates. Returns true if it hit
// a ledge.
//
bool Bot::stepLedges(bool avoid, v2fixed_t npos)
{
   auto mpos = v2fixed_t(*pl->mo);

   v2fixed_t movement = m_realVelocity.fixedmul(DRIFT_TIME);

   return movement &&
   !botMap->pathTraverse({ mpos, movement }, [this, mpos, avoid, npos](const BotMap::Line &line, const divline_t &dl, fixed_t frac) {

      int s = P_PointOnDivlineSidePrecise(dl.v.x, dl.v.y, divline_t::points(*line.v[0], *line.v[1]));

        if(botMap->canPassNow(line.msec[s], line.msec[s ^ 1], pl->mo->height) &&
           !botMap->canPassNow(line.msec[s ^ 1], line.msec[s], pl->mo->height))
        {
            v2fixed_t targvel;
           if(!avoid)
              targvel = (npos - mpos).fixedmul(DRIFT_TIME_INV) - m_realVelocity;
           else
           {
              // try to avoid the ledge instead
              // select the position in front of the line
              // we have our direction divline and the crossed line
              // we must try to get back
              // get the intersection vector. We have frac
              v2fixed_t dest = dl.v + dl.dv.fixedmul(frac);
              dest -= v2fixed_t::polar(pl->mo->radius, dl.angle());

              targvel = (dest - mpos).fixedmul(DRIFT_TIME_INV) - m_realVelocity;
           }

            if(targvel.chebabs() <= FRACUNIT)
            {
                cmd->forwardmove += pl->pclass->forwardmove[0]; // hack
                return false;
            }

            fixed_t finedangle = (targvel.angle() - pl->mo->angle) >> ANGLETOFINESHIFT;

            cmd->forwardmove += FixedMul(pl->pclass->forwardmove[1], finecosine[finedangle]);
            cmd->sidemove -= FixedMul(pl->pclass->sidemove[1], finesine[finedangle]);

         return false;
      }

      return true;
   });
}

void Bot::cruiseControl(v2fixed_t npos, bool moveslow)
{

   if(stepLedges(false, npos))
      return;

//    const fixed_t runSpeed = moveslow && !m_runfast ? 8 * FRACUNIT
//    : 16 * FRACUNIT;
#if 0

    // Objective: make sure landing is on top of nx/ny.
    // To do it, I need to set velocity to something appropriate.
    v2fixed_t targvel;
    targvel.x = FixedMul(nx - mx, DRIFT_TIME_INV) - m_realVelocity.x;
    targvel.y = FixedMul(ny - my, DRIFT_TIME_INV) - m_realVelocity.y;

    if(D_abs(targvel.x) <= FRACUNIT && D_abs(targvel.y) <= FRACUNIT)
    {
        cmd->forwardmove += pl->pclass->forwardmove[0]; // hack
        return;
    }

    angle_t tangle = P_PointToAngle(0, 0, targvel.x, targvel.y);
    angle_t dangle = tangle - pl->mo->angle;
    fixed_t finedangle = dangle >> ANGLETOFINESHIFT;

    cmd->forwardmove += FixedMul(pl->pclass->forwardmove[1],
                                 finecosine[finedangle]);
    cmd->sidemove -= FixedMul(pl->pclass->sidemove[1], finesine[finedangle]);
#endif
//#if 0

    // FIXME: instead of hardcoding, calculate speed from friction and acceleration
    fixed_t runSpeed = moveslow && !m_runfast ? 8 * FRACUNIT : 16 * FRACUNIT;
    if(m_straferunstate)
        runSpeed = runSpeed * 64 / 50;
    angle_t tangle = (npos - v2fixed_t(*pl->mo)).angle();
    angle_t dangle = tangle - pl->mo->angle;

    // Intended speed: forwardly, V*cos(dangle)
    //                 sidedly,  -V*sin(dangle)
    
    // Forward move shall increase momx by a*cos(pangle) and momy by
    // a*sin(pangle)
    
    // Side move momx by a*cos(pangle-90)=a*sin(pangle) and momy by
    // -a*cos(pangle)
    
    const fixed_t fineangle = pl->mo->angle >> ANGLETOFINESHIFT;
//    const fixed_t ctg_fine = (dangle + ANG90) >> ANGLETOFINESHIFT;
    const fixed_t finedangle = dangle >> ANGLETOFINESHIFT;
    
    fixed_t momf = FixedMul(m_realVelocity.x, finecosine[fineangle])
    + FixedMul(m_realVelocity.y, finesine[fineangle]);
    
    fixed_t moms = FixedMul(m_realVelocity.x, finesine[fineangle])
    - FixedMul(m_realVelocity.y, finecosine[fineangle]);



    fixed_t tmomf, tmoms;
    // dangle   tmomf   tmoms
    // 0        1       0
    // 30       v3/2    -1/2
    // 60       1/2     -v3/2
    // 90       0       -1
    // alpha    cos     sin

    tmomf = FixedMul(runSpeed, finecosine[finedangle]);
    tmoms = -FixedMul(runSpeed, finesine[finedangle]);

//    if(dangle < ANG45 || dangle >= ANG270 + ANG45)
//    {
//        tmomf = runSpeed;
//        tmoms = -FixedMul(finetangent[ctg_fine], tmomf);
//    }
//    else if(dangle >= ANG45 && dangle < ANG90 + ANG45)
//    {
//        tmoms = -runSpeed;
//        tmomf = FixedMul(tmoms, finetangent[(ctg_fine + 2048) % 4096]);
//    }
//    else if(dangle < ANG180 + ANG45 && dangle >= ANG90 + ANG45)
//    {
//        tmomf = -runSpeed;
//        tmoms = -FixedMul(finetangent[ctg_fine], tmomf);
//    }
//    else
//    {
//        tmoms = runSpeed;
//        tmomf = FixedMul(tmoms, finetangent[(ctg_fine + 2048) % 4096]);
//    }

    if(tmomf > 0)
    {
//        if(!m_runfast && momf > 0 && momf < runSpeed / 4)
//            cmd->forwardmove += pl->pclass->forwardmove[0];
//        else
            if(momf < tmomf)
            cmd->forwardmove += pl->pclass->forwardmove[1];
        else
            cmd->forwardmove -= pl->pclass->forwardmove[1];
    }
    else if(tmomf < 0)
    {
//        if(!m_runfast && momf < 0 && momf > runSpeed / 4)
//            cmd->forwardmove -= pl->pclass->forwardmove[0];
//        else
            if(momf > tmomf)
            cmd->forwardmove -= pl->pclass->forwardmove[1];
        else
            cmd->forwardmove += pl->pclass->forwardmove[1];
    }
    
    if(tmoms > 0)
    {
//        if(!m_runfast && moms > 0 && moms < runSpeed / 4)
//            cmd->sidemove += pl->pclass->sidemove[0];
//        else
            if(moms < tmoms)
            cmd->sidemove += pl->pclass->sidemove[1];
        else
            cmd->sidemove -= pl->pclass->sidemove[1];
    }
    else if(tmoms < 0)
    {
//        if(!m_runfast && moms < 0 && moms > runSpeed / 4)
//            cmd->sidemove -= pl->pclass->sidemove[0];
//        else
            if(moms > tmoms)
            cmd->sidemove -= pl->pclass->sidemove[1];
        else
            cmd->sidemove += pl->pclass->sidemove[1];
    }

//    B_Log("v(%g %g) f(%d) s(%d) momf(%g) moms(%g) tmomf(%g) tmoms(%g) angle(%g) dangle(%g)",
//          M_FixedToDouble(m_realVelocity.x), M_FixedToDouble(m_realVelocity.y),
//          cmd->forwardmove, cmd->sidemove, M_FixedToDouble(momf),
//          M_FixedToDouble(moms), M_FixedToDouble(tmomf), M_FixedToDouble(tmoms),
//          pl->mo->angle / 4294967296. * 360, dangle / 4294967296. * 360);
//    B_Log("%g\t%g\t%g\t%g\t%d\t%d", M_FixedToDouble(momf), M_FixedToDouble(moms),
//          M_FixedToDouble(tmomf), M_FixedToDouble(tmoms), cmd->forwardmove / 5,
//          cmd->sidemove / 5);
//#endif
}

//
// Check if user has input
//
static bool B_userHasInput()
{
   static const int actions[] =
   {
      ka_forward,
      ka_backward,
      ka_left,
      ka_right,
      ka_moveleft,
      ka_moveright,
      ka_use,
      ka_strafe,
      ka_attack,
      ka_attack_alt,
      ka_reload,
      ka_zoom,
      ka_user1,
      ka_user2,
      ka_user3,
      ka_user4,
      ka_flip,
      ka_jump,
      ka_flyup,
      ka_flydown,
      ka_flycenter,
      ka_weapon1,
      ka_weapon2,
      ka_weapon3,
      ka_weapon4,
      ka_weapon5,
      ka_weapon6,
      ka_weapon7,
      ka_weapon8,
      ka_weapon9,
      ka_nextweapon,
      ka_weaponup,
      ka_weapondown,
   };
   for(int action: actions)
      if(g_input.gameactions[action])
         return true;
   return false;
}

//
// Bot::doCommand
//
// Called from G_Ticker right before ticcmd is passed into the player. Gets the
// tic command which may have already been copied to the player, and updates it
// with bot output. Cannot just reset what was produced by G_BuildTiccmd,
// because that also handles unrelated stuff.
//
void Bot::doCommand()
{
   m_rocketGuardTic = -1;
   m_barrelRouteValid = false;
   m_barrelRouteUse = false;
   m_barrelRouteSwitch = nullptr;
   m_movementState = MovementState::Navigation;
   m_rangedThreats = 0;
   const bool consoleBot = pl == &players[consoleplayer];
   if(consoleBot)
      wallpaperBotInCombat = true; // Defer when this tic did not run bot AI.
   if(!active)
      return;  // do nothing if out of game
   if(consoleBot)
   {
      if(gamestate == GS_LEVEL)
      {
         if(B_userHasInput())
         {
            cancelCombatSupply();
            m_firedWeapon = nullptr;
            m_userInputTimeout = gametic + 35;
            m_floorEscapePath.last = nullptr;
            m_floorEscapeStep = m_floorEscapeBlocked = nullptr;
            m_floorEscapeRetryAt = m_floorEscapeBlockedUntil = m_floorEscapeDryUntil = 0;
            m_floorEscapeWaypointValid = false;
            m_floorEscapeProgressOrigin = {};
            m_floorEscapeProgressAt = 0;
            m_floorEscapeProgressActive = false;
            m_floorTransit = {};
            m_floorResumeGoal = false;
         }
         if(gametic < m_userInputTimeout)
            return;
      }
   }
   else
   {
      // If bot isn't the console player but is controlled from this computer, then it's not a real
      // multiplayer peer, so we need to initialize its ticcmd here.
      static playerinput_t zeroinput;
      G_BuildTiccmd(cmd, *pl, zeroinput, false);
   }
   if(gamestate == GS_INTERMISSION)
   {
      if(GameModeInfo->interfuncs->TallyDone())
      {
         if(m_exitDelay < 100)
            m_exitDelay++;
         else
            pl->cmd.buttons ^= BT_USE; // mash it
      }
      return;
   }
   if(gamestate == GS_FINALE)
   {
      // Text between Doom II maps needs fire/use to advance. Preserve the
      // normal finale machinery, including its final cast and episode art.
      if(++m_exitDelay > 5 * 35 && gametic % 35 == 0)
         pl->cmd.buttons ^= BT_USE;
      return;
   }
   if(gamestate != GS_LEVEL)
      return;

   // Update the velocity
   m_realVelocity = v2fixed_t(*pl->mo) - m_lastPosition;
   m_lastPosition = v2fixed_t(*pl->mo);
   const bool hiProfile = useHiPolicy(*this);
#ifdef __ANDROID__
   if(consoleBot)
      logHiProfile(*this, hiProfile);
#endif
   if(hiProfile)
   {
      if(!hiProfileActive)
      {
         findHiSpecialRoutes();
         findHiManualSecret();
         findHiArmorLift();
         hiProfileActive = true;
      }
      const int keys = (E_GetItemOwnedAmountName(pl, ARTI_BLUECARD) != 0) |
         ((E_GetItemOwnedAmountName(pl, ARTI_YELLOWCARD) != 0) << 1) |
         ((E_GetItemOwnedAmountName(pl, ARTI_REDCARD) != 0) << 2);
      if(hiSecrets.lastCount != pl->secretcount || hiSecrets.lastKeys != keys)
      {
         hiSecrets.lastCount = pl->secretcount;
         hiSecrets.lastKeys = keys;
         hiSecrets.attempts = hiSecrets.retry = 0;
      }
      hiKeys = keys;
      hiVisitedSectors.set(pl->mo->subsector->sector - ::sectors);
   }
   else if(consoleBot && hiProfileActive)
   {
      if((m_hasPath && hiSpecialRoute.target && m_path.last == hiSpecialRoute.target &&
          (m_path.end.kind == BotPathEnd::KindCoord ||
           (m_path.end.kind == BotPathEnd::KindWalkLine && m_path.end.walkLine == hiSpecialRoute.action))) ||
         (m_policyDeadline && hiSecrets.objectiveEpoch == m_policyObjectiveEpoch))
         m_policyReplan = true;
      resetHiNavigation();
   }
   
   // Get current values
   ss = &botMap->pointInSubsector(m_lastPosition);
   resolveDeepPromiseConfirmation();
   m_deepPromise.sss.erase(ss);
   if(m_deepPromise.sss.empty())
      m_deepPromise.confirmed = false;

    if(pl->health <= 0)
    {
       m_firedWeapon = nullptr;
       clearRetainedObjective();
       cancelCombatSupply();
       if(gametic % DEATH_REVIVE_INTERVAL == 0)
          cmd->buttons |= BT_USE; // respawn
       return; // don't try anything else in this case
    }

   // Do non-combat for now

   B_ObserveActionMemory(*pl);
   updateCombatDamage();
   updateBossEncounter();
   updateCombatSupply();
   doNonCombatAI();
   if(m_combatSupplyActive && !m_hasPath)
      cancelCombatSupply(5 * TICRATE, true);
   const ticcmd_t navigation = *cmd;
   Collection<Target> targets;
   PODCollection<const Mobj *> barrels, solidBarrels, routeBarrels, combatBlockers;
    bool barrelInRange = false;
    const Mobj *dyingBarrel = nullptr;
    const Mobj *cleanupTarget = nullptr;
    const bool combatThreat =
       enemyVisible(targets, barrels, solidBarrels, routeBarrels, combatBlockers,
                    barrelInRange, dyingBarrel, cleanupTarget);
    CombatInfo cinfo = {};
    if (!targets.isEmpty())
       doCombatAI(targets, cinfo);
   updateBossEncounter();
   m_rangedThreats = cinfo.rangedThreats;
   const bool projectileResponse = cinfo.hasProjectileThreat && cinfo.mostDangerousProjectile;

   const Mobj &player = *pl->mo;
   const bool protectedFloorMove = isTakingFloorDamage(*pl, P_ExtremeSectorAtPoint(&player, surf_floor));
   const auto finalAngle = [&player, this]() {
      return player.reactiontime ? player.angle :
         player.angle + (static_cast<angle_t>(cmd->angleturn) << 16);
   };
   const int barrelType = E_ThingNumForDEHNum(MT_BARREL);
   bool checkedAim = false;
   const angle_t preMovementAngle = finalAngle();
   Mobj *linedBarrel = nullptr;
   bool navigateAroundBarrel = false;
   if(barrelInRange && (cmd->buttons & BT_ATTACK))
   {
      // The game turns before firing. Check after combat can request a gun-switch shot.
      CAM_AimLineAttack(&player, preMovementAngle, MISSILERANGE / 2, true, &linedBarrel);
      checkedAim = true;
      if(linedBarrel && linedBarrel->type == barrelType &&
         B_barrelDelta(player, *linedBarrel).chebabs() < kExplosionRadius * FRACUNIT + player.radius &&
         P_CheckSight(&player, linedBarrel))
      {
         cmd->buttons &= ~BT_ATTACK;
         if(!dyingBarrel)
         {
            // Combat cannot make this shot safely. Let the active route move around it.
            navigateAroundBarrel = true;
            cmd->forwardmove = navigation.forwardmove;
            cmd->sidemove = navigation.sidemove;
            cmd->angleturn = navigation.angleturn;
         }
      }
   }
   const bool barrelShotQueued = m_barrelFireUntil > 0 && leveltime <= m_barrelFireUntil;
   if(leveltime >= m_barrelShotUntil)
      m_barrelShotTarget = nullptr;
   if(combatThreat)
   {
      m_lastCombatTic = leveltime;
      m_barrelCleanupPause = 0;
      m_skippedExtraBarrel = nullptr;
      m_barrelCombatGroup = player.groupid;
      if(m_barrelShotTarget && m_barrelShotTarget == m_barrelCleanupTarget)
         m_barrelShotTarget = nullptr;
      m_barrelCleanupTarget = cleanupTarget = nullptr;
      m_barrelBlocksRoute = false;
   }

   bool suspendBarrelCleanup = false;
   bool choseBarrelShot = false;
   bool barrelCleanupActive = false;
   if(dyingBarrel)
   {
      m_movementState = MovementState::BarrelEscape;
      m_combatManeuver = {};
      m_barrelDetourUntil = 0;
      cmd->forwardmove = cmd->sidemove = 0;
      if(!stepLedges(true, {}))
         escapeBarrel(*dyingBarrel, solidBarrels, finalAngle());
   }
   else if(escapeDamagingFloor(combatBlockers, finalAngle(), combatThreat))
      suspendBarrelCleanup = true;
   else
   {
      const line_t *walkLine = m_hasPath && ss == m_path.last && m_path.end.kind == BotPathEnd::KindWalkLine ?
                               m_path.end.walkLine : nullptr;
      const bool reachingWalkLine = walkLine && (combatThreat ||
         (B_ProjectionOnSegment(m_lastPosition, v2fixed_t(*walkLine->v1),
                                v2fixed_t(walkLine->dx, walkLine->dy), 0) - m_lastPosition).chebabs() <
         player.radius + 16 * FRACUNIT);
      const bool protectedActionMove = protectedFloorMove || m_routeActionIntent || m_intoSwitch ||
                                       (cmd->buttons & BT_USE) ||
                                       (!targets.isEmpty() && targets[0].type == TargetLine);
      const bool protectedMove = protectedActionMove || reachingWalkLine;
      const bool walkLineApproachOnly = reachingWalkLine && !protectedActionMove;
      const bool melee = m_meleeApproachTic == leveltime && B_readyMeleeWeapon(*pl) &&
                         !B_hasWeaponChangeRequest(*pl, *cmd);
      suspendBarrelCleanup = protectedMove;
      if(protectedMove)
      {
         cmd->forwardmove = navigation.forwardmove;
         cmd->sidemove = navigation.sidemove;
         if(protectedFloorMove && (cmd->forwardmove || cmd->sidemove) &&
            cmd->angleturn != navigation.angleturn)
         {
            // Navigation movement is relative to its heading. Combat aim
            // must not turn a route across slime back into the same pool.
            cmd->angleturn = navigation.angleturn;
            cmd->buttons &= ~BT_ATTACK;
         }
      }
      const Target *threat = nullptr;
      if(combatThreat && m_movementState == MovementState::Combat && !targets.isEmpty())
      {
         if(cinfo.mostDangerousProjectile)
            threat = cinfo.mostDangerousProjectile;
         else if(targets[0].type != TargetLine && targets[0].type != TargetMissile && !melee)
            threat = &targets[0];
      }
      applyCombatMovement(cinfo, threat,
                          protectedMove || (navigateAroundBarrel && !projectileResponse),
                          combatBlockers, finalAngle());
      if(m_combatSupplyActive && !projectileResponse && !protectedMove && !navigateAroundBarrel &&
         m_movementState != MovementState::Retreat)
      {
         cmd->forwardmove = cmd->sidemove = 0;
         if(!stepLedges(false, m_combatSupplyWaypoint))
            moveTowardCombatSupply(finalAngle());
      }
      bool clearingBarrel = false;
      bool triedRouteBarrel = false;
      if(!combatThreat && !projectileResponse && !protectedFloorMove && !m_routeActionIntent &&
         !m_combatSupplyActive)
      {
         const Mobj *routeBarrel = findRouteBarrel(routeBarrels);
         if(routeBarrel || m_barrelBlocksRoute)
         {
            const ticcmd_t prior = *cmd;
            // Defer only the selected switch while its approach is being cleared.
            const bool selectedSwitch = m_barrelRouteSwitch &&
               ((!m_intoSwitch && !(cmd->buttons & BT_USE)) || m_barrelRouteUse);
            if(selectedSwitch && m_barrelRouteUse)
               cmd->buttons &= ~BT_USE;
            if(selectedSwitch && !targets.isEmpty() && targets[0].type == TargetLine &&
               targets[0].gline == m_barrelRouteSwitch)
               cmd->buttons &= ~BT_ATTACK;
            if(!protectedMove || walkLineApproachOnly || selectedSwitch)
            {
               triedRouteBarrel = true;
               clearingBarrel = cleanUpBarrel(cleanupTarget, routeBarrel, targets, barrels, routeBarrels,
                                             combatBlockers, finalAngle());
            }
            if(!clearingBarrel)
               *cmd = prior;
         }
      }
      if(!clearingBarrel)
      {
         const Mobj *blockedBy = nullptr;
         if((protectedMove && !walkLineApproachOnly) ||
            m_movementState == MovementState::HoldRange)
            m_barrelDetourUntil = 0;
         else if(walkLineApproachOnly)
            blockedBy = avoidSolidBarrels(solidBarrels, finalAngle(), false);
         else if(!threat || (navigateAroundBarrel && !projectileResponse))
            blockedBy = avoidSolidBarrels(solidBarrels, finalAngle(), combatThreat);
         if(!projectileResponse && !protectedMove && !barrelInRange && !barrels.isEmpty() && combatThreat)
            choseBarrelShot = tryBarrelShot(targets, barrels, finalAngle());
         else if(!triedRouteBarrel && !protectedMove && !combatThreat &&
                 !m_combatSupplyActive && !m_barrelDetourUntil)
            clearingBarrel = cleanUpBarrel(cleanupTarget, blockedBy, targets, barrels, routeBarrels,
                                          combatBlockers, finalAngle());
      }
      barrelCleanupActive = clearingBarrel;
      if(clearingBarrel)
         choseBarrelShot = (cmd->buttons & BT_ATTACK) != 0;
   }

   if(!combatThreat && suspendBarrelCleanup && player.groupid == m_barrelCombatGroup &&
      m_lastCombatTic >= 0 && m_barrelCleanupPause < 3 * TICRATE)
   {
      const bool recentCombat = leveltime - m_lastCombatTic - m_barrelCleanupPause <= 5 * TICRATE;
      const bool activeCleanup = m_barrelCleanupTarget && !m_barrelBlocksRoute &&
                                 leveltime < m_barrelCleanupUntil;
      if(recentCombat || activeCleanup)
         ++m_barrelCleanupPause;
      if(activeCleanup)
         ++m_barrelCleanupUntil;
   }

   // When this lift is the last secret, call it and board it at its low stop.
   // Leave combat and barrel cleanup in control while they are active.
   if(hiProfile && hiSpecialRoute.lift && hiSpecialRoute.call && pl->secretcount + 1 == totalsecret &&
      P_IsSecret(hiSpecialRoute.lift) && player.subsector->sector == hiSpecialRoute.call->frontsector &&
      player.z == player.zref.floor && !combatThreat && !projectileResponse && !dyingBarrel &&
      !barrelCleanupActive && !(cmd->buttons & BT_ATTACK) && !m_recentDamage && pl->health > 0 &&
      hiSecrets.liftBoardingTics < kHiSecretLiftBoardingTics)
   {
      const line_t &call = *hiSpecialRoute.call;
      const v2fixed_t midpoint = v2fixed_t(*call.v1) + v2fixed_t(call.dx / 2, call.dy / 2);
      const v2fixed_t toCall = midpoint - v2fixed_t(player);
      const fixed_t distance = toCall.sqrtabs();
      if(distance <= 240 * FRACUNIT)
      {
         ++hiSecrets.liftBoardingTics;
         const v2fixed_t across = v2fixed_t::polar(34 * FRACUNIT, v2fixed_t(call.dx, call.dy).angle() + ANG90);
         const bool lowered = hiSpecialRoute.lift->srf.floor.height <= player.z + 24 * FRACUNIT;
         const v2fixed_t approach = lowered ? toCall + across : toCall - across;
         const int turn = static_cast<int16_t>(((toCall + across).angle() - player.angle) >> 16);
         cmd->angleturn = eclamp(turn, -5000, 5000);
         cmd->buttons &= ~BT_USE;
         if(!lowered && distance < 58 * FRACUNIT && std::abs(turn) < 2500 && hiSecrets.liftBoardingTics % 4 == 1)
            cmd->buttons |= BT_USE;
         const fixed_t speed = lowered ? 10 * FRACUNIT : emin(10 * FRACUNIT, approach.sqrtabs() / 5);
         moveUnderPressure(v2fixed_t::polar(speed, approach.angle()), finalAngle(), true);
      }
   }

   // The normal combat shot can also hit a barrel. Check it after the movement decisions.
   if(!choseBarrelShot && ((cmd->buttons & BT_ATTACK) || barrelShotQueued))
   {
      const angle_t angle = finalAngle();
      if(!checkedAim || angle != preMovementAngle)
         CAM_AimLineAttack(&player, angle, MISSILERANGE / 2, true, &linedBarrel);

      if(linedBarrel && linedBarrel->type == barrelType)
      {
         BarrelChain chain;
         const fixed_t buffer = kExplosionRadius * FRACUNIT + 2 * player.radius;
         if(!chain.scan(*linedBarrel, player, B_barrelDrift(*pl, *cmd, angle), buffer, false))
         {
            cmd->buttons &= ~BT_ATTACK;
            if(barrelShotQueued && !player.reactiontime && !projectileResponse)
            {
               // Releasing attack does not cancel a shot already in its wind-up.
               for(const int turn : { 5000, -5000, 2500, -2500 })
               {
                  Mobj *target = nullptr;
                  const angle_t alternate = player.angle + (static_cast<angle_t>(turn) << 16);
                  CAM_AimLineAttack(&player, alternate, MISSILERANGE / 2, true, &target);
                  if(!target || target->type != barrelType)
                  {
                     cmd->angleturn = turn;
                     break;
                  }
               }
            }
         }
      }
   }
   if(choseBarrelShot)
      m_combatManeuver = {};
   else
      m_barrelShotTarget = nullptr;

   if(consoleBot)
   {
      wallpaperBotInCombat = combatThreat || dyingBarrel || m_movementState == MovementState::FloorEscape;
      if(wallpaperBotInCombat && m_hasPath && m_path.end.kind == BotPathEnd::KindRecovery)
         m_hasPath = false;
   }

   const bool combatChangedMovement = combatThreat &&
      (navigation.forwardmove != cmd->forwardmove || navigation.sidemove != cmd->sidemove ||
       ((navigation.forwardmove || navigation.sidemove) && navigation.angleturn != cmd->angleturn));
   const bool waitingForMover = m_routeActionIntent &&
      (m_routePlatStatus >= 0 || m_routeDoorDirection != 0 || m_routeDoorTimer > 0);
   trackPolicyInterruption(dyingBarrel || protectedFloorMove || navigateAroundBarrel ||
                           m_movementState == MovementState::FloorEscape || combatChangedMovement ||
                           waitingForMover || barrelCleanupActive ||
                           m_combatSupplyActive ||
                           (m_hasPath && m_path.end.kind == BotPathEnd::KindRecovery));

   // Limit commands before exiting
   capCommands();

   // Do not begin a stock BFG cycle on an unsuitable line target. The launch
   // hook repeats this test because a prior wind-up may still be queued.
   const bool consoleInput = pl == &players[consoleplayer] && gametic < m_userInputTimeout;
   if(active && !demoplayback && !consoleInput && pl->readyweapon &&
      pl->readyweapon->dehnum == wp_bfg && (cmd->buttons & BT_ATTACK))
   {
      const BotWeaponInfo &bfgInfo = g_botweapons[pl->pclass][pl->readyweapon];
      if(B_stockNormalBfgProfile(pl->readyweapon, bfgInfo))
      {
         Mobj *aimTarget = nullptr;
         CAM_AimLineAttack(&player, finalAngle(), 16 * 64 * FRACUNIT, true, &aimTarget);
         const fixed_t distance = aimTarget ?
            (v2fixed_t(*aimTarget) - v2fixed_t(player)).sqrtabs() : 0;
         if(!aimTarget || B_normalBfgDamageRate(*pl, pl->readyweapon, bfgInfo,
                                                *aimTarget, distance, false) < 0.0)
            cmd->buttons &= ~BT_ATTACK;
      }
   }

   // The scorer and fallbacks may request a switch before combat, barrel, or
   // use logic adds attack again. Do not start an attack in the switch/use tic.
   const bool switchRequested = pl->pendingweapon || cmd->weaponID ||
                                (demo_version < 401 && (cmd->buttons & BT_CHANGE));
   if(switchRequested || (cmd->buttons & BT_USE))
      cmd->buttons &= ~BT_ATTACK;

   // A_FireMissile consults this marker at the actual spawn action, after the
   // current movement and turn have been applied. Queued shots on switch/use tics
   // are vetoed by allowRocketFire even after this command has released attack.
   m_rocketGuardTic = gametic;
}

//
// Bot::InitBots
//
// Must be called from initialization to set the player references (both bots
// and players are allocated globally). Note that they already start active.
//
void Bot::InitBots()
{
   for (int i = 0; i < MAXPLAYERS; ++i)
   {
      bots[i].pl = players + i;
      bots[i].cmd = &bots[i].pl->cmd;
      B_AnalyzeWeapons(bots[i].pl->pclass);
   }
}

// EOF
