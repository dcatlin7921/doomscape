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
//      Bot helper map
//      Contains an equivalent map of the real map in which an actor with 0
//      width can fit in the same space as one with width on the real map
//
//-----------------------------------------------------------------------------

#include "../z_zone.h"

#include "b_botmap.h"
#include "b_botmaptemp.h"
#include "b_compression.h"
#include "b_glbsp.h"
#include "b_msector.h"
#include "../c_io.h"
#include "../cam_sight.h"
#include "../d_files.h"
#include "../doomstat.h"
#include "../e_exdata.h"
#include "../e_player.h"
#include "../ev_actions.h"
#include "../ev_specials.h"
#include "../m_bbox.h"
#include "../m_buffer.h"
#include "../m_hash.h"
#include "../m_utils.h"
#include "../m_qstr.h"
#include "../p_map.h"
#include "../p_maputl.h"
#include "../p_setup.h"
#include "../p_spec.h"
#include "../r_defs.h"
#include "../r_main.h"
#include "../r_state.h"
#include "../v_misc.h"

#include <cmath>
#include <cstdint>
#include <vector>

BotMap *botMap;
static std::unordered_set<const BotMap::Subsec *> g_validSubsectorMids;

bool BotMap::demoPlayingFlag;

const int CACHE_BUFFER_SIZE = 16384;

static const char* const BOTMAP_CACHE_MAGIC = "BOTMAP13";

//
// String representation
//
qstring BotMap::Line::toString() const
{
   qstring result("BotMapLine(v=(");
   result << M_FixedToDouble(v[0]->x) << " " << M_FixedToDouble(v[0]->y) << " ";
   result << M_FixedToDouble(v[1]->x) << " " << M_FixedToDouble(v[1]->y) << ")";
   result << " specline=" << (specline ? eindex(specline - ::lines) : -1);
   result << " msec=(" << (msec[0] ? msec[0]->toString().constPtr() : "null");
   result << " " << (msec[1] ? msec[1]->toString().constPtr() : "null") << ")";
   return result;
}

//
// BotMap::getTouchedBlocks
//
// Lists the blocks the line touches into a collection, code from P_Setup.cpp,
// P_CreateBlockmap
//
void BotMap::getTouchedBlocks(v2fixed_t v1, v2fixed_t v2,
                              const std::function<void(int)> &func) const
{
   fixed_t minx = botMap->bMapOrgX >> FRACBITS;
   fixed_t miny = botMap->bMapOrgY >> FRACBITS;
   unsigned tot = botMap->bMapWidth * botMap->bMapHeight;
   int x = (v1.x >> FRACBITS) - minx;
   int y = (v1.y >> FRACBITS) - miny;
   
   // x-y deltas
   int adx = (v2.x - v1.x) >> FRACBITS, dx = adx < 0 ? -1 : 1;
   int ady = (v2.y - v1.y) >> FRACBITS, dy = ady < 0 ? -1 : 1;
   
   // difference in preferring to move across y (>0)
   // instead of x (<0)
   int diff = !adx ? 1 : !ady ? -1 :
   (((x / BOTMAPBLOCKUNITS) * BOTMAPBLOCKUNITS) +
    (dx > 0 ? BOTMAPBLOCKUNITS-1 : 0) - x) * (ady = D_abs(ady)) * dx -
   (((y / BOTMAPBLOCKUNITS) * BOTMAPBLOCKUNITS) +
    (dy > 0 ? BOTMAPBLOCKUNITS-1 : 0) - y) * (adx = D_abs(adx)) * dy;
   
   // starting block, and pointer to its blocklist structure
   int b = (y / BOTMAPBLOCKUNITS) * botMap->bMapWidth + (x / BOTMAPBLOCKUNITS);
   
   // ending block
   int bend = (((v2.y >> FRACBITS) - miny) / BOTMAPBLOCKUNITS) *
   botMap->bMapWidth + (((v2.x >> FRACBITS) - minx) / BOTMAPBLOCKUNITS);
   
   // delta for pointer when moving across y
   dy *= botMap->bMapWidth;
   
   // deltas for diff inside the loop
   adx *= BOTMAPBLOCKUNITS;
   ady *= BOTMAPBLOCKUNITS;
   
   // Now we simply iterate block-by-block until we reach the end block.
   while((unsigned int) b < tot)    // failsafe -- should ALWAYS be true
   {
      func(b);
      
      // If we have reached the last block, exit
      if(b == bend)
         break;
      
      // Move in either the x or y direction to the next block
      if(diff < 0)
      {
         diff += ady;
         b += dx;
      }
      else
      {
         diff -= adx;
         b += dy;
      }
   }
}

//
// BotMap::getBoxTouchedBlocks
//
// Obtains blocks touched by a rectangular box
//
void BotMap::getBoxTouchedBlocks(fixed_t top, fixed_t bottom,
                                  fixed_t left, fixed_t right,
                                  const std::function<void(int b)> &func) const
{
   
   int xl, xh, yl, yh, bx, by;
   
   xl = (left - bMapOrgX) / BOTMAPBLOCKSIZE;
   xh = (right - bMapOrgX) / BOTMAPBLOCKSIZE;
   yl = (bottom - bMapOrgY) / BOTMAPBLOCKSIZE;
   yh = (top - bMapOrgY) / BOTMAPBLOCKSIZE;
   
   for (bx = xl; bx <= xh; ++bx)
   {
      for (by = yl; by <= yh; ++by)
      {
         func(bx + by * bMapWidth);
      }
   }
}



BotMap::Subsec &BotMap::pointInSubsector(v2fixed_t pos) const
{
   if(numnodes == 0)
   {
      // A node-free map is unambiguous only when it has a single leaf.
      if(ssectors.getLength() == 1)
         return ssectors[0];
      I_Error("BotMap::pointInSubsector: no BSP nodes for %d subsectors\n",
              static_cast<int>(ssectors.getLength()));
   }
   if(numnodes < 0)
      I_Error("BotMap::pointInSubsector: invalid BSP node count %d\n", numnodes);
   if(!nodes)
      I_Error("BotMap::pointInSubsector: BSP node array is missing\n");

   int nodenum = numnodes - 1;
   int depth = 0;
   for(;;)
   {
      if(nodenum & NF_SUBSECTOR)
      {
         const int subsector = nodenum & ~NF_SUBSECTOR;
         if(subsector < 0 || static_cast<size_t>(subsector) >= ssectors.getLength())
            I_Error("BotMap::pointInSubsector: invalid BSP leaf %d\n", subsector);
         return ssectors[subsector];
      }
      if(nodenum < 0 || nodenum >= numnodes || ++depth > numnodes)
         I_Error("BotMap::pointInSubsector: invalid or cyclic BSP node %d\n", nodenum);

      nodenum = nodes[nodenum].child[pointOnSide(pos, nodes[nodenum])];
   }
}

//
// Returns the corner farthest from a source point
//
v2fixed_t BotMap::Subsec::farthestCorner(v2fixed_t fsource) const
{
   const v2double_t source = {M_FixedToDouble(fsource.x), M_FixedToDouble(fsource.y)};
   v2double_t target;
   double maxdist = 0, dist;
   int maxi;
   for(int i = 0; i < nsegs; ++i)
   {
      target.x = M_FixedToDouble(segs[i].v[0]->x);
      target.y = M_FixedToDouble(segs[i].v[0]->y);
      dist = pow(target.x - source.x, 2) + pow(target.y - source.y, 2);
      if(dist > maxdist)
      {
         maxdist = dist;
         maxi = i;
      }
   }
   v2fixed_t ret;
   ret.x = segs[maxi].v[0]->x;
   ret.y = segs[maxi].v[0]->y;
   return ret;
}

int BotMap::pointOnSide(v2fixed_t pos, const Node &node) const
{
   if(!node.dx)
      return pos.x <= node.v.x ? node.dy > 0 : node.dy < 0;
   
   if(!node.dy)
      return pos.y <= node.v.y ? node.dx < 0 : node.dx > 0;

   pos -= node.v;
   
   // Try to quickly decide by looking at sign bits.
   if((node.dy ^ node.dx ^ pos.x ^ pos.y) < 0)
      return (node.dy ^ pos.x) < 0;  // (left is negative)
   // IOANCH: fixed an underflow problem happening when it was FixedMul with
   // >>FRACBITS on a factor
   return FixedMul64(pos.y, node.dx) >= FixedMul64(node.dy, pos.x);
}

//
// BotMap::unsetThingPosition
//
// Unsets a thing's position
//
void BotMap::unsetThingPosition(const Mobj *thing)
{
   if(mobjSecMap.count(thing))
   {
      for (auto it = mobjSecMap[thing].begin(); it != mobjSecMap[thing].end(); ++it)
         (*it)->mobjlist.erase(thing);
      mobjSecMap[thing].makeEmpty();
   }
}

//
// BotMap::setThingPosition
//
// Sets a thing's position
//
void BotMap::setThingPosition(const Mobj *thing)
{
   fixed_t rad = thing->radius + botMap->radius;
   
   fixed_t top = thing->y + rad;
   fixed_t bottom = thing->y - rad;
   fixed_t left = thing->x - rad;
   fixed_t right = thing->x + rad;
   
   bool foundlines = false;
   getBoxTouchedBlocks(top, bottom, left, right, [&](int b)->void
   {
       if (b < 0 || b >= (int)segBlocks.getLength())
           return;
       // Iterate through all segs in the caught block
       for (auto it = segBlocks[b].begin();
           it != segBlocks[b].end(); ++it)
       {
           Seg *sg = *it;
           if (!sg->owner)
               continue;
           if (right <= sg->bbox[BOXLEFT] || left >= sg->bbox[BOXRIGHT] ||
               top <= sg->bbox[BOXBOTTOM] || bottom >= sg->bbox[BOXTOP])
           {
               continue;
           }
           if (B_BoxOnLineSide(top, bottom, left, right, sg->v[0]->x, sg->v[0]->y, sg->dx, sg->dy)
               == -1)
           {

               // if seg crosses thing bbox, add it
               mobjSecMap[thing].add(sg->owner);
               sg->owner->mobjlist.insert(thing);
               foundlines = true;
           }
       }
   });
   
   if(!foundlines)
   {
      // not found any intersections, now it's time to set the pointInSubsector
      Subsec &thingSec = pointInSubsector(v2fixed_t(*thing));
      thingSec.mobjlist.insert(thing);
      mobjSecMap[thing].add(&thingSec);
   }
}

//
// BotMap::operator new
//
// Overloaded to support user
//
void *BotMap::operator new(size_t size, int tag, BotMap **user)
{
   return ZoneObject::operator new(size, tag, (void **)user);
}

//
// ZoneObject::operator delete
//
// Needed
//
void BotMap::operator delete (void *p)
{
   ZoneObject::operator delete(p);
}

//
// ZoneObject::operator delete
//
// Needed
//
void BotMap::operator delete (void *p, int a, BotMap ** b)
{
   ZoneObject::operator delete(p, a, (void**)b);
}

//
// BotMap::canPass
//
// Returns true if one can pass from s1's metasec to s2's
//
/* Defined in b_path.cpp, reset per search, reported beside the visited count. */
extern unsigned g_canPassRej[5];

bool BotMap::canPass(const MetaSector *ms1, const MetaSector *ms2, fixed_t height) const
{
   if (ms1 == ms2)
      return true;
   
   fixed_t flh[2] = { ms1->getFloorHeight(), ms2->getFloorHeight() };
   fixed_t alh[2] = { ms1->getAltFloorHeight(), ms2->getAltFloorHeight() };
   fixed_t clh[2] = { ms1->getCeilingHeight(), ms2->getCeilingHeight() };
   
   /*
    * Count rejections by reason.
    *
    * This is the falsification test for the hypothesis that the search cannot
    * represent a route needing a lift. A lift, seen statically, is a step-up
    * greater than 24 units — reason 1 below. If that reason dominates on the
    * maps where the bot strands itself (E2M1, E1M8) and is rare or absent on
    * E1M6, the hypothesis holds. If it is common on all three, a step-up is
    * normal operation and the cause is elsewhere.
    *
    * Conditions and their order are unchanged, so behaviour is identical; only
    * a reason code and five counters are added. Rate-limited to 1 in 1024
    * because this runs in the inner expansion loop of every search.
    */
   int why = -1;
   if((flh[1] == D_MAXINT && alh[1] == D_MAXINT) || clh[1] == D_MININT)
      why = 0;                                       /* degenerate sector */
   else if(flh[1] - flh[0] > 24 * FRACUNIT && alh[1] - alh[0] > 24 * FRACUNIT)
      why = 1;                                       /* step-up: what a lift looks like */
   else if(clh[1] - flh[0] < height && clh[1] - alh[0] < height)
      why = 2;
   else if(clh[1] - flh[1] < height && clh[1] - alh[1] < height)
      why = 3;
   else if(clh[0] - flh[1] < height && clh[0] - alh[1] < height)
      why = 4;

   if(why >= 0)
   {
      /*
       * Counted, not logged. A cumulative total says nothing on its own -- that
       * was round 45's mistake -- so the search layer zeroes these at the top of
       * each FindNextGoal and reports them beside `visited`. The useful figure is
       * rejections PER SEARCH, which normalises away how much work each map
       * needed, and is what makes E1M6 usable as a control again.
       */
      ++g_canPassRej[why];
      return false;
   }

   return true;
   
}
bool BotMap::canPass(const BSubsec &s1, const BSubsec &s2, fixed_t height) const
{
   const MetaSector* ms1 = s1.msector, *ms2 = s2.msector;

   return canPass(ms1, ms2, height);
}
bool BotMap::canPassNow(const MetaSector *ms1, const MetaSector *ms2,
                        fixed_t height) const
{
   if (ms1 == ms2)
      return true;
   
   fixed_t flh[2] = { ms1->getFloorHeight(), ms2->getFloorHeight() };
   fixed_t clh[2] = { ms1->getCeilingHeight(), ms2->getCeilingHeight() };
   
   if(flh[1] == D_MAXINT || clh[1] == D_MININT)
      return false;
   if(flh[1] - flh[0] > 24 * FRACUNIT)
      return false;
   if(clh[1] - flh[0] < height)
      return false;
   if(clh[1] - flh[1] < height)
      return false;
   if(clh[0] - flh[1] < height)
      return false;
   
   return true;
}
bool BotMap::canPassNow(const BSubsec &s1, const BSubsec &s2, fixed_t height) const
{
   const MetaSector* ms1 = s1.msector, *ms2 = s2.msector;

   return canPassNow(ms1, ms2, height);
}

//
// B_setMobjPositions
//
// Makes sure to have all mobjs registered on the blockmap
//
static void B_setMobjPositions()
{
   for(Thinker *th = thinkercap.next; th != &thinkercap; th = th->next)
   {
      Mobj *mo;
      
      if(!(mo = thinker_cast<Mobj *>(th)))
         continue;
      
      botMap->setThingPosition(mo);
      
   }
}

//
// From a trigger linedef traces hit points from bot subsectors towards it
//
static void B_traceTriggerPoints(const line_t &line, fixed_t range, bool isgun, angle_t dangle)
{
   v2fixed_t mid = (v2fixed_t(*line.v1) + v2fixed_t(*line.v2)) / 2;
   angle_t ang = v2fixed_t(line.dx, line.dy).angle() - ANG90 + dangle;

   struct Intersect
   {
      v2fixed_t v;
      bool hitwall;
   };

   PODCollection<Intersect> intersects;
   divline_t trace = { mid, v2fixed_t::polar(range, ang) };

   // FIXME: uncertainty if trace starts on top of a botmap line. It can or cannot add a
   // nearby push point, useful for activating switches from the top.

   botMap->pathTraverse(trace, [&intersects](const BotMap::Line &line, const divline_t &dl,
                                             fixed_t frac)
   {
      Intersect intersect = {};
      intersect.v = dl.v + dl.dv.fixedmul(frac);

      divline_t wall = divline_t::points(*line.v[0], *line.v[1]);
      int side = P_PointOnDivlineSide(dl.v.x, dl.v.y, &wall);
      if((line.msec[1] == botMap->nullMSec && side == 0) ||
         (line.msec[0] == botMap->nullMSec && side == 1))
      {
         intersect.hitwall = true;
      }

      intersects.add(intersect);
      return true;
   });

   auto addpoint = [&line, mid, isgun](v2fixed_t point)
   {
      BSubsec &ss = botMap->pointInSubsector(point);
      if(ss.linelist.count(&line))
         return;

      // now check that there's no occlusion
      // TODO: polyobjects may move away
      struct Context
      {
         const line_t &line;
         v2fixed_t point;
         bool isgun;
      } context = { line, point, isgun };

      bool pass = CAM_PathTraverse(point.x, point.y, mid.x, mid.y, CAM_ADDLINES, &context,
                                   [](const intercept_t *in, void *parm, const divline_t &trace)
      {
         const Context &context = *static_cast<const Context *>(parm);
         const line_t &line = *in->d.line;
         if(&line == &context.line)
            return true;

         if(context.isgun)
            return !(line.extflags & EX_ML_BLOCKALL) && line.flags & ML_TWOSIDED;
         return !(line.extflags & EX_ML_BLOCKALL) && line.sidenum[1] >= 0;
      });
      if(pass)
         ss.linelist[&line] = point;

   };

   for(auto it = intersects.begin() + 1; it < intersects.end(); ++it)
   {
      auto jt = it - 1;
      if(jt->hitwall)
         continue;

      v2fixed_t midp = it->v / 2 + jt->v / 2;

      addpoint(midp);
   }

   // also add the end point
   // FIXME: this actually must not be empty! Instead it should point in other directions!
   if(!intersects.isEmpty() && !intersects.back().hitwall)
      addpoint(trace.endpoint());
}

//
// B_setSpecLinePositions
//
// Records all special lines on the bot map, so they can be detected by the pathfinder
//
static void B_setSpecLinePositions()
{
//   fixed_t addx, addy, len;
//   int n, j;
//   fixed_t lenx, leny;

   static const angle_t angles[] = { ANG90 / 10, ANG45 + ANG45 / 3 };
   
   for (int i = 0; i < numlines; ++i)
   {
      const line_t &line = lines[i];

      if(EV_IsSwitchSpecial(line))
         B_traceTriggerPoints(line, USERANGE, false, 0);
      else if(EV_IsGunSpecial(line))
      {
         B_traceTriggerPoints(line, MISSILERANGE / 2, true, 0);
         for(angle_t ang: angles)
         {
            B_traceTriggerPoints(line, MISSILERANGE / 2, true, ang);
            B_traceTriggerPoints(line, MISSILERANGE / 2, true, 0 - ang);
         }
         if(line.backsector && line.flags & ML_TWOSIDED)
         {
            B_traceTriggerPoints(line, MISSILERANGE / 2, true, ANG180);
            for(angle_t ang: angles)
            {
               B_traceTriggerPoints(line, MISSILERANGE / 2, true, ANG180 + ang);
               B_traceTriggerPoints(line, MISSILERANGE / 2, true, ANG180 - ang);
            }
         }
      }
   }
}

//
// BotMap::createBlockMap
//
// Creates the blockmap
//
void BotMap::createBlockMap()
{
	fixed_t extend = radius / 2 + 8 * FRACUNIT;

   // Do not trust the level blockmap, it may be optimized. We need the entire level blockmap.
   v2fixed_t min, max;
   B_GetMapBounds(min, max);
   bMapOrgX = min.x - extend;
   bMapOrgY = min.y - extend;
   bMapWidth = (max.x + extend - bMapOrgX) / BOTMAPBLOCKSIZE + 1;
   bMapHeight = (max.y + extend - bMapOrgY) / BOTMAPBLOCKSIZE + 1;

	int bsz = botMap->bMapWidth * botMap->bMapHeight;
	for (int i = 0; i < bsz; ++i)
	{
		// Create botmap finals
		segBlocks.add();
      lineBlocks.add();
	}
}

//
// B_buildBotMapFromScratch
//
// Builds bot map from scratch and saves result to GZip-compressed data
//
static void B_buildTempBotMapFromScratch(fixed_t radius, const char *digest)
{
	// First create the transient bot map
	tempBotMap = new TempBotMap;

	// Generate it
	B_BEGIN_CLOCK
	tempBotMap->generateForRadius(radius);
	B_MEASURE_CLOCK(generateForRadius)
	
	// Move the metasector list to the final bot map
   for (DLListItem<MetaSector> *item = tempBotMap->getMsecList().head; item; item = item->dllNext)
   {
      botMap->metasectors.add(item->dllObject);
   }
	
	// Feed it into GLBSP. botMap will get in turn all needed data
	B_NEW_CLOCK
	B_GLBSP_Start();
	B_MEASURE_CLOCK(B_GLBSP_Start)

	// Prevent tempBotMap from crashing
	tempBotMap->getMsecList().head = nullptr;
	
	// Delete the temp. map
	B_NEW_CLOCK
	delete tempBotMap;
	B_MEASURE_CLOCK(deleteTempBotMap)

}

void BotMap::SpecialIsDoor(SectorTrait::DoorInfo& door, const line_t* line)
{
   int n = line->special;
   door.valid = false;

   const ev_action_t *action = EV_ActionForSpecialOrGen(n);
   if(!action)
      return;

   door.lock = EV_LockDefIDForSpecial(n); // NOTE: parameterized specials are handled below

   static const std::unordered_set<EVActionFunc> basicRemoteDoors = {
      EV_ActionDoorBlazeOpen,
      EV_ActionDoorBlazeRaise,
      EV_ActionOpenDoor,
      EV_ActionRaiseDoor,
      EV_ActionDoLockedDoor
   };

   static const std::unordered_set<EVActionFunc> paramDoors = {
      EV_ActionParamDoorRaise,
      EV_ActionParamDoorOpen,
      EV_ActionParamDoorWaitRaise,
      EV_ActionParamDoorLockedRaise,
   };

   bool tagsback = line->backsector && line->args[0] == line->backsector->tag;
   int gentype;
   int kind;

   door.valid = action->action == EV_ActionVerticalDoor ||
   (basicRemoteDoors.count(action->action) && action->type == &SRActionType && tagsback) ||
   (EV_GenTypeForSpecial(n) == GenTypeDoor &&
   ((kind = (n - GenDoorBase & DoorKind) >> DoorKindShift) == OdCDoor || kind == ODoor) &&
    ((gentype = EV_GenActivationType(n)) == PushMany || (gentype == SwitchMany && tagsback))) ||
   (paramDoors.count(action->action) &&
    (line->extflags & (EX_ML_PLAYER | EX_ML_USE | EX_ML_REPEAT)) ==
    (EX_ML_PLAYER | EX_ML_USE | EX_ML_REPEAT) && (!line->args[0] || tagsback));

   // If it's a parameterized locked door, check lockid from there
   if(action->action == EV_ActionParamDoorLockedRaise)
      door.lock = line->args[3];

   // TODO: add support for pushable doors, but those need a different handling in the non-combat
   // TODO: add non-door ceilings. But for that we need to provide info about destination height.
}

void BotMap::getDoorSectors()
{
   delete[] sectorFlags;
   sectorFlags = new SectorTrait[::numsectors];

    // A sector is a door if:
    // - it has at least two two-sided lines
    // - they all face outside
    // - they all are DR type
    // - they all have the same lockID

   // Check for doors

    for (int i = 0; i < ::numsectors; ++i)
    {
       const sector_t &sec = ::sectors[i];
       PODCollection<const line_t *> doorlines;

       SectorTrait::DoorInfo door = {}, defdoor = {};

        bool typeset = false;
        for (int j = 0; j < sec.linecount; ++j)
        {
            const line_t &line = *sec.lines[j];
            if (!line.backsector)
                continue;
            
            if (line.backsector != &sec)
            {
                // fail
                goto notDoor;
            }
            SpecialIsDoor(door, &line);
            if (!typeset)
            {
                if (!door.valid)
                    goto notDoor;
                typeset = true;
                defdoor = door;
            }
            else if (memcmp(&defdoor, &door, sizeof(door)))
            {
                goto notDoor;
            }

           // line seems valid
           doorlines.add(&line);
        }
        // okay
        sectorFlags[i].door = door;
       sectorFlags[i].doorlines = std::move(doorlines);
    notDoor:
        ;
    }
}

//
// BotMap::cacheToFile
//
// Stores the contents to file, for caching, for later loading
//
void BotMap::cacheToFile(const char* path) const
{
    // Sanity check
   B_Log("BotMap: saving to cache %s", path);

    GZCompression file;
    file.setThrowing(true);
    if (!file.createFile(path, CACHE_BUFFER_SIZE, BufferedFileBase::LENDIAN, CompressLevel_Space))
    {
        C_Printf(FC_ERROR "WARNING: can't create bot map cache file at %s\n", path);
        return;
    }

    // now we write it
   int total = static_cast<int>(numverts + metasectors.getLength() * 2 +
                                numlines + segs.getLength() +
                                ssectors.getLength() + numnodes +
                                segBlocks.getLength() + lineBlocks.getLength());
   int progress = 0;

   V_SetLoading(total, "Caching");
    
    try
    {
        // First, write the version magic
        file.write(BOTMAP_CACHE_MAGIC, strlen(BOTMAP_CACHE_MAGIC));

        // vertices
        file.writeSint32(numverts);
        int i;
        for (i = 0; i < numverts; ++i)
        {
           V_LoadingUpdateTicked(++progress);
            file.writeSint32(vertices[i].x);
            file.writeSint32(vertices[i].y);
        }

        // Build a metasector->index map
        msecIndexMap.clear();
        i = 0;
        for (const auto item : metasectors)
        {
           V_LoadingUpdateTicked(++progress);
            msecIndexMap[item] = i++;
        }

        // metasectors
        file.writeUint32((uint32_t)metasectors.getLength());
       int nullMSecIndex = -1;
       i = 0;
        for (const auto msec : metasectors)
        {
           V_LoadingUpdateTicked(++progress);
            msec->writeToFile(file);
           if(msec == nullMSec)
              nullMSecIndex = i;
           ++i;
        }
       file.writeSint32(nullMSecIndex);

        // lines
        file.writeSint32(numlines);
        for (i = 0; i < numlines; ++i)
        {
           V_LoadingUpdateTicked(++progress);
            file.writeSint32(lines[i].v[0] ? (int32_t)(lines[i].v[0] - vertices) : -1);
            file.writeSint32(lines[i].v[1] ? (int32_t)(lines[i].v[1] - vertices) : -1);
            file.writeSint32(lines[i].msec[0] ? msecIndexMap[lines[i].msec[0]] : -1);
            file.writeSint32(lines[i].msec[1] ? msecIndexMap[lines[i].msec[1]] : -1);
            file.writeSint32(lines[i].specline ? (int32_t)(lines[i].specline - ::lines) : -1);
        }

       file.writeSint32(bMapOrgX);
       file.writeSint32(bMapOrgY);
       file.writeSint32(bMapWidth);
       file.writeSint32(bMapHeight);

        // segs
        file.writeUint32((uint32_t)segs.getLength());
        for (const auto& seg : segs)
        {
           V_LoadingUpdateTicked(++progress);
            file.writeSint32(seg.v[0] ? (int32_t)(seg.v[0] - vertices) : -1);
            file.writeSint32(seg.v[1] ? (int32_t)(seg.v[1] - vertices) : -1);
            file.writeSint32(seg.dx);
            file.writeSint32(seg.dy);
            file.writeSint32(seg.ln ? (int32_t)(seg.ln - lines) : -1);
            file.writeUint8(seg.isback);
            file.writeSint32(seg.partner ? (int32_t)(seg.partner - &segs[0]) : -1);
            file.writeSint32(seg.bbox[0]);
            file.writeSint32(seg.bbox[1]);
            file.writeSint32(seg.bbox[2]);
            file.writeSint32(seg.bbox[3]);
            file.writeSint32(seg.mid.x);
            file.writeSint32(seg.mid.y);
            file.writeSint32(seg.owner ? (int32_t)(seg.owner - &ssectors[0]) : -1);
            file.writeUint32((uint32_t)seg.blocklist.getLength());
            for (auto j : seg.blocklist)
            {
                file.writeSint32(j);
            }
        }

        // ssectors
        file.writeUint32((uint32_t)ssectors.getLength());
        for (const auto& ssector : ssectors)
        {
           V_LoadingUpdateTicked(++progress);
            file.writeSint32(ssector.segs ? (int32_t)(ssector.segs - &segs[0]) : -1);
            file.writeSint32(ssector.msector ? msecIndexMap[ssector.msector] : -1);
            file.writeSint32(ssector.nsegs);
            // mobjlist dynamic
            // linelist dynamic
            file.writeSint32(ssector.mid.x);
            file.writeSint32(ssector.mid.y);
            file.writeUint32((uint32_t)ssector.neighs.getLength());
            for (const auto& neigh : ssector.neighs)
            {
                file.writeSint32(neigh.otherss ? (int32_t)(neigh.otherss - &ssectors[0]) : -1);
                file.writeSint32(neigh.myss ? (int32_t)(neigh.myss - &ssectors[0]) : -1);
                file.writeSint32(neigh.v.x);
                file.writeSint32(neigh.v.y);
                file.writeSint32(neigh.d.x);
                file.writeSint32(neigh.d.y);
                file.writeSint32(neigh.line ? (int32_t)(neigh.line - lines) : -1);
                file.writeSint32(neigh.dist);
            }
        }

        // nodes
        file.writeSint32(numnodes);
        for (i = 0; i < numnodes; ++i)
        {
           V_LoadingUpdateTicked(++progress);
            file.writeSint32(nodes[i].v.x);
            file.writeSint32(nodes[i].v.y);
            file.writeSint32(nodes[i].dx);
            file.writeSint32(nodes[i].dy);
            file.writeSint32(nodes[i].child[0]);
            file.writeSint32(nodes[i].child[1]);
        }

        file.writeUint32((uint32_t)segBlocks.getLength());
        for (const auto& coll : segBlocks)
        {
           V_LoadingUpdateTicked(++progress);
            file.writeUint32((uint32_t)coll.getLength());
            for (const auto pseg : coll)
            {
                file.writeSint32(pseg ? (int32_t)(pseg - &segs[0]) : -1);
            }
        }

       // From 04 onwards
       file.writeUint32((uint32_t)lineBlocks.getLength());
       for(const auto &coll : lineBlocks)
       {
          V_LoadingUpdateTicked(++progress);
          file.writeUint32((uint32_t)coll.getLength());
          for(const auto pline : coll)
          {
             file.writeSint32(pline ? (int32_t)(pline - &lines[0]) : -1);
          }
       }
       // end

        file.writeSint32(radius);

        // mobjSecMap dynamic
        // lineSecMap dynamic
        // livingMonsters dynamic
        // thrownProjectiles dynamic
        // sectorFlags dynamic
        // gunLines dynamic
       file.close();
    }
    catch (const BufferedIOException&)
    {
        C_Printf(FC_ERROR "WARNING: can't write bot map cache file at %s\n", path);
        file.close();

        // try to delete it if it fails in the middle of the write.
        if (remove(path) != 0)
        {
            C_Printf(FC_ERROR "WARNING: can't delete cache file at %s\n", path);
        }
    }
}

//
// BotMap::loadFromCache
//
// Tries to load bot map from a cache file
//
// Three stages:
// 1. Raw reading (reads pointers as row indices and only validates for magic header and dynamically allocated lists)
// 2. Validation (check as many values as possible that they're correct)
// 3. Pointer setup (converts raw indices to actual pointers)
//
void BotMap::loadFromCache(const char* path)
{
#define FAIL() do { delete botMap; botMap = nullptr; return; } while(0)

   B_Log("BotMap: loading from cache %s", path);

    GZExpansion file;
   file.setThrowing(true);
    if (!file.openFile(path, BufferedFileBase::LENDIAN))
    {
       B_Log("Couldn't open file");
        return ;
    }

   int i;
   try
   {
      char magic[9];
      magic[8] = 0;
      file.read(magic, 8);
      if (strcmp(magic, BOTMAP_CACHE_MAGIC))
      {
         return;
      }

      botMap = new (PU_STATIC, nullptr) BotMap;

      unsigned u;
      int32_t i32;
      uint32_t u32;

      file.readSint32T(botMap->numverts);
      if (!B_CheckAllocSize(botMap->numverts))
      {
          FAIL();
      }

      botMap->vertices = estructalloc(Vertex, botMap->numverts);
      for (i = 0; i < botMap->numverts; ++i)
      {
         file.readSint32T(botMap->vertices[i].x);
         file.readSint32T(botMap->vertices[i].y);
      }

      file.readUint32(u32);
      if (!B_CheckAllocSize(u32))
          FAIL();

      MetaSector* msec;
      for (u = 0; u < u32; ++u)
      {
         msec = MetaSector::readFromFile(file);
         if(!msec)
            FAIL();
         botMap->metasectors.add(msec);
      }

      file.readSint32T((uintptr_t&)botMap->nullMSec);

      file.readSint32T(botMap->numlines);
      if (!B_CheckAllocSize(botMap->numlines))
          FAIL();

      botMap->lines = estructalloc(Line, botMap->numlines);
      for (i = 0; i < botMap->numlines; ++i)
      {
          Line& ln = botMap->lines[i];
          file.readSint32T((uintptr_t&)ln.v[0]);
          file.readSint32T((uintptr_t&)ln.v[1]);
          file.readSint32T((uintptr_t&)ln.msec[0]);
          file.readSint32T((uintptr_t&)ln.msec[1]);
          file.readSint32T((uintptr_t&)ln.specline);
      }

      file.readSint32T(botMap->bMapOrgX);
      file.readSint32T(botMap->bMapOrgY);
      file.readSint32T(botMap->bMapWidth);
      file.readSint32T(botMap->bMapHeight);

      file.readUint32(u32);
      if (!B_CheckAllocSize(u32))
          FAIL();

      for(u = 0; u < u32; ++u)
      {
         Seg& sg = botMap->segs.addNew();

         file.readSint32T((uintptr_t&)sg.v[0]);
         file.readSint32T((uintptr_t&)sg.v[1]);
         file.readSint32T(sg.dx);
         file.readSint32T(sg.dy);
         file.readSint32T((uintptr_t&)sg.ln);
         uint8_t tmp;
         file.readUint8T(tmp);
         sg.isback = tmp ? true : false;
         file.readSint32T((uintptr_t&)sg.partner);

         file.readSint32T(sg.bbox[0]);
         file.readSint32T(sg.bbox[1]);
         file.readSint32T(sg.bbox[2]);
         file.readSint32T(sg.bbox[3]);

         file.readSint32T(sg.mid.x);
         file.readSint32T(sg.mid.y);

         file.readSint32T((uintptr_t&)sg.owner);

         uint32_t su32;
         file.readUint32(su32);
         if (!B_CheckAllocSize(su32))
             FAIL();
         for (uint32_t v = 0; v < su32; ++v)
         {
            file.readSint32(i32);
            sg.blocklist.add(i32);
         }
      }

      // ssectors

      file.readUint32(u32);
      if (!B_CheckAllocSize(u32))
         FAIL();

      for(u = 0; u < u32; ++u)
      {
         Subsec& ss = botMap->ssectors.addNew();

         file.readSint32T((uintptr_t&)ss.segs);

         file.readSint32T((uintptr_t&)ss.msector);
         file.readSint32T(ss.nsegs);
         file.readSint32T(ss.mid.x);
         file.readSint32T(ss.mid.y);
         
         uint32_t su32;
         file.readUint32(su32);
         if (!B_CheckAllocSize(su32))
             FAIL();
         for (uint32_t v = 0; v < su32; ++v)
         {
             Neigh& n = ss.neighs.addNew();
             file.readSint32T((uintptr_t&)n.otherss);
             file.readSint32T((uintptr_t&)n.myss);
             file.readSint32T(n.v.x);
             file.readSint32T(n.v.y);
             file.readSint32T(n.d.x);
             file.readSint32T(n.d.y);
             file.readSint32T((uintptr_t&)n.line);
             file.readSint32T(n.dist);
         }
      }

      file.readSint32T(botMap->numnodes);
      if (!B_CheckAllocSize(botMap->numnodes))
          FAIL();
      botMap->nodes = estructalloc(Node, botMap->numnodes);

      for (i = 0; i < botMap->numnodes; ++i)
      {
          Node& n = botMap->nodes[i];
          file.readSint32T(n.v.x);
          file.readSint32T(n.v.y);
          file.readSint32T(n.dx);
          file.readSint32T(n.dy);
          file.readSint32T(n.child[0]);
          file.readSint32T(n.child[1]);
      }

      // Validate the cached BSP before any point lookup walks it.  A valid
      // node-free map has exactly one subsector; otherwise each child must
      // name an in-range node or leaf, and the root-reachable graph must not
      // contain a cycle.
      if(botMap->numnodes == 0)
      {
         if(botMap->ssectors.getLength() != 1)
            FAIL();
      }
      else
      {
         if(!botMap->nodes || !botMap->ssectors.getLength())
            FAIL();

         for(int nodeIndex = 0; nodeIndex < botMap->numnodes; ++nodeIndex)
         {
            for(int side = 0; side < 2; ++side)
            {
               const int child = botMap->nodes[nodeIndex].child[side];
               if(child & NF_SUBSECTOR)
               {
                  const int leaf = child & ~NF_SUBSECTOR;
                  if(leaf < 0 || static_cast<size_t>(leaf) >= botMap->ssectors.getLength())
                     FAIL();
               }
               else if(child < 0 || child >= botMap->numnodes)
                  FAIL();
            }
         }

         struct NodeVisit { int node; int nextSide; };
         std::vector<unsigned char> state(botMap->numnodes, 0);
         std::vector<NodeVisit> stack;
         const int root = botMap->numnodes - 1;
         state[root] = 1;
         stack.push_back({ root, 0 });
         while(!stack.empty())
         {
            NodeVisit &visit = stack.back();
            if(visit.nextSide >= 2)
            {
               state[visit.node] = 2;
               stack.pop_back();
               continue;
            }

            const int child = botMap->nodes[visit.node].child[visit.nextSide++];
            if(child & NF_SUBSECTOR)
               continue;
            if(state[child] == 1)
               FAIL();
            if(state[child] == 0)
            {
               state[child] = 1;
               stack.push_back({ child, 0 });
            }
         }
      }

      file.readUint32(u32);
      if (!B_CheckAllocSize(u32))
          FAIL();
      for (u = 0; u < u32; ++u)
      {
          auto& coll = botMap->segBlocks.addNew();
          uint32_t su32, v;
          file.readUint32(su32);
          if (!B_CheckAllocSize(su32))
              FAIL();
          for (v = 0; v < su32; ++v)
          {
              auto& sg = coll.addNew();
              file.readSint32T((uintptr_t&)sg);
          }
      }

      // From 04 onwards
      file.readUint32(u32);
      if(!B_CheckAllocSize(u32))
         FAIL();
      for(u = 0; u < u32; ++u)
      {
         auto &coll = botMap->lineBlocks.addNew();
         uint32_t su32, v;
         file.readUint32(su32);
         if(!B_CheckAllocSize(su32))
            FAIL();
         for(v = 0; v < su32; ++v)
         {
            auto &ln = coll.addNew();
            file.readSint32T((uintptr_t &)ln);
         }
      }
      // end

      file.readSint32T(botMap->radius);
   }
   catch(const BufferedIOException&)
   {
      FAIL();
   }

   file.close();

   // now it's time to validate all the data
   // metasectors
   for (MetaSector *msec : botMap->metasectors)
   {
      if(!msec->convertIndicesToPointers())
         FAIL();
   }

   if(!B_ConvertPtrToCollItem(botMap->nullMSec, botMap->metasectors,
                              botMap->metasectors.getLength()))
   {
      FAIL();
   }

   // lines
   for (i = 0; i < botMap->numlines; ++i)
   {
      Line& ln = botMap->lines[i];
      if(!B_ConvertPtrToArrayItem(ln.v[0], botMap->vertices, botMap->numverts)
         || !B_ConvertPtrToArrayItem(ln.v[1], botMap->vertices, botMap->numverts)
         || !B_ConvertPtrToCollItem(ln.msec[0], botMap->metasectors, botMap->metasectors.getLength())
         || !B_ConvertPtrToCollItem(ln.msec[1], botMap->metasectors, botMap->metasectors.getLength())
         || !B_ConvertPtrToArrayItem(ln.specline, ::lines, ::numlines))
      {
         FAIL();
      }
   }

   // segs
   for(Seg& sg : botMap->segs)
   {
      if(!B_ConvertPtrToArrayItem(sg.v[0], botMap->vertices, botMap->numverts)
         || !B_ConvertPtrToArrayItem(sg.v[1], botMap->vertices, botMap->numverts)
         || !B_ConvertPtrToArrayItem(sg.ln, botMap->lines, botMap->numlines)
         || !B_ConvertPtrToArrayItem(sg.partner, &botMap->segs[0], botMap->segs.getLength())
         || !B_ConvertPtrToArrayItem(sg.owner, &botMap->ssectors[0], botMap->ssectors.getLength()))
      {
         FAIL();
      }
   }

   // subsecs
   for(Subsec& ss : botMap->ssectors)
   {
      if(!B_ConvertPtrToArrayItem(ss.segs, &botMap->segs[0], botMap->segs.getLength())
         || !B_ConvertPtrToCollItem(ss.msector, botMap->metasectors, botMap->metasectors.getLength()))
      {
         FAIL();
      }
      for (Neigh &n : ss.neighs)
      {
          if (!B_ConvertPtrToArrayItem(n.otherss, &botMap->ssectors[0], botMap->ssectors.getLength())
            || !B_ConvertPtrToArrayItem(n.myss, &botMap->ssectors[0], botMap->ssectors.getLength())
            || !B_ConvertPtrToArrayItem(n.line, botMap->lines, botMap->numlines))
         {
            FAIL();
         }
         // Both subsector endpoints are required for pathfinding.  The cache
         // format also uses -1 for optional pointers, so reject null endpoints
         // here while continuing to allow line-less corner neighbours.
         if(!n.myss || !n.otherss || n.myss != &ss || n.otherss == &ss || n.dist < 0)
            FAIL();
      }
   }

   // segblocks
   for(auto& coll : botMap->segBlocks)
   {
      for(Seg*& sg : coll)
      {
         if(!B_ConvertPtrToArrayItem(sg, &botMap->segs[0], botMap->segs.getLength()))
            FAIL();
      }
   }

   // From 04 onwards
   for(auto &coll : botMap->lineBlocks)
   {
      for(Line *&ln : coll)
      {
         if(!B_ConvertPtrToArrayItem(ln, botMap->lines, botMap->numlines))
            FAIL();
      }
   }
   // end

   // is this it?

#undef FAIL
}

//
// BotMap::addCornerNeighs
//
// Takes care to add corner neighs where two subsectors only join by that
//
void BotMap::addCornerNeighs()
{
    // Lists of neighbours for each subsector
    std::unordered_map<const Subsec *, std::unordered_set<const Subsec *>> ssJoinMap;
    // List of subsectors which have received punctual neighs
    std::unordered_map<const Subsec *, std::unordered_set<const Subsec *>> ssVisitedMap;
    // List of subsectors going into this vertex
    std::unordered_map<const Vertex *, std::unordered_set<Subsec *>> vertSsList;

    for (const Seg& seg : segs)
    {
        // Null is a valid value
        if (seg.partner)
        {
            ssJoinMap[seg.owner].insert(seg.partner->owner);
            ssJoinMap[seg.partner->owner].insert(seg.owner);

            vertSsList[seg.v[0]].insert(seg.partner->owner);
            vertSsList[seg.v[1]].insert(seg.partner->owner);
        }
        vertSsList[seg.v[0]].insert(seg.owner);
        vertSsList[seg.v[1]].insert(seg.owner);
    }

    Neigh n;
    n.line = nullptr;
   n.d = {};

    for (int i = 0; i < numverts; ++i)
    {
        const Vertex &v = vertices[i];
        auto kt = vertSsList.find(&v);
        if (kt == vertSsList.end())
            continue;

        const std::unordered_set<Subsec *> *ssset = &kt->second;
        for (auto it = ssset->begin(); it != ssset->end(); ++it)
        {
            for (auto jt = it; jt != ssset->cend(); ++jt)
            {
                if (jt == it)   // hack to be able to start one step ahead
                    continue;
                // Skip them if neighbours
                if (ssJoinMap[*it].count(*jt) || ssJoinMap[*jt].count(*it))
                    continue;
                // Add neighs, if not already
                if (!ssVisitedMap[*it].count(*jt))
                {
                    ssVisitedMap[*it].insert(*jt);

                    n.otherss = *jt;
                    n.myss = *it;
                   n.v = v2fixed_t(v);
                    n.dist = ((*jt)->mid - n.v).sqrtabs() + (n.v - (*it)->mid).sqrtabs();
                    (*it)->neighs.add(n);
                }
                if (!ssVisitedMap[*jt].count(*it))
                {
                    ssVisitedMap[*jt].insert(*it);

                    n.otherss = *it;
                    n.myss = *jt;
                   n.v = v2fixed_t(v);
                    n.dist = ((*jt)->mid - n.v).sqrtabs() + (n.v - (*it)->mid).sqrtabs();
                    (*jt)->neighs.add(n);
                }
            }
        }
    }
}

//
// Verify and repair cached/generated subsector representatives once per map.
// A BotMap leaf can have a discontinuous segment chain; its shoelace centroid
// then need not lie in that leaf. Clip the leaf's local bounding box by its BSP
// half-planes, verify the centroid through the exact tree lookup, and use only
// bounded verified fallbacks for rounding/degenerate cases.
//
bool BotMap::hasValidMid(const Subsec &subsector) const
{
   return g_validSubsectorMids.count(&subsector) != 0;
}

void BotMap::repairSubsectorMids()
{
   g_validSubsectorMids.clear();
   const size_t subsectorCount = ssectors.getLength();
   std::vector<unsigned char> changed(subsectorCount, 0);
   unsigned valid = 0, repaired = 0, unresolved = 0;
   unsigned invalidEdges = 0;

   const uintptr_t subsectorBase = subsectorCount ?
      reinterpret_cast<uintptr_t>(&ssectors[0]) : 0;
   const size_t subsectorBytes = subsectorCount * sizeof(Subsec);
   const auto subsectorIndex = [=](const Subsec *subsector, size_t &index)
   {
      if(!subsector || !subsectorCount)
         return false;
      const uintptr_t address = reinterpret_cast<uintptr_t>(subsector);
      if(address < subsectorBase || address - subsectorBase >= subsectorBytes ||
         (address - subsectorBase) % sizeof(Subsec))
         return false;
      index = (address - subsectorBase) / sizeof(Subsec);
      return true;
   };

   const size_t lineCount = numlines > 0 ? static_cast<size_t>(numlines) : 0;
   const uintptr_t lineBase = lineCount && lines ?
      reinterpret_cast<uintptr_t>(lines) : 0;
   const size_t lineBytes = lineCount * sizeof(Line);
   const auto isMapLine = [=](const Line *line)
   {
      if(!line || !lineBase || !lineCount)
         return false;
      const uintptr_t address = reinterpret_cast<uintptr_t>(line);
      return address >= lineBase && address - lineBase < lineBytes &&
             (address - lineBase) % sizeof(Line) == 0;
   };

   bool hasVertexBounds = numverts > 0 && vertices;
   fixed_t minVertexX = D_MAXINT, minVertexY = D_MAXINT;
   fixed_t maxVertexX = D_MININT, maxVertexY = D_MININT;
   for(int i = 0; hasVertexBounds && i < numverts; ++i)
   {
      minVertexX = emin(minVertexX, vertices[i].x);
      minVertexY = emin(minVertexY, vertices[i].y);
      maxVertexX = emax(maxVertexX, vertices[i].x);
      maxVertexY = emax(maxVertexY, vertices[i].y);
   }
   const auto hasMapEdgeGeometry = [=](const Neigh &neigh)
   {
      if(!hasVertexBounds)
         return false;
      const long long endX = static_cast<long long>(neigh.v.x) + neigh.d.x;
      const long long endY = static_cast<long long>(neigh.v.y) + neigh.d.y;
      return neigh.v.x >= minVertexX && neigh.v.x <= maxVertexX &&
             neigh.v.y >= minVertexY && neigh.v.y <= maxVertexY &&
             endX >= minVertexX && endX <= maxVertexX &&
             endY >= minVertexY && endY <= maxVertexY;
   };

   const auto sanitizeNeighbors = [this, &changed, &invalidEdges, &subsectorIndex,
                                   &isMapLine, &hasMapEdgeGeometry](void)
   {
      for(size_t ownerIndex = 0; ownerIndex < ssectors.getLength(); ++ownerIndex)
      {
         Subsec &owner = ssectors[ownerIndex];
         size_t edgeIndex = 0;
         while(edgeIndex < owner.neighs.getLength())
         {
            Neigh &neigh = owner.neighs[edgeIndex];
            size_t from = 0, to = 0;
            if(!subsectorIndex(neigh.myss, from) ||
               !subsectorIndex(neigh.otherss, to) ||
               from != ownerIndex || to == ownerIndex || neigh.dist < 0 ||
               (neigh.line && !isMapLine(neigh.line)) ||
               !hasMapEdgeGeometry(neigh) ||
               !hasValidMid(*neigh.myss) || !hasValidMid(*neigh.otherss))
            {
               owner.neighs.erase(edgeIndex);
               ++invalidEdges;
               continue;
            }

            if(changed[from] || changed[to])
            {
               const v2fixed_t edgeMid = neigh.v + neigh.d / 2;
               neigh.dist = (neigh.myss->mid - edgeMid).sqrtabs() +
                            (neigh.otherss->mid - edgeMid).sqrtabs();
            }
            ++edgeIndex;
         }
      }
   };

   // A missing BSP is safe only for the trivial one-leaf map. Do this before
   // any point lookup: pointInSubsector has no geometry to traverse otherwise.
   if(numnodes <= 0 || !nodes)
   {
      if(numnodes == 0 && subsectorCount == 1)
      {
         g_validSubsectorMids.insert(&ssectors[0]);
         ++valid;
      }
      else
         unresolved = static_cast<unsigned>(subsectorCount);
      sanitizeNeighbors();
      fprintf(stderr, "BotMap: representative points valid=%u repaired=%u unresolved=%u total=%u invalidEdges=%u\n",
              valid, repaired, unresolved, static_cast<unsigned>(subsectorCount), invalidEdges);
      return;
   }

   for(size_t ssIndex = 0; ssIndex < ssectors.getLength(); ++ssIndex)
   {
      Subsec &ss = ssectors[ssIndex];
      const auto belongs = [this, &ss](v2fixed_t point)
      {
         return &pointInSubsector(point) == &ss;
      };

      if(belongs(ss.mid))
      {
         g_validSubsectorMids.insert(&ss);
         ++valid;
         continue;
      }
      if(!ss.segs || ss.nsegs <= 0)
      {
         ++unresolved;
         continue;
      }

      fixed_t minx = D_MAXINT, miny = D_MAXINT;
      fixed_t maxx = D_MININT, maxy = D_MININT;
      long long sumx = 0, sumy = 0;
      int pointCount = 0;
      for(int i = 0; i < ss.nsegs; ++i)
      {
         const Seg &seg = ss.segs[i];
         for(const Vertex *vertex : seg.v)
         {
            if(!vertex)
               continue;
            minx = emin(minx, vertex->x);
            miny = emin(miny, vertex->y);
            maxx = emax(maxx, vertex->x);
            maxy = emax(maxy, vertex->y);
            sumx += vertex->x;
            sumy += vertex->y;
            ++pointCount;
         }
      }
      if(!pointCount || minx == D_MAXINT || miny == D_MAXINT)
      {
         ++unresolved;
         continue;
      }

      const fixed_t expand = FRACUNIT;
      const fixed_t clipMinX = minx - expand;
      const fixed_t clipMinY = miny - expand;
      const fixed_t clipMaxX = maxx + expand;
      const fixed_t clipMaxY = maxy + expand;

      struct PathStep
      {
         const Node *node;
         int side;
      };
      std::vector<PathStep> path;
      const int targetSS = static_cast<int>(ssIndex);
      const auto findPath = [this, targetSS, &path](auto &&self, int child, int depth) -> bool
      {
         if(child & NF_SUBSECTOR)
            return (child & ~NF_SUBSECTOR) == targetSS;
         if(depth > numnodes || child < 0)
            return false;
         if(child >= numnodes)
            return false;
         const Node &node = nodes[child];
         for(int side = 0; side < 2; ++side)
         {
            path.push_back({ &node, side });
            if(self(self, node.child[side], depth + 1))
               return true;
            path.pop_back();
         }
         return false;
      };

      bool foundPoint = false;
      v2fixed_t point{};
      if(findPath(findPath, numnodes - 1, 0))
      {
         struct PointD { double x, y; };
         std::vector<PointD> polygon = {
            { M_FixedToDouble(clipMinX), M_FixedToDouble(clipMinY) },
            { M_FixedToDouble(clipMaxX), M_FixedToDouble(clipMinY) },
            { M_FixedToDouble(clipMaxX), M_FixedToDouble(clipMaxY) },
            { M_FixedToDouble(clipMinX), M_FixedToDouble(clipMaxY) },
         };

         for(const PathStep &step : path)
         {
            const double nx = M_FixedToDouble(step.node->v.x);
            const double ny = M_FixedToDouble(step.node->v.y);
            const double dx = M_FixedToDouble(step.node->dx);
            const double dy = M_FixedToDouble(step.node->dy);
            const double sign = step.side ? 1.0 : -1.0;
            const auto signedDistance = [=](PointD p)
            {
               return sign * (dx * (p.y - ny) - dy * (p.x - nx));
            };
            std::vector<PointD> clipped;
            clipped.reserve(polygon.size() + 2);
            constexpr double epsilon = 1.0e-7;
            for(size_t i = 0; i < polygon.size(); ++i)
            {
               const PointD a = polygon[i];
               const PointD b = polygon[(i + 1) % polygon.size()];
               const double da = signedDistance(a);
               const double db = signedDistance(b);
               const bool insideA = da >= -epsilon;
               const bool insideB = db >= -epsilon;
               if(insideA && insideB)
                  clipped.push_back(b);
               else if(insideA && !insideB)
               {
                  const double t = da / (da - db);
                  clipped.push_back({ a.x + (b.x - a.x) * t,
                                      a.y + (b.y - a.y) * t });
               }
               else if(!insideA && insideB)
               {
                  const double t = da / (da - db);
                  clipped.push_back({ a.x + (b.x - a.x) * t,
                                      a.y + (b.y - a.y) * t });
                  clipped.push_back(b);
               }
            }
            polygon.swap(clipped);
            if(polygon.size() < 3)
               break;
         }

         if(polygon.size() >= 3)
         {
            double twiceArea = 0.0, cx = 0.0, cy = 0.0;
            for(size_t i = 0; i < polygon.size(); ++i)
            {
               const PointD a = polygon[i];
               const PointD b = polygon[(i + 1) % polygon.size()];
               const double cross = a.x * b.y - b.x * a.y;
               twiceArea += cross;
               cx += (a.x + b.x) * cross;
               cy += (a.y + b.y) * cross;
            }
            if(std::abs(twiceArea) > 1.0e-9)
            {
               point = { M_DoubleToFixed(cx / (3.0 * twiceArea)),
                         M_DoubleToFixed(cy / (3.0 * twiceArea)) };
               foundPoint = belongs(point);
            }
            if(!foundPoint)
            {
               double sx = 0.0, sy = 0.0;
               for(const PointD p : polygon) { sx += p.x; sy += p.y; }
               point = { M_DoubleToFixed(sx / polygon.size()),
                         M_DoubleToFixed(sy / polygon.size()) };
               foundPoint = belongs(point);
            }
         }
      }

      const auto tryPoint = [&](v2fixed_t candidate)
      {
         if(candidate.x < clipMinX || candidate.x > clipMaxX ||
            candidate.y < clipMinY || candidate.y > clipMaxY || !belongs(candidate))
            return false;
         point = candidate;
         foundPoint = true;
         return true;
      };
      if(!foundPoint)
      {
         // The local box center is a cheap, deterministic fallback.
         const v2fixed_t boxCenter { minx + (maxx - minx) / 2,
                                     miny + (maxy - miny) / 2 };
         tryPoint(boxCenter);
      }
      if(!foundPoint)
      {
         // Average the actual boundary vertices; membership remains the gate.
         tryPoint({ static_cast<fixed_t>(sumx / pointCount),
                    static_cast<fixed_t>(sumy / pointCount) });
      }
      if(!foundPoint)
      {
         // Try both sides of each segment, with offsets limited to the box.
         const fixed_t offsets[] = { FRACUNIT / 4, FRACUNIT / 2, FRACUNIT,
                                     2 * FRACUNIT, 4 * FRACUNIT,
                                     8 * FRACUNIT, 16 * FRACUNIT };
         for(int i = 0; i < ss.nsegs && !foundPoint; ++i)
         {
            const Seg &seg = ss.segs[i];
            if(!seg.v[0] || !seg.v[1])
               continue;
            const v2fixed_t delta = *seg.v[1] - *seg.v[0];
            const fixed_t length = delta.sqrtabs();
            if(length <= 0)
               continue;
            const v2fixed_t center = *seg.v[0] + delta / 2;
            for(const fixed_t offset : offsets)
            {
               const v2fixed_t normal {
                  static_cast<fixed_t>(-static_cast<long long>(delta.y) * offset / length),
                  static_cast<fixed_t>( static_cast<long long>(delta.x) * offset / length),
               };
               if(tryPoint(center + normal) || tryPoint(center - normal))
                  break;
            }
         }
      }
      if(!foundPoint && clipMaxX > clipMinX && clipMaxY > clipMinY)
      {
         // Bounded 7x7 interior grid for concave or rounding-sensitive leaves.
         for(int ix = 1; ix <= 7 && !foundPoint; ++ix)
         {
            for(int iy = 1; iy <= 7 && !foundPoint; ++iy)
            {
               const fixed_t x = clipMinX + static_cast<fixed_t>(
                  static_cast<long long>(clipMaxX - clipMinX) * ix / 8);
               const fixed_t y = clipMinY + static_cast<fixed_t>(
                  static_cast<long long>(clipMaxY - clipMinY) * iy / 8);
               tryPoint({ x, y });
            }
         }
      }

      if(foundPoint)
      {
         ss.mid = point;
         g_validSubsectorMids.insert(&ss);
         changed[ssIndex] = 1;
         ++repaired;
      }
      else
         ++unresolved;
   }

   sanitizeNeighbors();

   fprintf(stderr, "BotMap: representative points valid=%u repaired=%u unresolved=%u total=%u invalidEdges=%u\n",
           valid, repaired, unresolved, static_cast<unsigned>(subsectorCount), invalidEdges);
}

//
// B_BuildBotMap
//
// The main call to build bot map
//
void BotMap::Build()
{

	// Check for hash existence
	char* digest = g_levelHash.digestToString();
   qstring hashFileName("botmap-");
   hashFileName << digest << ".cache";
   qstring oldHashFileName(hashFileName);   // the old, uncompressed file needs to be deleted.
   hashFileName << ".gz";   // add the gz extension

   const char *oldfile = D_CheckAutoDoomPathFile(oldHashFileName.constPtr(), false);
   if (oldfile)
   {
       B_Log("Deleting old uncompressed cache file %s...", oldHashFileName.constPtr());
       if (remove(oldfile) < 0)
       {
           B_Log("WARNING: couldn't remove it (error %d: %s)", errno, strerror(errno));
       }
   }

   B_Log("Looking for level cache %s...", hashFileName.constPtr());
   const char* fpath = D_CheckAutoDoomPathFile(hashFileName.constPtr(), false);

   if (fpath)
   {
       // Try building from it
       BotMap::loadFromCache(fpath);
       if (botMap)
           botMap->changeTag(PU_LEVEL);
   }

   bool writeCache = false;
   if (!fpath || !botMap)
   {
       writeCache = true;
       // Create the BotMap
       B_BEGIN_CLOCK
           botMap = new (PU_LEVEL, nullptr) BotMap;
       B_MEASURE_CLOCK(newBotMap)

       fixed_t radius = mobjinfo[players[consoleplayer].pclass->type]->radius;
       botMap->radius = radius;

       // Create blockmap
       B_NEW_CLOCK
       botMap->createBlockMap();
       B_MEASURE_CLOCK(createBlockMap)

	   B_Log("Level cache not found or invalid");
	   B_buildTempBotMapFromScratch(radius, digest);
       B_NEW_CLOCK
       botMap->addCornerNeighs();
       B_MEASURE_CLOCK(addCornerNeighs)
   }

   // Do this after either path so old BOTMAP13 caches and fresh maps receive
   // identical membership checks. New cache files store the verified points.
   botMap->repairSubsectorMids();
   if(writeCache)
      botMap->cacheToFile(M_SafeFilePath(g_autoDoomPath, hashFileName.constPtr()));
   efree(digest);

   // init validstuff
   VALID_ALLOC(botMap->validLines, botMap->numlines);

   // Place all mobjs on it
   B_setMobjPositions();
   
   // Place all special lines on it
   B_setSpecLinePositions();

   // Find all doors
   botMap->getDoorSectors();
}

// EOF

