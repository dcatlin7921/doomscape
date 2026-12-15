#include <algorithm>
#include <cstdio>
#include <cstdint>
#include <set>
#include <string>
#include <vector>

#include "../z_zone.h"
#include "b_actionmemory.h"
#include "b_botmap.h"
#include "b_lineeffect.h"
#include "b_think.h"
#include "../desktop_bridge.h"
#include "../doomstat.h"
#include "../e_exdata.h"
#include "../ev_specials.h"
#include "../g_game.h"
#include "../p_mobj.h"
#include "../p_setup.h"
#include "../p_spec.h"
#include "../r_defs.h"
#include "../r_state.h"

namespace
{
   constexpr size_t maxRecords = 256;
   constexpr size_t maxPending = 8;
   constexpr size_t maxAffectedSectors = 64;
   constexpr size_t maxBoundaries = 256;

   struct Action
   {
      int line;
      int special;
      bool operator < (const Action &other) const
      {
         return line == other.line ? special < other.special : line < other.line;
      }
   };

   struct SectorState
   {
      sector_t *sector;
      fixed_t floor;
      fixed_t ceiling;
      const Thinker *floorMover;
      const Thinker *ceilingMover;
      int doorDirection;
   };

   struct Boundary
   {
      const line_t *line;
      SectorState affected;
      unsigned before;
   };

   struct Pending
   {
      Action action;
      int until;
      std::vector<Boundary> boundaries;
   };

   std::set<Action> learned;
   std::set<Action> reported;
   std::vector<Pending> pending;
   std::string memoryPath;
   int nextProbe;

   bool activePlayer(const player_t &player)
   {
      return !memoryPath.empty() && botMap && DD_AutoDoomInControl() && usergame && gamestate == GS_LEVEL &&
             !demoplayback && !demorecording && !G_RealNetGame() &&
             &player == &players[consoleplayer] && player.mo && player.health > 0 &&
             bots[consoleplayer].active;
   }

   SectorState stateOf(sector_t &sector)
   {
      const auto *door = thinker_cast<const VerticalDoorThinker *>(sector.srf.ceiling.data);
      return { &sector, sector.srf.floor.height, sector.srf.ceiling.height,
               sector.srf.floor.data, sector.srf.ceiling.data, door ? door->direction : 0 };
   }

   // Use live sector heights only. AutoDoom's planning graph deliberately
   // models closed doors as openable, which cannot prove that a switch worked.
   unsigned clearance(const SectorState &front, const SectorState &back, fixed_t height)
   {
      const auto bottom = std::max(front.floor, back.floor);
      const auto top = std::min(front.ceiling, back.ceiling);
      if(static_cast<int64_t>(top) - bottom < height)
         return 0;
      const auto step = static_cast<int64_t>(back.floor) - front.floor;
      return (step <= 24 * FRACUNIT ? 1 : 0) | (step >= -24 * FRACUNIT ? 2 : 0);
   }

   bool candidateBoundary(const line_t &line, const Mobj &actor)
   {
      const sector_t *front = line.frontsector;
      const sector_t *back = line.backsector;
      return front && back && front != back &&
         !(line.flags & (ML_BLOCKING | ML_3DMIDTEX)) && !(line.extflags & EX_ML_BLOCKALL) &&
         !line.portal && !front->srf.floor.slope && !front->srf.ceiling.slope &&
         !back->srf.floor.slope && !back->srf.ceiling.slope &&
         v2fixed_t(line.dx, line.dy).sqrtabs() >= 2 * actor.radius;
   }

   void captureSector(sector_t &affected, const Mobj &actor, std::vector<Boundary> &out)
   {
      const SectorState state = stateOf(affected);
      for(int i = 0; i < affected.linecount && out.size() < maxBoundaries; ++i)
      {
         const line_t &line = *affected.lines[i];
         if(!candidateBoundary(line, actor))
            continue;
         const auto mask = clearance(stateOf(*line.frontsector), stateOf(*line.backsector), actor.height);
         if(mask != 3)
            out.push_back({ &line, state, mask });
      }
   }

   bool movedByAction(const SectorState &before)
   {
      const SectorState after = stateOf(*before.sector);
      return before.floor != after.floor || before.ceiling != after.ceiling ||
             (after.floorMover && before.floorMover != after.floorMover) ||
             (after.ceilingMover && (before.ceilingMover != after.ceilingMover ||
                                       (after.doorDirection > 0 && before.doorDirection <= 0)));
   }

   bool newClearance(const Boundary &witness, fixed_t height)
   {
      const auto front = stateOf(*witness.line->frontsector);
      const auto back = stateOf(*witness.line->backsector);
      const unsigned opened = clearance(front, back, height) & ~witness.before;
      if(!opened)
         return false;

      // An unrelated neighbor may have moved too. The affected sector's
      // changed geometry must be necessary for this new direction to work.
      const unsigned restored = front.sector == witness.affected.sector ?
         clearance(witness.affected, back, height) : clearance(front, witness.affected, height);
      return (opened & ~restored) != 0;
   }

   void save()
   {
      const std::string temporary = memoryPath + ".tmp";
      FILE *stream = std::fopen(temporary.c_str(), "w");
      if(!stream)
         return;
      bool wrote = true;
      for(const Action &entry : learned)
         wrote &= std::fprintf(stream, "%d %d\n", entry.line, entry.special) > 0;
      if(std::fclose(stream) == 0 && wrote && std::rename(temporary.c_str(), memoryPath.c_str()) == 0)
         return;
      std::remove(temporary.c_str());
   }
}

void B_LoadActionMemory()
{
   learned.clear();
   reported.clear();
   pending.clear();
   memoryPath.clear();
   nextProbe = 0;
   if(demoplayback || demorecording || G_RealNetGame() || !g_autoDoomPath || !*g_autoDoomPath)
      return;

   char *digest = g_levelHash.digestToString();
   memoryPath = std::string(g_autoDoomPath) + "/bot-actions-" + digest + ".v1";
   efree(digest);
   FILE *stream = std::fopen(memoryPath.c_str(), "r");
   if(!stream)
      return;

   char buffer[80];
   for(size_t i = 0; i < maxRecords && std::fgets(buffer, sizeof(buffer), stream); ++i)
   {
      Action entry;
      char extra;
      if(std::sscanf(buffer, "%d %d %c", &entry.line, &entry.special, &extra) == 2 &&
         entry.line >= 0 && entry.line < numlines && entry.special > 0)
         learned.insert(entry);
   }
   std::fclose(stream);
   if(!learned.empty())
      std::fprintf(stderr, "DoomScape: action-memory loaded map=%s count=%zu\n", gamemapname, learned.size());
}

int B_ActivateWithActionMemory(ev_action_t *action, ev_instance_t *instance)
{
   const Mobj *actor = instance->actor;
   const line_t *line = instance->line;
   if(!actor || !actor->player || !activePlayer(*actor->player) || !line ||
      actor != actor->player->mo || instance->poly || instance->special != line->special ||
      (EV_CompositeActionFlags(action) & EV_ISMAPPEDEXIT) || EV_IsTeleportationSpecial(*line))
      return action->action(action, instance);

   const Action key { static_cast<int>(line - lines), instance->special };
   if(key.line < 0 || key.line >= numlines || key.special <= 0 ||
      learned.count(key) || learned.size() >= maxRecords)
      return action->action(action, instance);

   Pending attempt { key, leveltime + 20 * TICRATE, {} };
   if(B_LineTriggersBackSector(*line))
   {
      if(line->backsector)
         captureSector(*line->backsector, *actor, attempt.boundaries);
   }
   else if(instance->tag > 0)
   {
      size_t count = 0;
      for(int index = -1; count < maxAffectedSectors && attempt.boundaries.size() < maxBoundaries &&
          (index = P_FindSectorFromTag(instance->tag, index)) >= 0; ++count)
         captureSector(sectors[index], *actor, attempt.boundaries);
   }

   const int result = action->action(action, instance);
   if(result && !attempt.boundaries.empty())
   {
      auto &boundaries = attempt.boundaries;
      boundaries.erase(std::remove_if(boundaries.begin(), boundaries.end(), [](const Boundary &boundary)
      {
         return !movedByAction(boundary.affected);
      }), boundaries.end());
      if(!boundaries.empty())
      {
         auto previous = std::find_if(pending.begin(), pending.end(), [&key](const Pending &entry)
         {
            return entry.action.line == key.line && entry.action.special == key.special;
         });
         if(previous != pending.end())
            *previous = std::move(attempt);
         else
         {
            if(pending.size() >= maxPending)
               pending.erase(pending.begin());
            pending.push_back(std::move(attempt));
         }
      }
   }
   return result;
}

void B_ObserveActionMemory(const player_t &player)
{
   if(pending.empty() || leveltime < nextProbe || !activePlayer(player))
      return;

   nextProbe = leveltime + 4;
   bool changed = false;
   const auto expired = [&](const Pending &entry)
   {
      if(leveltime >= entry.until || learned.size() >= maxRecords || learned.count(entry.action))
         return true;
      if(!std::any_of(entry.boundaries.begin(), entry.boundaries.end(), [&player](const Boundary &boundary)
      {
         return newClearance(boundary, player.mo->height);
      }))
         return false;

      learned.insert(entry.action);
      changed = true;
      std::fprintf(stderr, "DoomScape: action-memory learned map=%s line=%d special=%d\n",
                   gamemapname, entry.action.line, entry.action.special);
      return true;
   };
   pending.erase(std::remove_if(pending.begin(), pending.end(), expired), pending.end());
   if(changed)
      save();
}

bool B_HasActionMemory()
{
   return !learned.empty();
}

bool B_RemembersAction(const line_t &line)
{
   return line.special > 0 && learned.count({ static_cast<int>(&line - lines), line.special });
}

void B_NoteRememberedAction(const line_t &line)
{
   const Action action { static_cast<int>(&line - lines), line.special };
   if(!learned.count(action) || !reported.insert(action).second)
      return;
   std::fprintf(stderr, "DoomScape: action-memory preferred map=%s line=%d special=%d\n",
                gamemapname, action.line, action.special);
}
