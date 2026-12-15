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
//      Bot path structure. Closely set to either A* or Dijkstra algorithm,
//      but can always be modified.
//
//-----------------------------------------------------------------------------

#include <queue>
#include <vector>
#include "../z_zone.h"

#include "b_path.h"
#include "../d_player.h"
#include "../e_things.h"
#include "../ev_specials.h"
#include "../p_maputl.h"
#include "../p_spec.h"
#include "../r_state.h"

////////////////////////////////////////////////////////////////////////////////
//
// Public methods
//
////////////////////////////////////////////////////////////////////////////////

//
// PathFinder::FindNextGoal
//
// Uses a search for the nearest goal (not knowing where to go)
// It uses Dijkstra graph search, needed because of varying subsector sizes.
//
/* Rejection counts by reason, per search. See canPass in b_botmap.cpp. */
unsigned g_canPassRej[5] = {0, 0, 0, 0, 0};
/*
 * Of the refusals, how many sit on a line that carries a special?
 *
 * This is the defect question from round 47. A step-up refusal is correct for a
 * wall or a ledge and wrong if the line is a lift, a rising floor or a door --
 * canPass reads only static heights and cannot see that the floor moves. If
 * refusals-on-specials are zero, the bot is behaving correctly and E1M8/E2M1 are
 * genuinely untraversable. If they are not, the search is refusing transitions the
 * map provides a way across.
 */
unsigned g_canPassRejOnSpecial = 0;
unsigned g_canPassRejOnPlain = 0;

bool PathFinder::FindNextGoal(v2fixed_t pos, BotPath& path, bool urgent,
                              bool(*isGoal)(const BSubsec&, BotPathEnd&, void*),
                              void* parm, bool(*canTraverse)(const BNeigh&, void*), unsigned visitLimit)
{
    HeapEntry nhe;
    /* Zeroed here so the counts describe THIS search, not the process lifetime. */
    for(int i = 0; i < 5; ++i) g_canPassRej[i] = 0;
    g_canPassRejOnSpecial = g_canPassRejOnPlain = 0;
    m_dijkHeap.makeEmpty<true>();

    const BSubsec* first = &m_map->ssectors[0];
    
    //compare.o = this;
    //compare.first = first;
    
    db[1].IncrementValidcount();

   const BSubsec& source = m_map->pointInSubsector(pos);

    path.start = pos;

    //const BSubsec** front = db[1].ssqueue;
    //const BSubsec** back = db[1].ssqueue;
    BotPathEnd coord;

    int index = (int)(&source - first);

   db[1].items[index].visit = db[1].validcount;
   db[1].items[index].prev = nullptr;
   db[1].items[index].dist = 0;
   db[1].items[index].pos = pos;

    nhe.ss = &source;
    nhe.dist = 0;
    m_dijkHeap.add(nhe);

//    std::push_heap(front, back, compare);
    const BSubsec* t;
    const BNeigh* n;
    path.inv.makeEmpty<true>();
   path.sss.clear();
    const TeleItem* bytele;
    fixed_t tentative;

   m_urgent = urgent;

//    std::make_heap(front, back, compare);
    fixed_t founddist;
    /*
     * Count what the search actually reached.
     *
     * Feeds the classification of a failure, which decides the fix: a search
     * that visits every subsector and finds no goal means the navigation graph
     * does not connect the level (a bot-map problem), while a search that stops
     * early or rejects candidates means the goal predicate is at fault (a
     * b_think problem). Those are different bugs in different files, and
     * `stuck=2` with `replans=2` in the field report is consistent with either.
     */
    unsigned visited = 0;
    while (!m_dijkHeap.isEmpty() && (!visitLimit || visited < visitLimit))
    {
        ++visited;
        std::pop_heap(m_dijkHeap.begin(), m_dijkHeap.end());
        t = m_dijkHeap.back().ss;    // get the extracted one
        founddist = m_dijkHeap.pop().dist;
        if (founddist != db[1].items[t - first].dist)
            continue;
        
        if (isGoal(*t, coord, parm))
        {
            /*
             * Log the reachable-set size on the SUCCESS path, so the failing map
             * has a control to be compared against. All the evidence so far is
             * from E1M8 alone -- a failing system with nothing beside it -- which
             * is why four mechanisms were proposed and only the comparative test
             * settled one. One number per map makes the contrast concrete.
             */
            {
                static unsigned okCount = 0;
                if((++okCount & 1023u) == 1u)
                    fprintf(stderr, "DoomScape: FindNextGoal succeeded after visiting "
                                    "%u of %u subsectors (success #%u)\n",
                            visited, (unsigned)m_map->ssectors.getLength(), okCount);
            }
            path.last = t;
            path.end = coord;
           path.sss.insert(t);
            for (;;)
            {
                n = db[1].items[t - first].prev;
                if (!n)
                    break;
                path.inv.add(n);
               path.sss.insert(n->myss);
                t = n->myss;
            }
            return true;
        }
        
        for (const BNeigh& neigh : t->neighs)
        {
            if (canTraverse && !canTraverse(neigh, parm))
                continue;
            // Distance shall be from centre of source to middle of seg
            
            bytele = checkTeleportation(neigh);
            index = (int)(neigh.otherss - first);
            if (bytele)
            {
                index = (int)(bytele->ss - first);

               fixed_t newdist;
//               if(m_urgent)
               {
                  v2fixed_t org = db[1].items[t - first].pos;
                  v2fixed_t proj = B_ProjectionOnSegment(org, neigh.v, neigh.d, 0);
                  newdist = (proj - org).sqrtabs();
               }
//               else
//                  newdist = (t->mid - neigh.v - neigh.d / 2).sqrtabs();

               tentative = getAdjustedDistance(db[1].items[t - first].dist, newdist, t);
                
                if (db[1].items[index].visit != db[1].validcount ||
                    tentative < db[1].items[index].dist)
                {
                    pushSubsectorToHeap(neigh, index, *bytele->ss, tentative, bytele->v);
                }
            }
            else
            {
                // Hack to make the edge subsectors (which are never 'simple') less attractive to the pathfinder.
                // Needed because the bot tends to easily fall off ledges because it chooses the subsector
                // closest to the edge.
                // FIXME: Still needs improvement.
//                if(!msec->isInstanceOf(RTTI(SimpleMSector)))
//                {
//                    tentative = db[1].ssdist[t - first] + 2 * neigh.dist;
//                }
//                else

               fixed_t newdist;
               v2fixed_t proj;
//               if(m_urgent)
               {
                  v2fixed_t org = db[1].items[t - first].pos;
                  proj = B_ProjectionOnSegment(org, neigh.v, neigh.d, 0);
                  newdist = (proj - org).sqrtabs();
               }
//               else
//               {
//                  newdist = neigh.dist;
//                  proj = neigh.otherss->mid;
//               }
               tentative = getAdjustedDistance(db[1].items[t - first].dist, newdist, t);
                
                const bool passable =
                    m_map->canPass(*t, *neigh.otherss, m_player->mo->height);
                if((db[1].items[index].visit != db[1].validcount ||
                    tentative < db[1].items[index].dist) && passable)
                {
                    pushSubsectorToHeap(neigh, index, *neigh.otherss, tentative, proj);
                }
                else if(!passable)
                {
                    /* Refused: classify by whether the line offers a way across. */
                    if(neigh.line && neigh.line->specline && neigh.line->specline->special)
                        ++g_canPassRejOnSpecial;
                    else
                        ++g_canPassRejOnPlain;
                }
            }
        }
    }
    /*
     * Rate-limited deliberately: m_searchstage reached 1814, so this failure can
     * recur ~1800 times a minute, and logging each would bury the log it is
     * meant to inform. One line in 256 is ~7 a minute — enough to characterise
     * the failure, not enough to drown it.
     */
    {
        static unsigned failCount = 0;
        if((++failCount & 255u) == 1u)
        {
            /*
             * No map-wide scan. Removed in round 50.
             *
             * objOfInterest is not a predicate -- in DeepCheckLosses mode it
             * ERASES from m_deepAvailSsectors every time it is called. Scanning
             * 1191 subsectors per failure burst, at ~47 bursts a second, mutated
             * the bot's own state continuously: the instrument built to measure
             * the search was changing it.
             *
             * It is also unnecessary. The result it was added for -- that the
             * refusals ARE the frontier -- follows from the loop structure
             * (canPass is only ever called with a popped, i.e. reached,
             * subsector as its source) and needed no scan at all. What is kept
             * here is measured from canPass and the loop counter, neither of
             * which has side effects.
             */
            fprintf(stderr, "DoomScape: FindNextGoal failed after visiting %u of %u "
                            "subsectors; canPass rejects step-up=%u degen=%u "
                            "headroom=%u/%u/%u on-special=%u plain=%u (failure #%u)\n",
                    visited, (unsigned)m_map->ssectors.getLength(),
                    g_canPassRej[1], g_canPassRej[0],
                    g_canPassRej[2], g_canPassRej[3], g_canPassRej[4],
                    g_canPassRejOnSpecial, g_canPassRejOnPlain,
                    failCount);
        }
    }
    return false;
}

void PathFinder::pushSubsectorToHeap(const BNeigh& neigh, int index, const BSubsec& ss,
                                     fixed_t tentative, v2fixed_t pos)
{
    db[1].items[index].visit = db[1].validcount;
    db[1].items[index].prev = &neigh;
    db[1].items[index].dist = tentative;
   db[1].items[index].pos = pos;

    HeapEntry &nhe = m_dijkHeap.addNew();
    nhe.dist = tentative;
    nhe.ss = &ss;
    std::push_heap(m_dijkHeap.begin(), m_dijkHeap.end());
}

//
// PathFinder::AvailableGoals
//
// Looks for any goals from point X. Uses simple breadth first search.
// Returns all the good subsectors into the collection
// Uses a function for criteria.
//
bool PathFinder::AvailableGoals(const BSubsec& source,
                                std::unordered_set<const BSubsec*>* dests,
                                PathResult(*isGoal)(const BSubsec&, void*),
                                void* parm)
{
    db[0].IncrementValidcount();

    const BSubsec** front = db[0].ssqueue;
    const BSubsec** back = db[0].ssqueue;

    const BSubsec* first = &m_map->ssectors[0];
    db[0].items[&source - first].visit = db[0].validcount;
    *back++ = &source;
    const BSubsec* t;
    PathResult res;
    const TeleItem* bytele;
    while (front < back)
    {
       I_Assert(front - db[0].ssqueue < (ptrdiff_t)db[0].sscount, "Front sscoount error: %d >= %u!\n",
                eindex(front - db[0].ssqueue), db[0].sscount);
        t = *front++;
        res = isGoal(*t, parm);
        if (res == PathAdd && dests)
            dests->insert(t);
        else if (res == PathDone)
            return true;
        for (const BNeigh& neigh : t->neighs)
        {
            bytele = checkTeleportation(neigh);
            if (bytele)
            {
                if (db[0].items[bytele->ss - first].visit != db[0].validcount)
                {
                    db[0].items[bytele->ss - first].visit = db[0].validcount;
                   I_Assert(back - db[0].ssqueue < (ptrdiff_t)db[0].sscount,
                            "Back sscoount tele error: %d >= %u!\n", eindex(back - db[0].ssqueue),
                            db[0].sscount);
                    *back++ = bytele->ss;
                }
            }
            else if (db[0].items[neigh.otherss - first].visit != db[0].validcount
                && m_map->canPass(*t, *neigh.otherss, m_player->mo->height))
            {
                db[0].items[neigh.otherss - first].visit = db[0].validcount;
               I_Assert(back - db[0].ssqueue < (ptrdiff_t)db[0].sscount, "Back sscoount error: %d >= %u!\n",
                        eindex(back - db[0].ssqueue), db[0].sscount);
                *back++ = neigh.otherss;
            }
        }
    }

    return false;
}

//
// Adjusts distance if the sector is painful
//
fixed_t PathFinder::getAdjustedDistance(fixed_t base, fixed_t add, const BSubsec *t) const
{
   fixed_t tentative = 0;
   int factor = 1;

   const sector_t *sector = t->msector->getFloorSector();
   if(enable_nuke && !m_urgent && sector->damage > 0 &&
      (!m_player->powers[pw_ironfeet] || sector->damageflags & SDMG_IGNORESUIT))
   {
      if(sector->damagemask <= 0)
         factor = sector->damage * 32;
      else
         factor = sector->damage * 32 / sector->damagemask;
      if(factor < 1)
         factor = 1;
   }
   tentative = base + add * factor;
   if(tentative < 0) // overflow case
      return D_MAXINT;
   return tentative;
}

//
// PathFinder::checkTeleportation
//
// Checks whether neigh is a teleportation separator. Returns a corresponding
// TeleItem if so, nullptr otherwise.
//
const PathFinder::TeleItem* PathFinder::checkTeleportation(const BNeigh& neigh)
{
    const BotMap::Line* bline = neigh.line;
    if (!bline 
        || !bline->specline 
        || (neigh.d.x ^ bline->specline->dx) < 0 
        || (neigh.d.y ^ bline->specline->dy) < 0
        || !m_map->canPass(*neigh.myss, *neigh.otherss, m_player->mo->height))
    {
        return nullptr;
    }
   const line_t &line = *bline->specline;
   if(EV_IsNonPlayerSpecial(line))
      return nullptr;
   TeleportSpecInfo info = EV_IsTeleportationSpecial(line);

   if(!info)
        return nullptr;

   // TODO: add support for advanced teles
   if(info.type != TeleportSpecInfo::spot || info.tid)
   {
      /*
       * Count the refusals, because this line decides reachability.
       *
       * Everything else in this investigation is eliminated: the search explores
       * ~1010 of 1191 subsectors on E1M8, 19 subsectors satisfy isGoal
       * map-wide, and none of the 19 is in the reached set. This is the one
       * place the search declines to traverse something it recognises, and its
       * own TODO says the support is missing.
       *
       * The test is comparative and costs one run per map: if this fires on E1M8
       * and not on E1M6, the refusal is doing the damage. If it fires on both
       * equally, it is not the differentiator and the cause is elsewhere.
       *
       * Rate-limited: this sits in the inner expansion loop.
       */
      static unsigned refused = 0;
      if((++refused & 63u) == 1u)
         fprintf(stderr, "DoomScape: advanced tele refused (#%u)\n", refused);
      return nullptr;
   }

    // Now we have our ways

    if (!m_teleCache.count(&line))
    {
        // CODE LARGELY COPIED FROM EV_Teleport
        for (int i = -1; (i = P_FindSectorFromTag(info.tag, i)) >= 0;)
        {
            for (Thinker *thinker = thinkercap.next; thinker != &thinkercap; thinker = thinker->next)
            {
               const Mobj *m;
                if (!(m = thinker_cast<Mobj *>(thinker)))
                    continue;
                if (m->type == E_ThingNumForDEHNum(MT_TELEPORTMAN) &&
                    m->subsector->sector - ::sectors == i)
                {
                    TeleItem ti;
                    ti.v = v2fixed_t(*m);
                    ti.ss = &botMap->pointInSubsector(ti.v);
                    m_teleCache[&line] = ti;
                    return &m_teleCache[&line];
                }
            }
        }
    }
    else
    {
        return &m_teleCache[&line];
    }

    return nullptr;
}

//
// PathFinder::DataBox::IncrementValidcount
//
// Must be called to update validcount and ensure correct data sets
//
void PathFinder::DataBox::IncrementValidcount()
{   
    if (sscount != o->m_map->ssectors.getLength())
    {
       sscount = (unsigned)o->m_map->ssectors.getLength();
       size_t s = sscount * sizeof(*items);
       items = erealloc(decltype(items), items, s);
       memset(items, 0, s);
        validcount = 0;

        ssqueue = erealloc(decltype(ssqueue), ssqueue, sscount * sizeof(*ssqueue));
    }
    ++validcount;
    if (!validcount)  // wrap around: reset former validcounts!
       for(unsigned i = 0; i < sscount; ++i)
          items[i].visit = static_cast<unsigned short>(-1);
}

//
// Does a breadth-first (neighbourhood-based, but not distance-aware) search
// from a starting subsector ahead.
//
// There are two functions to use here:
//  passfunc(): returns true if neigh can be passed (usually by a player).
//  scanfunc(): returns true if subsector has goal.
// Both functions can capture external parameters, so it's feasible to return
// false from scanfunc() but still use it to gather data.
//
bool B_FindBreadthFirst(const BSubsec &first,
                        std::function<bool(const BNeigh &)> &&passfunc,
                        std::function<bool(const BSubsec &)> &&scanfunc)
{
   std::queue<const BSubsec *> q;
   std::vector<bool> visited;
   visited.resize(botMap->ssectors.getLength());

   const BSubsec &fss = botMap->ssectors[0];

   q.push(&first);
   visited[&first - &fss] = true;
   while(!q.empty())
   {
      const BSubsec *ss = q.front();
      q.pop();
      if(scanfunc(*ss))
         return true;
      for(const auto &neigh : ss->neighs)
      {
         if(!passfunc(neigh))
            continue;
         const BSubsec *nss = neigh.otherss;
         if(visited[nss - &fss])
            continue;
         q.push(nss);
         visited[nss - &fss] = true;
      }
   }
   return false;
}

// EOF

