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
//      Main bot command
//
//-----------------------------------------------------------------------------

#ifndef __EternityEngine__b_think__
#define __EternityEngine__b_think__

#include <stdint.h>

struct player_t;
struct ticcmd_t;
struct weaponinfo_t;

#include "b_path.h"
#include "../metaapi.h"

// goal metatable keys
#define BOT_PICKUP "pickupEvent"
#define BOT_WALKTRIG "walkTriggerEvent"
#define BOT_FLOORSECTOR "floorSectorEvent"

//
// Bot target type
//
enum TargetType
{
   TargetMonster,
   TargetLine,
   TargetMissile
};

//
// Bot
//
// The main bot class. Handles environment and outputs tic commands
//
/* Defined in b_think.cpp. See Bot::stance for why these are process-wide. */
extern int g_weaponHystNum;
extern int g_weaponHystDen;
extern int g_botStance;

class Bot : public ZoneObject
{
public:
   enum class GoalPolicy { Balanced = 0, ExploreAndClear, HuntEnemies, ReachExit };
   void setGoalPolicy(GoalPolicy policy);
   GoalPolicy goalPolicy() const { return m_goalPolicy; }
   const char *goalExitReason() const { return m_goalExitReason; }

private:
   friend void AM_drawBotMapSegs();
   
   player_t *pl = nullptr; // the controlled player. He'll likely receive the tic
                     // commands
   ticcmd_t *cmd = nullptr;    // my commands to output
   const BSubsec *ss = nullptr;  // subsector reference

   const BSubsec *m_lostPathSS;

   std::unordered_set<const BSubsec*> m_dropSS;

   MetaTable goalTable;  // objectives to get (typically one object)
   MetaTable goalEvents;   // any potential goal events, which may be the same
   // as the one in goalTable

   enum DeepSearch
   {
       DeepNormal,  // normal pathfinding search
       DeepAvail,   // find already available items
       DeepBeyond,  // look deeply for whatever is available beyond
       DeepCheckLosses,	// used by one-time items to prevent death traps. TODO: use it for ALL destinations!
   };
   
   RandomGenerator          random;       // random generator for bot
   int                      m_straferunstate = 0;
   PathFinder               m_finder;

   friend void AM_drawBotPath();    // let the automap have access to the path here
   BotPath                  m_path;
   bool                     m_runfast = false;
   bool                     m_hasPath = false;
   const line_t            *m_plannedWalkTrigger = nullptr;
   const line_t            *m_acceptedWalkTrigger = nullptr;
   v2fixed_t                m_plannedWalkTriggerCoord = { D_MININT, D_MININT };
   bool                     m_plannedWalkTriggerIsExit = false;
   v2fixed_t                m_realVelocity; // real momentum, i.e. difference from last tic
   v2fixed_t                m_lastPosition;

   DeepSearch               m_deepSearchMode = DeepNormal;
   std::unordered_set<const line_t*>  m_deepTriedLines;
   std::unordered_set<const BSubsec*> m_deepAvailSsectors;
   const BSubsec*           m_deepRepeat = nullptr;

   // Holds info of potential visits behind a door or lift, to focus on them
   struct DeepPromise
   {
      enum: unsigned
      {
         BENEFICIAL = 1,
         URGENT = 2,
      };

      std::unordered_set<const BSubsec *> sss;
      unsigned flags = 0;
      v2fixed_t prereqcoord = { D_MININT, D_MININT };
      const line_t *prereqLine = nullptr;
      const BotMap *map = nullptr;
      int mapNum = 0;
      int confirmationProbeAt = 0;
      int confirmationExpiresAt = 0;
      bool pending = false;
      bool confirmed = false;

      bool isUrgent() const
      {
         return isActive() && flags & URGENT;
      }

      bool isActive() const
      {
         return flags & BENEFICIAL && (pending || confirmed) && !sss.empty();
      }

      void clear()
      {
         sss.clear();
         flags = 0;
         prereqcoord.x = D_MININT;
         prereqLine = nullptr;
         map = nullptr;
         mapNum = 0;
         confirmationProbeAt = 0;
         confirmationExpiresAt = 0;
         pending = false;
         confirmed = false;
      }
   } m_deepPromise;

   bool                     m_justGotLost = false;
   bool                     m_intoSwitch = false;
   bool                     m_routeActionIntent = false;
   const sector_t          *m_routeWaitFloor = nullptr;
   fixed_t                  m_routeWaitHeight = 0;
   int                      m_routeWaitTimer = -1;
   int                      m_routePlatStatus = -1;
   const sector_t          *m_routeWaitCeiling = nullptr;
   fixed_t                  m_routeWaitCeilingHeight = 0;
   int                      m_routeDoorTimer = -1;
   int                      m_routeDoorDirection = 0;
   const Mobj*              m_currentTargetMobj = nullptr;
   int m_rocketGuardTic = -1;
   int m_rocketUnsafeUntil = 0;
   int m_weaponAimTic = -1;
   int m_lastCombatDischarge = -1;
   const weaponinfo_t *m_firedWeapon = nullptr;
   const weaponinfo_t *m_weaponChoiceHoldWeapon = nullptr;
   fixed_t m_weaponChoiceHoldRange = 0;
   int m_weaponChoiceHoldUntil = 0;
   bool m_weaponChoiceHoldSawReady = false;
   bool m_weaponChoiceHoldSawAttack = false;
   const weaponinfo_t *m_weaponChoiceCloseCandidate = nullptr;
   int m_weaponChoiceCloseSince = -1;
   bool m_projectileLaneLogged = false;
   struct BossEncounterPlan
   {
      unsigned actorFlags = 0;
      unsigned deadActorFlags = 0;
      int scanAt = 0;
      bool active = false;
   } m_bossEncounter;
   const Mobj *m_combatSupplyPickup = nullptr;
   const BSubsec *m_combatSupplySubsector = nullptr;
   v2fixed_t m_combatSupplyWaypoint = {};
   v2fixed_t m_combatSupplyProgressOrigin = {};
   v2fixed_t m_combatSupplyFailedCoord = {};
   int m_combatSupplyUntil = 0;
   int m_combatSupplyProgressAt = 0;
   int m_combatSupplyRetryAt = 0;
   int m_combatSupplyFailedUntil = 0;
   bool m_combatSupplyForHealth = false;
   bool m_combatSupplyActive = false;
   int                     m_exitDelay = 0;
   int m_userInputTimeout = 0;

   // Chat time keepers
   int                      m_lastHelpCry = 0;
   int                     m_lastExitMessage = 0;
   int                     m_lastDunnoMessage = 0;
   
   // internal states
   unsigned m_searchstage = 0;
   const BSubsec *m_goalRetrySS = nullptr;
   int m_goalRetryAt = 0;
   bool m_preferExit = false;
   bool m_exitOnly = false;
   int m_exitRetryAt = 0;
   GoalPolicy m_goalPolicy = GoalPolicy::Balanced;
   bool m_policyReplan = false;
   int m_policyRetryAt = 0;
   const char *m_goalExitReason = "Level exit";
   const BSubsec *m_policyDestination = nullptr;
   const Mobj *m_policyActor = nullptr;
   const sector_t *m_policySecret = nullptr;
   int m_policyDeadline = 0;
   int m_policyInterruptionTics = 0;
   bool m_policyInterrupted = false;
   unsigned m_policyObjectiveEpoch = 0;
   const BSubsec *m_policyRecoverySource = nullptr;
   unsigned m_policyRecoveryWorldEpoch = 0;
   bool m_policyRecoveryUsed = false;
   const BSubsec *m_policyRecoveryVetoSource = nullptr;
   const BSubsec *m_policyRecoveryVetoFirstHop = nullptr;
   bool m_policyRecoveryAllowSameApproach = false;
   const BSubsec *m_policyRouteSource = nullptr;
   const BSubsec *m_policyRouteFirstHop = nullptr;
   std::unordered_set<const BSubsec *> m_policySkipped;

   static bool policyObjective(const BSubsec &, BotPathEnd &, void *);
   static bool retainedPolicyObjective(const BSubsec &, BotPathEnd &, void *);
   static bool navigationRouteEdge(const BNeigh &, void *);
   static bool policyRouteEdge(const BNeigh &, void *);
   static bool floorTransitRouteEdge(const BNeigh &, void *);
   static bool floorResumeRouteEdge(const BNeigh &, void *);
   bool policyObjectivesRemain() const;
   bool policyObjectiveActive(BotPathEnd &end) const;
   bool policyObjectiveActive();
   void trackPolicyInterruption(bool interrupted);
   void clearPolicyObjective();
   static bool retainedOrdinaryObjective(const BSubsec &, BotPathEnd &, void *);
   void clearRetainedObjective();
   void captureRetainedObjective();
   bool retainedObjectiveActive();
   bool retainedPickupLive();
   void settleRetainedCompletionEvents();
   bool restoreRetainedObjective();

   struct BossSupplySearch
   {
      Bot *bot = nullptr;
      v2fixed_t origin;
      const Mobj *requiredPickup = nullptr;
      bool seekHealth = false;
      bool seekWeapon = false;
      const Mobj *pickup = nullptr;
      const BSubsec *subsector = nullptr;
   };
   static bool bossSupplyObjective(const BSubsec &, BotPathEnd &, void *);
   static bool bossSupplyRouteEdge(const BNeigh &, void *);
   void updateBossEncounter();
   bool hasUsefulBossWeapon() const;
   bool bossSupplyPickup(const Mobj &, bool seekHealth, bool seekWeapon) const;
   void updateCombatSupply();
   void cancelCombatSupply(int retryDelay = 0, bool blockedPickup = false);
   void moveTowardCombatSupply(angle_t commandAngle);

   /*
    * An exit announcement recorded when the bot becomes willing to take the line,
    * and spoken only once it actually commits. The upstream code had a FIXME
    * here for years; without it the bot announced an exit it had not found.
    */
   const char *m_pendingAnnouncement = nullptr;

   //
   // Bot combat target
   //
   class Target : public ZoneObject
   {
   public:
      Target() : type(TargetMonster), mobj(), coord(), dist(), dangle()
      {
      }

      Target(const Mobj &mobj, const Mobj &source, bool ismissile);
      Target(const line_t &line, const Mobj &source);
      Target(const Target &other) = delete;
      Target &operator = (const Target &other) = delete;
      Target(Target &&other)
      {
         *this = std::move(other);
      }
      Target &operator = (Target &&other);
      ~Target()
      {
         if(type != TargetLine)
            P_ClearTarget(mobj);
      }

      TargetType type;

      union
      {
         const Mobj*    mobj; // monster, missile
         const line_t*  gline;   // line
      };
      v2fixed_t coord;
      fixed_t dist;
      angle_t dangle;

      // for heaping
      bool operator < (const Target& o) const
      {
          return dist > o.dist; // min heap
      }
   };


   //! This holds information obtained from the list of targets
   struct CombatInfo
   {
      static constexpr int MaxProjectileThreats = 8;
      bool hasShooters;
      bool hasExploders;
      bool hasProjectileThreat;
      double totalThreat;
      double projectileRisk;
      int rangedThreats;
      int nearbyCombatants;
      int projectileThreatCount;
      const Target *nearestRanged;
      const Target *mostDangerousProjectile;
      const Target *projectileThreats[MaxProjectileThreats];
      bool projectileSplash[MaxProjectileThreats];
   };

   enum class MovementState { Navigation, Combat, HoldRange, Retreat, BarrelEscape, FloorEscape };
   MovementState m_movementState = MovementState::Navigation;
   int m_meleeApproachTic = -1;
   int m_rangedThreats = 0;
   int m_pressureStart = -1;
   int m_pressureUntil = 0;
   int m_recentDamage = 0;
   int m_damageWindowEnd = 0;
   int m_combatHealth = 0;
   int m_combatArmor = 0;

   struct RetreatPoint
   {
      v2fixed_t position;
      int group;
      int tic = -1;
   };
   RetreatPoint m_retreatTrail[4] = {};
   unsigned m_nextRetreatPoint = 0;
   v2fixed_t m_retreatGoal;
   int m_retreatAttemptAt = 0;

   struct CombatManeuver
   {
      v2fixed_t goal;
      v2fixed_t progressOrigin;
      angle_t heading = 0;
      angle_t stalledHeading = 0;
      int until = 0;
      int progressSince = 0;
      int stalledUntil = 0;
      int group = 0;
      int retryAt = 0;
      bool retreating = false;
   };
   CombatManeuver m_combatManeuver = {};

   BotPath m_floorEscapePath;
   const BNeigh *m_floorEscapeStep = nullptr;
   const BNeigh *m_floorEscapeBlocked = nullptr;
   const sector_t *m_floorEscapeLastDry = nullptr;
   v2fixed_t m_floorEscapeWaypoint = {};
   v2fixed_t m_floorEscapeProgressOrigin = {};
   int m_floorEscapeDryUntil = 0;
   bool m_floorEscapeWaypointValid = false;
   int m_floorEscapeProgressAt = 0;
   bool m_floorEscapeProgressActive = false;
   int m_floorEscapeRetryAt = 0;
   int m_floorEscapeBlockedUntil = 0;
   bool m_floorResumeGoal = false;

   struct FloorTransit
   {
      const BSubsec *goal = nullptr;
      bool poolValid = false;
      int poolGroup = -1;
      int poolDamage = 0;
      int poolDamageMask = 0;
      int poolLeakiness = 0;
      int poolFlags = 0;
      const sector_t *waitFloor = nullptr;
      fixed_t waitHeight = 0;
      int waitTimer = -1;
      int platStatus = -1;
      const sector_t *waitCeiling = nullptr;
      fixed_t waitCeilingHeight = 0;
      int doorTimer = -1;
      int doorDirection = 0;
      unsigned steps = 0;
      fixed_t remaining = 0;
      int progressAt = 0;
      int lastHealth = 0;
      int damageTaken = 0;
      int until = 0;
      int landingGuardUntil = 0;
      v2fixed_t landingGuardOrigin = {};
      const line_t *selectedAction = nullptr;
   };
   FloorTransit m_floorTransit = {};
   void resetFloorTransitRoute();

   // A failed route is remembered per objective and source edge. The progress
   // epoch separates distinct stalls; it does not release an already blocked
   // edge. Route witnesses below are checked only before recovery searches.
   struct RepeatGoalKey
   {
      const BSubsec *destination = nullptr;
      const Mobj *actor = nullptr;
      const sector_t *secret = nullptr;
      const line_t *line = nullptr;
      v2fixed_t coord = { 0, 0 };
      unsigned policyEpoch = 0; // supplied by the retained-goal owner in item 1
      int kind = BotPathEnd::KindCoord;
   };
   struct RetainedObjective
   {
      enum Kind { None, Pickup, WalkLine, FloorExit } kind = None;
      const BotMap *map = nullptr;
      const BSubsec *destination = nullptr;
      const Mobj *pickup = nullptr;
      const line_t *line = nullptr;
      int mapNum = -1;
      int pickupType = -1;
      int pickupSprite = -1;
      int lineSpecial = 0;
      unsigned exitStage = 0;
      unsigned failedReplans = 0;
      unsigned progressEpoch = 0;
      v2fixed_t coord = { 0, 0 };
      v2fixed_t tag = { 0, 0 };
      bool isExit = false;
      bool exitModeValid = false;
      bool valid = false;
   };
   RetainedObjective m_retainedObjective = {};
   struct RepeatEdgeWitness
   {
      const BNeigh *edge = nullptr;
      uint64_t worldState = 0;
   };
   enum { RepeatWitnessLimit = 16 };
   struct RepeatRouteAttempt
   {
      RepeatGoalKey goal;
      const BSubsec *source = nullptr;
      const BNeigh *firstEdge = nullptr;
      v2fixed_t origin = { 0, 0 };
      unsigned progressEpoch = 0;
      unsigned traversalEpoch = 0;
      unsigned sameRouteFailures = 0;
      RepeatEdgeWitness witnesses[RepeatWitnessLimit] = {};
      unsigned witnessCount = 0;
      bool valid = false;
   };
   struct RepeatRouteBlock
   {
      RepeatGoalKey goal;
      const BSubsec *source = nullptr;
      const BNeigh *firstEdge = nullptr;
      unsigned traversalEpoch = 0;
      RepeatEdgeWitness witnesses[RepeatWitnessLimit] = {};
      unsigned witnessCount = 0;
      bool valid = false;
   };
   RepeatRouteAttempt m_repeatRouteAttempt = {};
   RepeatRouteBlock m_repeatRouteBlock = {};
   int m_repeatLastDeferReason = 0;
   unsigned m_navigationProgressEpoch = 0;
   unsigned m_navigationTraversalEpoch = 0;
   unsigned m_repeatRecoveryWorldEpoch = 0;
   void captureRepeatRouteSelection();
   void recordRepeatRouteAttempt();
   void captureRepeatRouteWitnesses(const BotPath &path, RepeatEdgeWitness *witnesses,
                                   unsigned &count);
   uint64_t repeatEdgeWorldState(const BNeigh &edge) const;
   bool sameRepeatGoalKey(const RepeatGoalKey &a, const RepeatGoalKey &b) const;
   bool currentRepeatGoalKey(RepeatGoalKey &key) const;
   bool repeatGoalIsExit(const RepeatGoalKey &key);
   bool isRepeatedFailedFirstEdge(const BNeigh &edge) const;
   void clearRepeatRouteBlock();

   v2fixed_t m_barrelDetour;
   int m_barrelDetourUntil = 0;
   int m_barrelDetourGroup = 0;
   const Mobj *m_barrelShotTarget = nullptr;
   int m_barrelShotUntil = 0;
   int m_barrelFireUntil = 0;
   const Mobj *m_barrelCleanupTarget = nullptr;
   int m_barrelCleanupUntil = 0;
   int m_barrelCleanupRetryAt = 0;
   int m_lastCombatTic = -1;
   int m_barrelCleanupPause = 0;
   int m_barrelCombatGroup = 0;
   bool m_barrelBlocksRoute = false;
   const BSubsec *m_barrelCleanupDestination = nullptr;
   const line_t *m_barrelCleanupSwitch = nullptr;
   const Mobj *m_failedRouteBarrel = nullptr;
   const BSubsec *m_failedBarrelDestination = nullptr;
   v2fixed_t m_failedBarrelPosition = {};
   v2fixed_t m_failedBarrelFrom = {};
   const Mobj *m_skippedExtraBarrel = nullptr;
   int m_skipExtraBarrelUntil = 0;
   v2fixed_t m_barrelRouteWaypoint = {};
   bool m_barrelRouteValid = false;
   bool m_barrelRouteUse = false;
   const line_t *m_barrelRouteSwitch = nullptr;

   bool enemyVisible(Collection<Target> &targets, PODCollection<const Mobj *> &barrels,
                     PODCollection<const Mobj *> &solidBarrels, PODCollection<const Mobj *> &routeBarrels,
                     PODCollection<const Mobj *> &combatBlockers,
                     bool &barrelInRange, const Mobj *&dyingBarrel, const Mobj *&cleanupTarget);
   const Mobj *avoidSolidBarrels(const PODCollection<const Mobj *> &solidBarrels, angle_t commandAngle,
                                bool duringCombat);
   const Mobj *findRouteBarrel(const PODCollection<const Mobj *> &routeBarrels) const;
   bool skipFailedRouteBarrel(const Mobj &barrel) const;
   bool escapeBarrel(const Mobj &barrel, const PODCollection<const Mobj *> &solidBarrels,
                     angle_t commandAngle);
   bool cleanUpBarrel(const Mobj *target, const Mobj *blockedBy,
                      const Collection<Target> &targets, const PODCollection<const Mobj *> &barrels,
                      const PODCollection<const Mobj *> &nearbyBarrels,
                      const PODCollection<const Mobj *> &blockers, angle_t commandAngle);

   
   bool goalAchieved();
   bool promisedRouteReachable();
   void resolveDeepPromiseConfirmation();
   
   void pickRandomWeapon(const Target& target);
   void resetWeaponChoiceHold();
   void pickBestWeapon(const Target &target, const CombatInfo &combat);
   const Target *pickBestTarget(const Collection<Target>& targets, CombatInfo &cinfo);
   void doCombatAI(const Collection<Target>& targets, CombatInfo &cinfo);
   void updateCombatDamage();
   void applyCombatMovement(const CombatInfo &cinfo, const Target *threat, bool protectedMove,
                            const PODCollection<const Mobj *> &blockers, angle_t commandAngle);
   bool continueFloorTransit();
   bool escapeDamagingFloor(const PODCollection<const Mobj *> &blockers, angle_t commandAngle, bool combatThreat);
   bool canUseCombatLane(v2fixed_t goal, const PODCollection<const Mobj *> &blockers) const;
   bool chooseCombatLane(const Target &threat, const CombatInfo &cinfo,
                         const PODCollection<const Mobj *> &blockers, angle_t commandAngle);
   void rememberRetreatPoint();
   bool findRetreatGoal(const Mobj &threat, const PODCollection<const Mobj *> &blockers);
   bool canRetreatTo(v2fixed_t destination, bool allowWallTangent = false) const;
   void moveUnderPressure(v2fixed_t desiredVelocity, angle_t commandAngle, bool run = false);
   bool tryBarrelShot(const Collection<Target> &targets, const PODCollection<const Mobj *> &barrels,
                      angle_t shotAngle, const Mobj *cleanup = nullptr,
                      const Mobj **unsafeBarrel = nullptr);

   bool shouldWaitSector(const BNeigh &neigh) const;
   bool hasLiveRouteWait() const;
   static bool repeatRecoveryRouteEdge(const BNeigh &edge, void *data);
   void doNonCombatAI();

   // Movement control
   bool stepLedges(bool avoid, v2fixed_t npos);
   void cruiseControl(v2fixed_t npos, bool moveslow);

   void capCommands();

   bool checkDeadEndTrap(const BSubsec& targss);
   enum SpecialChoice   // to what degree to use a special from the path
   {
      SpecialChoice_no,          // not useful
      SpecialChoice_worth,       // worth trying but not directly beneficial to user
      SpecialChoice_favourable   // also helps user (e.g. exits the level, heals etc.)
   };
   SpecialChoice shouldUseSpecial(const line_t& line, const BSubsec& liness);
   bool checkGunSwitchReach(v2fixed_t point, const line_t &swline) const;
   bool checkItemType(const Mobj *special) const;
   bool otherBotsHaveGoal(const char *key, v2fixed_t coord) const;
   static bool objOfInterest(const BSubsec& ss, BotPathEnd& coord, void* v);
   static bool avoidIrreversibleDamageEntry(const BNeigh &edge, void *data);
   bool handleLineGoal(const BSubsec& ss, BotPathEnd& coord, const line_t& line);
   static PathResult reachableItem(const BSubsec& ss, void* v);

   bool shouldChat(int intervalSec = 0, int timekeeper = 0) const;
   
public:
   
   bool active = true;      // whether active (Can be turned off)

   /*
    * Read-only views of the bot's intent, for the wallpaper's overlay.
    *
    * These are accessors rather than direct member reads so the bridge does not
    * couple to the private layout: if the search states are renumbered or the
    * target handling changes, this is the one place that has to be updated.
    */
   unsigned searchStage() const { return m_searchstage; }
   bool hasTarget() const { return m_currentTargetMobj != nullptr; }
   const char *movementState() const;
   int rangedThreats() const { return m_rangedThreats; }
   bool allowRocketFire();
   void noteWeaponDischarge();
   bool deferRocketPickupSwitch() const;

   enum class NavigationNudge { Deferred, NoAlternateRoute, Rerouted };
   NavigationNudge tryNavigationNudge();
   void setNavigationProgressEpoch(unsigned progressEpoch, unsigned traversalEpoch);
   void refreshRepeatRecovery(bool force = false);
   unsigned repeatRecoveryWorldEpoch() const { return m_repeatRecoveryWorldEpoch; }

   /*
    * Combat stance, as a process-wide value rather than per-bot.
    *
    * The hysteresis it adjusts is a set of file-scope constants used inside the
    * weapon-selection code, so making it per-instance would mean threading a
    * parameter through paths that do not otherwise need the bot. One wallpaper
    * runs one bot, so a global is honest here.
    */
   static int stance() { return g_botStance; }
   
   //
   // Constructor
   //
    Bot() : ZoneObject(),
   m_finder(nullptr)
   {
      random.initialize((unsigned)time(nullptr));
   }
   
   void doCommand();
   
   //
   // addXYEvent
   //
   void addXYEvent(const char *key, v2fixed_t value)
   {
      goalEvents.addV2Fixed(key, value);
   }

   void addWalkTriggerEvent(const line_t *line, v2fixed_t coord)
   {
      addXYEvent(BOT_WALKTRIG, coord);
      if(m_plannedWalkTrigger == line && m_plannedWalkTriggerCoord == coord)
         m_acceptedWalkTrigger = line;
   }
   
   void mapInit(bool keepExitPreference = false);
   
   static void InitBots();
};

extern Bot bots[];

#endif /* defined(__EternityEngine__b_think__) */

// EOF

