// Emacs style mode select   -*- C++ -*-
//-----------------------------------------------------------------------------
//
// Copyright (C) 2013 James Haley et al.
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
//--------------------------------------------------------------------------
//
// DESCRIPTION:
//      Archiving: SaveGame I/O.
//
//-----------------------------------------------------------------------------

#include "z_zone.h"
#include "i_system.h"
#include "../zlib/zlib.h"

#ifdef _WIN32
#  include <io.h>
#else
#  include <unistd.h>
#endif

#include "a_small.h"
#include "acs_intr.h"
#include "am_map.h"
#include "autodoom/b_botmap.h"
#include "c_io.h"
#include "d_dehtbl.h"
#include "d_event.h"
#include "d_gi.h"
#include "d_main.h"
#include "d_net.h"
#include "doomstat.h"
#include "e_edf.h"
#include "e_inventory.h"
#include "e_player.h"
#include "e_weapons.h"
#include "g_dmflag.h"
#include "g_game.h"
#include "m_argv.h"
#include "m_buffer.h"
#include "m_random.h"
#include "p_info.h"
#include "p_maputl.h"
#include "p_spec.h"
#include "p_tick.h"
#include "p_saveg.h"
#include "p_enemy.h"
#include "p_xenemy.h"
#include "p_portal.h"
#include "p_hubs.h"
#include "p_skin.h"
#include "p_setup.h"
#include "r_draw.h"
#include "r_main.h"
#include "r_state.h"
#include "s_musinfo.h"
#include "s_sndseq.h"
#include "st_stuff.h"
#include "v_misc.h"
#include "v_video.h"
#include "version.h"
#include "w_levels.h"
#include "w_wad.h"

// Pads save_p to a 4-byte boundary
//  so that the load/save works on SGI&Gecko.
// #define PADSAVEP()    do { save_p += (4 - ((int) save_p & 3)) & 3; } while (0)

// sf: uncomment above for sgi and gecko if you want then
// this makes for smaller savegames
#define PADSAVEP()      {}

//=============================================================================
//
// Basic IO
//

//
// Constructs a SaveArchive object in saving mode.
//
SaveArchive::SaveArchive(OutBuffer *pSaveFile) 
   : savefile(pSaveFile), loadfile(nullptr), read_save_version(0)
{
   if(!pSaveFile)
      I_Error("SaveArchive: created a save file without a valid OutBuffer\n");
}

//
// Constructs a SaveArchive object in loading mode.
//
SaveArchive::SaveArchive(InBuffer *pLoadFile)
   : savefile(nullptr), loadfile(pLoadFile), read_save_version(0)
{
   if(!pLoadFile)
      I_Error("SaveArchive: created a load file without a valid InBuffer\n");
}

//
// Writes/reads strings with a fixed maximum length, which should be 
// null-extended prior to the call.
//
void SaveArchive::archiveCString(char *str, size_t maxLen)
{
   if(savefile)
      savefile->write(str, maxLen);
   else
      loadfile->read(str, maxLen);
}

//
// Writes/reads a C string with prepended length field.
// When reading, the result is returned in a calloc'd buffer.
//
void SaveArchive::archiveLString(char *&str, size_t &len)
{
   if(savefile)
   {
      if(str)
      {
         if(!len)
            len = strlen(str) + 1;

         archiveSize(len);
         savefile->write(str, len);
      }
      else
         savefile->writeUint32(0);
   }
   else
   {
      archiveSize(len);
      if(len != 0)
      {
         str = ecalloc(char *, 1, len);
         loadfile->read(str, len);
      }
      else
         str = nullptr;
   }
}

//
// Attempts to read save version, returning false if it fails
//
bool SaveArchive::readSaveVersion()
{
   char vread[VERSIONSIZE];

   if(!loadfile)
      I_Error("SaveArchive::readSaveVersion: cannot read version if not loading file!\n");

   archiveCString(vread, VERSIONSIZE);

   if(!strncmp(vread, "MBF ", 4))
   {
      const long tempver = strtol(vread + 4, nullptr, 10);
      if(tempver != 401)
      {
         C_Printf(FC_ERROR "Warning: Save too old to be read (pre 4.01.00)!\a");
         return false;
      }

      read_save_version = 0;
   }
   else if(strncmp(vread, "EE", 2))
   {
      C_Printf(FC_ERROR "Warning: unsupported save format!\a"); // blah...
      return false;
   }
   else
      loadfile->readSint32(read_save_version);

   return true;
}

//
// Writes save version
//
void SaveArchive::writeSaveVersion()
{
   char vread[VERSIONSIZE];

   if(!savefile)
      I_Error("SaveArchive::writeSaveVersion: cannot save version if not writing file!\n");

   savefile->writeSint32(WRITE_SAVE_VERSION);
}

//
// Writes a C string with prepended length field. Do not call when loading!
// Instead you must call archiveLString.
//
void SaveArchive::writeLString(const char *str, size_t len)
{
   if(savefile)
   {
      if(!len)
         len = strlen(str) + 1;

      archiveSize(len);
      savefile->write(str, len);
   }
   else
      I_Error("SaveArchive::writeLString: cannot deserialize!\n");
}

#define SAVE_MIN_SIZEOF_SIZE_T 4
#define SAVE_MAX_SIZEOF_SIZE_T 8

//
// Archive a size_t
//
void SaveArchive::archiveSize(size_t &value)
{
   static_assert(sizeof(size_t) == SAVE_MIN_SIZEOF_SIZE_T || 
                 sizeof(size_t) == SAVE_MAX_SIZEOF_SIZE_T, "Unsupported sizeof(size_t)");

   uint64_t uv = uint64_t(value);
   if(savefile)
      savefile->writeUint64(uv);
   else
   {
      loadfile->readUint64(uv);
#if SIZE_MAX < UINT64_MAX
      if(uv > SIZE_MAX)
         I_Error("Cannot load save game: size_t value out of range on this platform\n");
#endif
      value = size_t(uv);
   }
}

//
// IO operators
//

SaveArchive &SaveArchive::operator << (int32_t &x)
{
   if(savefile)
      savefile->writeSint32(x);
   else
      loadfile->readSint32(x);

   return *this;
}

SaveArchive &SaveArchive::operator << (uint32_t &x)
{
   if(savefile)
      savefile->writeUint32(x);
   else
      loadfile->readUint32(x);

   return *this;
}

SaveArchive &SaveArchive::operator << (int16_t &x)
{
   if(savefile)
      savefile->writeSint16(x);
   else
      loadfile->readSint16(x);

   return *this;
}

SaveArchive &SaveArchive::operator << (uint16_t &x)
{
   if(savefile)
      savefile->writeUint16(x);
   else
      loadfile->readUint16(x);

   return *this;
}

SaveArchive &SaveArchive::operator << (int8_t &x)
{
   if(savefile)
      savefile->writeSint8(x);
   else
      loadfile->readSint8(x);

   return *this;
}

SaveArchive &SaveArchive::operator << (uint8_t &x)
{
   if(savefile)
      savefile->writeUint8(x);
   else
      loadfile->readUint8(x);

   return *this;
}

SaveArchive &SaveArchive::operator << (bool &x)
{
   if(savefile)
      savefile->writeUint8((uint8_t)x);
   else
   {
      uint8_t temp;
      loadfile->readUint8(temp);
      x = !!temp;
   }

   return *this;
}

SaveArchive &SaveArchive::operator << (float &x)
{
   // FIXME/TODO: Fix non-portable IO.
   if(savefile)
      savefile->write(&x, sizeof(x));
   else
      loadfile->read(&x, sizeof(x));

   return *this;
}

SaveArchive &SaveArchive::operator << (double &x)
{
   // FIXME/TODO: Fix non-portable IO.
   if(savefile)
      savefile->write(&x, sizeof(x));
   else
      loadfile->read(&x, sizeof(x));

   return *this;
}

// Swizzle a serialized sector_t pointer.
SaveArchive &SaveArchive::operator << (sector_t *&s)
{
   int32_t sectornum;

   if(savefile)
   {
      sectornum = int32_t(s - sectors);
      savefile->writeSint32(sectornum);
   }
   else
   {
      loadfile->readSint32(sectornum);
      if(sectornum < 0 || sectornum >= numsectors)
      {
         I_Error("SaveArchive: sector num %d out of range\n",
                 sectornum);
      }
      s = &sectors[sectornum];
   }

   return *this;
}

// Serialize a swizzled line_t pointer.
SaveArchive &SaveArchive::operator << (line_t *&ln)
{
   int32_t linenum = -1;

   if(savefile)
   {
      if(ln)
         linenum = int32_t(ln - lines);
      savefile->writeSint32(linenum);
   }
   else
   {
      loadfile->readSint32(linenum);
      if(linenum == -1) // Some line pointers can be nullptr
         ln = nullptr;
      else if(linenum < 0 || linenum >= numlines)
      {
         I_Error("SaveArchive: line num %d out of range\n", linenum);
      }
      else
         ln = &lines[linenum];
   }

   return *this;
}

// Serialize a spectransfer_t structure (contained in many thinkers)
SaveArchive &SaveArchive::operator << (spectransfer_t &st)
{
   *this << st.damage << st.damageflags << st.leakiness << st.damagemask
         << st.damagemod << st.flags << st.newspecial;
   
   return *this;
}

// Serialize a mapthing_t structure
SaveArchive &SaveArchive::operator << (mapthing_t &mt)
{
   // ioanch 20151218: add extended options
   *this << mt.angle << mt.height << mt.next << mt.options << mt.extOptions
         << mt.recordnum << mt.special << mt.tid << mt.type
         << mt.x << mt.y << mt.healthModifier;

   P_ArchiveArray<int>(*this, mt.args, NUMMTARGS);

   return *this;
}

// Serialize an inventory_t structure
SaveArchive &SaveArchive::operator << (inventoryslot_t &slot)
{
   *this << slot.amount << slot.item;
   return *this;
}

// Serializes a vector
SaveArchive &SaveArchive::operator << (v2fixed_t &vec)
{
   *this << vec.x << vec.y;
   return *this;
}

// Serialize a z plane reference
SaveArchive &SaveArchive::operator << (zrefs_t &zref)
{
   *this << zref.floor << zref.ceiling << zref.dropoff << zref.secfloor << zref.secceil
         << zref.passfloor << zref.passceil;
   return *this;
}

//=============================================================================
//
// Thinker Enumeration
//

static unsigned int num_thinkers; // number of thinkers in level being archived

static Thinker **thinker_p;  // killough 2/14/98: Translation table

// sf: made these into separate functions
//     for FraggleScript saving object ptrs too

static void P_FreeThinkerTable()
{
   efree(thinker_p);    // free translation table
   thinker_p = nullptr;
}

static void P_NumberThinkers()
{
   Thinker *th;
   
   num_thinkers = 0; // init to 0
   
   // killough 2/14/98:
   // count the number of thinkers, and mark each one with its index, using
   // the prev field as a placeholder, since it can be restored later.

   // haleyjd 11/26/10: Replaced with virtual enumeration facility
   
   for(th = thinkercap.next; th != &thinkercap; th = th->next)
   {
      th->setOrdinal(num_thinkers + 1);
      if(th->getOrdinal() == num_thinkers + 1) // if accepted, increment
         ++num_thinkers;
   }
}

static void P_DeNumberThinkers()
{
   Thinker *th;

   for(th = thinkercap.next; th != &thinkercap; th = th->next)
      th->setOrdinal(0);
}

// 
// P_NumForThinker
//
// Get the mobj number from the mobj.
//
unsigned int P_NumForThinker(Thinker *th)
{
   return th ? th->getOrdinal() : 0; // 0 == nullptr
}

//
// P_ThinkerForNum
//
Thinker *P_ThinkerForNum(unsigned int n)
{
   return n <= num_thinkers ? thinker_p[n] : nullptr;
}

//=============================================================================
//
// Game World Saving and Loading
//

//
// P_ArchivePSprite
//
// haleyjd 12/06/10: Archiving for psprites
//
static void P_ArchivePSprite(SaveArchive &arc, pspdef_t &pspr)
{
   arc << pspr.sx << pspr.sy << pspr.tics << pspr.trans;

   if(arc.isSaving())
   {
      int statenum = pspr.state ? pspr.state->index : -1;
      arc << statenum;
   }
   else
   {
      int statenum = -1;
      arc << statenum;
      if(statenum != -1) // TODO: bounds-check!
         pspr.state = states[statenum];
      else
         pspr.state = nullptr;
      pspr.backupPosition();
   }
}

//
// Recursively save weapon counters
//
static void P_saveWeaponCounters(SaveArchive &arc, WeaponCounterNode *node)
{
   if(arc.isSaving())
   {
      if(node->left)
         P_saveWeaponCounters(arc, node->left);
      if(node->right)
         P_saveWeaponCounters(arc, node->right);
      arc.writeLString(E_WeaponForID(node->key)->name);
      for(int &counter : *node->object)
         arc << counter;
   }
}

//
// Load all the weapon counters if there are any
// TODO: This function is kinda ugly, probably could be rewritten
//
static void P_loadWeaponCounters(SaveArchive &arc, player_t &p)
{
   int numCounters;

   delete p.weaponctrs;
   p.weaponctrs = new WeaponCounterTree();
   arc << numCounters;
   if(numCounters)
   {
      WeaponCounter *weaponCounters = estructalloc(WeaponCounter, numCounters);
      for(int i = 0; i < numCounters; i++)
      {
         size_t len;
         char *className = nullptr;

         arc.archiveLString(className, len);
         weaponinfo_t *wp = E_WeaponForName(className);
         if(!wp)
            I_Error("P_loadWeaponCounters: weapon '%s' not found\n", className);
         WeaponCounter &wc = weaponCounters[i];
         for(int &counter : wc)
            arc << counter;
         p.weaponctrs->insert(wp->id, &wc);
      }
   }
}

//
// P_ArchivePlayers
//
static void P_ArchivePlayers(SaveArchive &arc)
{
   for(int i = 0; i < MAXPLAYERS; i++)
   {
      // TODO: hub logic
      if(playeringame[i])
      {
         int j;
         player_t &p = players[i];

         arc << p.playerstate  << p.cmd.actions     << p.cmd.angleturn
             << p.cmd.chatchar << p.cmd.consistency << p.cmd.forwardmove
             << p.cmd.look     << p.cmd.sidemove    << p.viewz
             << p.viewheight   << p.deltaviewheight << p.bob
             << p.pitch        << p.momx            << p.momy
             << p.health       << p.armorpoints     << p.armorfactor
             << p.armordivisor << p.totalfrags      << p.extralight
             << p.cheats       << p.refire          << p.killcount
             << p.itemcount    << p.secretcount     << p.didsecret
             << p.damagecount  << p.bonuscount      << p.fixedcolormap
             << p.colormap     << p.quake           << p.jumptime
             << p.inv_ptr;

         int inventorySize;
         if(arc.isSaving())
         {
            int numCounters, slotIndex;
            size_t noLen = 0;

            inventorySize = E_GetInventoryAllocSize();
            arc << inventorySize;

            // Save ready and pending weapon via string
            if(p.readyweapon)
               arc.writeLString(p.readyweapon->name);
            else
               arc.archiveSize(noLen);
            if(p.pendingweapon)
               arc.writeLString(p.pendingweapon->name);
            else
               arc.archiveSize(noLen);

            slotIndex = p.readyweaponslot != nullptr ? p.readyweaponslot->slotindex : 0;
            arc << slotIndex;
            slotIndex = p.pendingweaponslot != nullptr ? p.pendingweaponslot->slotindex : 0;
            arc << slotIndex;

            // Save numcounters, then counters if there's a need to
            numCounters = p.weaponctrs->numNodes();
            arc << numCounters;
            if(numCounters)
               P_saveWeaponCounters(arc, p.weaponctrs->root); // Recursively save
         }
         else
         {
            int slotIndex;
            char *className = nullptr;
            size_t len;

            arc << inventorySize;
            if(inventorySize != E_GetInventoryAllocSize())
               I_Error("P_ArchivePlayers: inventory size mismatch\n");

            // Load ready and pending weapon via string
            arc.archiveLString(className, len);
            if(estrnonempty(className) && !(p.readyweapon = E_WeaponForName(className)))
               I_Error("P_ArchivePlayers: readyweapon '%s' not found\n", className);
            arc.archiveLString(className, len);
            if(estrnonempty(className) && !(p.pendingweapon = E_WeaponForName(className)))
               I_Error("P_ArchivePlayers: pendingweapon '%s' not found\n", className);

            arc << slotIndex;
            p.readyweaponslot = E_FindEntryForWeaponInSlotIndex(&p, p.readyweapon, slotIndex);
            arc << slotIndex;
            if(p.pendingweapon != nullptr)
               p.pendingweaponslot = E_FindEntryForWeaponInSlotIndex(&p, p.pendingweapon, slotIndex);

            // Load counters if there's a need to
            P_loadWeaponCounters(arc, p);
         }
         P_ArchiveArray<inventoryslot_t>(arc, p.inventory, inventorySize);

         for(int &power : p.powers)
            arc << power;

         for(j = 0; j < MAXPLAYERS; j++)
            arc << p.frags[j];

         for(pspdef_t &psprite : p.psprites)
            P_ArchivePSprite(arc, psprite);

         arc.archiveCString(p.name, 20);

         if(arc.isLoading())
         {
            // will be set when unarc thinker
            p.mo          = nullptr;
            p.attacker    = nullptr;
            p.skin        = nullptr;
            p.pclass      = nullptr;
            p.attackdown  = AT_NONE; // sf, MaxW
            p.usedown     = false;   // sf
            p.cmd.buttons = 0;       // sf
            p.prevviewz   = p.viewz;
            p.prevpitch   = p.pitch;
         }
      }
   }
}

// haleyjd 08/30/09: lightning engine variables
extern int NextLightningFlash;
extern int LightningFlash;
extern int LevelSky;
extern int LevelTempSky;

//
// P_ArchiveWorld
//
// Saves dynamic properties of sectors, lines, and sides.
//
static void P_ArchiveWorld(SaveArchive &arc)
{
   int       i;
   sector_t *sec;
   line_t   *li;
   side_t   *si;

   // do sectors
   for(i = 0, sec = sectors; i < numsectors; ++i, ++sec)
   {
      // killough 10/98: save full floor & ceiling heights, including fraction
      // haleyjd: save the friction information too
      // haleyjd 03/04/07: save colormap indices
      // haleyjd 12/28/08: save sector flags
      // haleyjd 08/30/09: intflags
      // haleyjd 03/02/09: save sector damage properties
      // haleyjd 08/30/09: save floorpic/ceilingpic as ints

      arc << sec->srf.floor.height << sec->srf.ceiling.height
          << sec->friction << sec->movefactor
          << sec->topmap << sec->midmap << sec->bottommap
          << sec->flags << sec->intflags
          << sec->damage << sec->damageflags << sec->leakiness << sec->damagemask
          << sec->damagemod
          << sec->srf.floor.pic << sec->srf.ceiling.pic
          << sec->lightlevel << sec->oldlightlevel
          << sec->srf.floor.lightdelta << sec->srf.ceiling.lightdelta
          << sec->special << sec->tag; // needed?   yes -- transfer types -- killough

      if(arc.isLoading())
      {
         // jff 2/22/98 now three thinker fields, not two
         sec->srf.ceiling.data = nullptr;
         sec->srf.floor.data = nullptr;
         sec->soundtarget  = nullptr;

         // SoM: update the heights
         P_SetFloorHeight(sec, sec->srf.floor.height);
         P_SetCeilingHeight(sec, sec->srf.ceiling.height);
      }
   }

   // do lines
   for(i = 0, li = lines; i < numlines; ++i, ++li)
   {
      int j;

      arc << li->flags << li->special << li->tag
          << li->args[0] << li->args[1] << li->args[2] << li->args[3] << li->args[4];

      if((arc.saveVersion() >= 1))
         arc << li->extflags;

      for(j = 0; j < 2; j++)
      {
         if(li->sidenum[j] != -1)
         {
            si = &sides[li->sidenum[j]];
            
            // killough 10/98: save full sidedef offsets,
            // preserving fractional scroll offsets
            
            arc << si->textureoffset << si->rowoffset
                << si->toptexture << si->bottomtexture << si->midtexture;
         }
      }
   }

   // killough 3/26/98: Save boss brain state
   arc << brain.easy;

   // haleyjd 08/30/09: save state of lightning engine
   arc << NextLightningFlash << LightningFlash << LevelSky << LevelTempSky;

   // ioanch: musinfo stuff
   S_MusInfoArchive(arc);
}

//
// Dynamically alterable EMAPINFO stuff
//
static void P_ArchiveLevelInfo(SaveArchive &arc)
{
   arc << LevelInfo.airControl << LevelInfo.airFriction << LevelInfo.gravity <<
          LevelInfo.skyDelta << LevelInfo.sky2Delta;
}

//
// Sound Targets
//
static void P_ArchiveSoundTargets(SaveArchive &arc)
{
   int i;

   // killough 9/14/98: save soundtargets
   if(arc.isSaving())
   {
      for(i = 0; i < numsectors; i++)
      {
         Mobj *target = sectors[i].soundtarget;
         unsigned int ordinal = 0;
         if(target)
         {
            // haleyjd 11/03/06: We must check for P_MobjThinker here as well,
            // or player corpses waiting for deferred removal will be saved as
            // raw pointer values instead of twizzled numbers, causing a crash
            // on savegame load!
            ordinal = target->getOrdinal();
         }
         arc << ordinal;
      }
   }
   else
   {
      for(i = 0; i < numsectors; i++)
      {
         Mobj *target;
         unsigned int ordinal = 0;
         arc << ordinal;

         if((target = thinker_cast<Mobj *>(P_ThinkerForNum(ordinal))))
            P_SetNewTarget(&sectors[i].soundtarget, target);
         else
            sectors[i].soundtarget = nullptr;
      }
   }
}

//
// Thinkers
//

#define tc_end "TC_END"

//
// P_RemoveAllThinkers
//
static void P_RemoveAllThinkers()
{
   Thinker *th;

   // FIXME/TODO: This leaks all mobjs til the next level by calling
   // Thinker::InitThinkers. This should really be handled more 
   // uniformly with a virtual method.

   // remove all the current thinkers
   for(th = thinkercap.next; th != &thinkercap; )
   {
      Thinker *next = th->next;

      if(th->isInstanceOf(RTTI(Mobj)))
         th->remove();
      else
         delete th;
      
      th = next;
   }

   // Clear out the list
   Thinker::InitThinkers();
}

//
// P_ArchiveThinkers
//
// 2/14/98 killough: substantially modified to fix savegame bugs
//
static void P_ArchiveThinkers(SaveArchive &arc)
{
   Thinker *th;

   // first, save or load count of enumerated thinkers
   arc << num_thinkers;

   if(arc.isSaving())
   {
      // save off the current thinkers
      for(th = thinkercap.next; th != &thinkercap; th = th->next)
      {
         if(th->shouldSerialize())
            th->serialize(arc);
      }

      // add a terminating marker
      arc.writeLString(tc_end);
   }
   else
   {
      char *className = nullptr;
      size_t len;
      unsigned int idx = 1; // Start at index 1, as 0 means nullptr
      Thinker::Type *thinkerType;
      Thinker     *newThinker;

      // allocate thinker table
      thinker_p = ecalloc(Thinker **, num_thinkers+1, sizeof(Thinker *));

      // clear out the thinker list
      P_RemoveAllThinkers();

      while(1)
      {
         if(className)
            efree(className);

         // Get the next class name
         arc.archiveLString(className, len);

         // Find the ThinkerType matching this name
         if(!(thinkerType = RTTIObject::FindTypeCls<Thinker>(className)))
         {
            if(!strcmp(className, tc_end))
               break; // Reached end of thinker list
            else 
               I_Error("Unknown tclass %s in savegame\n", className);
         }

         // Too many thinkers?!
         if(idx > num_thinkers) 
            I_Error("P_ArchiveThinkers: too many thinkers in savegame\n");

         // Create a thinker of the appropriate type and load it
         newThinker = thinkerType->newObject();
         newThinker->serialize(arc);

         // Put it in the table
         thinker_p[idx++] = newThinker;

         // Add it
         newThinker->addThinker();
      }

      // Now, call deswizzle to fix up mutual references between thinkers, such
      // as mobj targets/tracers and ACS triggers.
      for(th = thinkercap.next; th != &thinkercap; th = th->next)
         th->deSwizzle();

      // killough 3/26/98: Spawn icon landings:
      // haleyjd  3/30/03: call P_InitThingLists
      P_InitThingLists();
   }

   // Do sound targets
   P_ArchiveSoundTargets(arc);
}

//
// killough 11/98
//
// Same as P_SetTarget() in p_tick.c, except that the target is nullified
// first, so that no old target's reference count is decreased (when loading
// savegames, old targets are indices, not really pointers to targets).
//
void P_SetNewTarget(Mobj **mop, Mobj *targ)
{
   *mop = nullptr;
   P_SetTarget<Mobj>(mop, targ);
}

//
// P_ArchiveRNG
//
// killough 2/16/98: save/restore random number generator state information
//
static void P_ArchiveRNG(SaveArchive &arc)
{
   arc << rng.rndindex << rng.prndindex;

   P_ArchiveArray<unsigned int>(arc, rng.seed, NUMPRCLASS);
}

//
// P_ArchiveMap
//
// killough 2/22/98: Save/restore automap state
//
static void P_ArchiveMap(SaveArchive &arc)
{
   arc << automapactive << followplayer << automap_grid << markpointnum;

   if(arc.isSaving())
   {
      if(markpointnum)
         for(int i = 0; i < markpointnum; i++)
            arc << markpoints[i].x << markpoints[i].y << markpoints[i].groupid;
   }
   else
   {
      if(automapactive)
         AM_Start();

      if(markpointnum)
      {
         while(markpointnum >= markpointnum_max)
         {
            markpointnum_max = markpointnum_max ? markpointnum_max * 2 : 16;
            markpoints = erealloc(markpoint_t *, markpoints,
               sizeof *markpoints * markpointnum_max);
         }

         for(int i = 0; i < markpointnum; i++)
            arc << markpoints[i].x << markpoints[i].y << markpoints[i].groupid;
      }
   }
}

///////////////////////////////////////////////////////////////////////////////
// 
// haleyjd 03/26/06: PolyObject saving code
//

static void P_ArchivePolyObj(SaveArchive &arc, polyobj_t *po)
{
   int id = 0;
   angle_t angle = 0;
   PointThinker pt;

   // nullify all polyobject thinker pointers;
   // the thinkers themselves will fight over who gets the field
   // when they first start to run.
   if(arc.isLoading())
      po->thinker = nullptr;

   if(arc.isSaving())
   {
      id         = po->id;
      angle      = po->angle;
      pt.x       = po->spawnSpot.x;
      pt.y       = po->spawnSpot.y;
      pt.z       = po->spawnSpot.z;
      pt.groupid = po->spawnSpot.groupid;
   }
   arc << id << angle;

   // Thinker::serialize won't read its own name so we need to do that here.
   if(arc.isLoading())
   {
      char *className = nullptr;
      size_t len = 0;
      
      arc.archiveLString(className, len);

      if(!className || strncmp(className, "PointThinker", len))
         I_Error("P_ArchivePolyObj: no PointThinker for polyobject");
   }

   pt.serialize(arc);

   // if the object is bad or isn't in the id hash, we can do nothing more
   // with it, so return now
   if(arc.isLoading())
   {
      if((po->flags & POF_ISBAD) || po != Polyobj_GetForNum(po->id))
         return;

      // rotate and translate polyobject
      Polyobj_MoveOnLoad(po, angle, pt.x, pt.y);
   }
}

static void P_ArchivePolyObjects(SaveArchive &arc)
{
   // save number of polyobjects
   if(arc.isSaving())
      arc << numPolyObjects;
   else
   {
      int numSavedPolys = 0;

      arc << numSavedPolys;

      if(numSavedPolys != numPolyObjects)
         I_Error("P_UnArchivePolyObjects: polyobj count inconsistency\n");
   }

   for(int i = 0; i < numPolyObjects; ++i)
      P_ArchivePolyObj(arc, &PolyObjects[i]);
}

/*******************************
                SCRIPT SAVING
 *******************************/

// This comment saved for nostalgia purposes:

// haleyjd 11/23/00: Here I sit at 4:07 am on Thanksgiving of the
// year 2000 attempting to finish up a rewrite of the FraggleScript
// higher architecture. ::sighs::
//

//============================================================================
//
// haleyjd 10/17/06: Sound Sequences
//

static void P_ArchiveSndSeq(SaveArchive &arc, SndSeq_t *seq)
{
   unsigned int twizzle;

   // save name of EDF sequence
   arc.archiveCString(seq->sequence->name, 33);

   // twizzle command pointer
   twizzle = static_cast<unsigned>(seq->cmdPtr - seq->sequence->commands);
   arc << twizzle;

   // save origin type
   arc << seq->originType;

   // depending on origin type, either save the origin index (sector or polyobj
   // number), or an Mobj number. This differentiation is necessary because 
   // degenMobj are not covered by mobj numbering.
   switch(seq->originType)
   {
   case SEQ_ORIGIN_SECTOR_F:
   case SEQ_ORIGIN_SECTOR_C:
   case SEQ_ORIGIN_POLYOBJ:
      arc << seq->originIdx;
      break;
   case SEQ_ORIGIN_OTHER:
      twizzle = P_NumForThinker(seq->origin); // it better be a normal Mobj here!
      arc << twizzle;
      break;
   default:
      I_Error("P_ArchiveSndSeq: unknown sequence origin type %d\n", 
              seq->originType);
   }

   // save basic data
   arc << seq->delayCounter << seq->volume << seq->attenuation << seq->flags;
}

static void P_UnArchiveSndSeq(SaveArchive &arc)
{
   SndSeq_t  *newSeq;
   sector_t  *s;
   polyobj_t *po;
   Mobj      *mo;
   int twizzle = 0;
   char name[33];

   // allocate a new sound sequence
   newSeq = estructalloctag(SndSeq_t, 1, PU_LEVEL);

   // get corresponding EDF sequence
   arc.archiveCString(name, 33);

   if(!(newSeq->sequence = E_SequenceForName(name)))
   {
      I_Error("P_UnArchiveSndSeq: unknown EDF sound sequence %s archived\n", 
              name);
   }

   newSeq->currentSound = nullptr; // not currently playing a sound

   // reset command pointer
   arc << twizzle;
   newSeq->cmdPtr = newSeq->sequence->commands + twizzle;

   // get origin type
   arc << newSeq->originType;

   // get twizzled origin index
   arc << twizzle;

   // restore pointer to origin
   switch(newSeq->originType)
   {
   case SEQ_ORIGIN_SECTOR_F:
      s = sectors + twizzle;
      newSeq->originIdx = twizzle;
      newSeq->origin = &s->soundorg;
      break;
   case SEQ_ORIGIN_SECTOR_C:
      s = sectors + twizzle;
      newSeq->originIdx = twizzle;
      newSeq->origin = &s->csoundorg;
      break;
   case SEQ_ORIGIN_POLYOBJ:
      if(!(po = Polyobj_GetForNum(twizzle)))
      {
         I_Error("P_UnArchiveSndSeq: origin at unknown polyobject %d\n", 
                 twizzle);
      }
      newSeq->originIdx = po->id;
      newSeq->origin = &po->spawnSpot;
      break;
   case SEQ_ORIGIN_OTHER:
      mo = thinker_cast<Mobj *>(P_ThinkerForNum((unsigned int)twizzle));
      newSeq->originIdx = -1;
      newSeq->origin = mo;
      break;
   default:
      I_Error("P_UnArchiveSndSeq: corrupted savegame (originType = %d)\n",
              newSeq->originType);
   }

   // restore delay counter, volume, attenuation, and flags
   arc << newSeq->delayCounter << newSeq->volume << newSeq->attenuation
       << newSeq->flags;

   // remove looping flag if present
   newSeq->flags &= ~SEQ_FLAG_LOOPING;

   // let the sound sequence code take care of putting this sequence into its 
   // proper place, as that's a complicated action that requires use of data
   // static to s_sndseq.c
   S_SetSequenceStatus(newSeq);
}

static void P_ArchiveSoundSequences(SaveArchive &arc)
{
   DLListItem<SndSeq_t> *item = SoundSequences;
   int count = 0;

   // count active sound sequences (+1 if there's a running enviroseq)
   while(item)
   {
      ++count;
      item = item->dllNext;
   }

   if(EnviroSequence)
      ++count;

   // save count
   arc << count;

   // save all the normal sequences
   item = SoundSequences;
   while(item)
   {
      P_ArchiveSndSeq(arc, *item);
      item = item->dllNext;
   }

   // save enviro sequence
   if(EnviroSequence)
      P_ArchiveSndSeq(arc, EnviroSequence);
}

static void P_UnArchiveSoundSequences(SaveArchive &arc)
{
   int i, count = 0;

   // stop any sequences currently playing
   S_SequenceGameLoad();

   // get sequence count
   arc << count;

   // unarchive all sequences; the sound sequence code takes care of
   // distinguishing any special sequences (such as environmental) for us.
   for(i = 0; i < count; ++i)
      P_UnArchiveSndSeq(arc);
}

//============================================================================
//
// haleyjd 04/17/08: Button saving
//
// Since Doom 0.99, buttons have never been saved in savegames, presumably
// because id didn't know how to twizzle the line and sector pointers they
// stored in the structure (but maybe they just forgot about it altogether).
// This meant that switches scheduled to pop out at the time the game is saved
// never did so after loading the save. No longer!
//

static void P_ArchiveButtons(SaveArchive &arc)
{
   int numsaved = 0;

   // first, save or load the number of buttons
   if(arc.isSaving())
      numsaved = numbuttonsalloc;
   
   arc << numsaved;

   // When loading, if not equal, we need to realloc buttonlist
   if(arc.isLoading() && numsaved > 0 && numsaved != numbuttonsalloc)
   {
      buttonlist = erealloc(button_t *, buttonlist, numsaved * sizeof(button_t));
      numbuttonsalloc = numsaved;
   }

   // Save the button_t's directly. They no longer contain any pointers due to
   // my recent rewrite of the button code.
   for(int i = 0; i < numsaved; i++)
   {
      arc << buttonlist[i].btexture << buttonlist[i].btimer
          << buttonlist[i].dopopout << buttonlist[i].line
          << buttonlist[i].side     << buttonlist[i].where
          << buttonlist[i].switchindex;
   }
}

//=============================================================================
//
// haleyjd 07/06/09: ACS Save/Load
//

static void P_ArchiveACS(SaveArchive &arc)
{
   ACS_Archive(arc);
}

//============================================================================
//
// Saving - Main Routine
//

#define SAVESTRINGSIZE 24

// v0.9: a checkpoint carries a CRC32 trailer so a truncated or bit-rotted file
// is detected at load time instead of being reinterpreted as game state. The
// previous 0xE6 marker only catches a save cut short at the very end; a partial
// write in the middle still ends with a valid marker and loads as garbage.
//
// The trailer is appended after the consistency marker, so the marker check
// still works and older saves (no trailer) are still accepted.

static const uint32_t SAVE_CRC_MAGIC = 0x43524344u; // "DCRC"

/*
 * Build identity for the save format.
 *
 * The CRC proves a file is internally intact. It says nothing about whether the
 * binary reading it understands the layout: a checkpoint written by a previous
 * engine build passes its CRC perfectly and can still be unloadable. On Android
 * that path ends in I_Error, which calls exit(-1) and kills the whole wallpaper
 * process — on every restart, in a loop, for a file the user never chose.
 *
 * This stamp is bumped whenever the save layout changes. A reader that does not
 * recognise the stamp refuses the file before parsing it, so the existing
 * fallback to a fresh campaign is reached deterministically instead of by luck.
 */
#define SAVE_LAYOUT_STAMP 0x44534331u  /* "DSC1" */

// Hash the bytes as they leave the save buffer, before appending the trailer.
class SaveOutBuffer final : public OutBuffer
{
   uint32_t crc = 0;

public:
   bool flush() override
   {
      const size_t written = idx;
      if(!OutBuffer::flush()) return false;
      if(written) crc = static_cast<uint32_t>(crc32(crc, buffer, static_cast<uInt>(written)));
      return true;
   }

   void writeTrailer()
   {
      if(!flush()) throw BufferedIOException("save body flush failed");
      const uint32_t record[] = { SAVE_CRC_MAGIC, crc, SAVE_LAYOUT_STAMP };
      if(!write(record, sizeof(record))) throw BufferedIOException("save trailer write failed");
   }
};

// Verify the trailer. Returns 1 when the CRC matches, 0 when it mismatches and
// -1 when the file carries no trailer (an older save, which is still accepted).
/*
 * Verify the checkpoint's trailer.
 *
 * Returns 1 when the file is intact AND its layout stamp matches this build,
 * 0 when it is corrupt or incompatible, and -1 when a pre-trailer save ends
 * with the original archive marker.
 *
 * The stamp check is what stops a CRC-valid save from a previous build reaching
 * the parser, where a layout mismatch ends in I_Error -> exit(-1) on Android.
 */
static int VerifySaveCRC(const char *filename)
{
   FILE *f = fopen(filename, "rb");
   if(!f) return -1;
   uint32_t rec[3] = { 0, 0, 0 };
   long size = -1;
   if(fseek(f, 0, SEEK_END) == 0) size = ftell(f);
   // Even the pre-trailer save format has a fixed header and world data.
   if(size < 128 || fseek(f, size - sizeof(rec), SEEK_SET) != 0 ||
      fread(rec, sizeof(rec), 1, f) != 1)
   {
      fclose(f);
      return 0;
   }
   if(rec[0] != SAVE_CRC_MAGIC)
   {
      const bool legacy = fseek(f, -1L, SEEK_END) == 0 && fgetc(f) == 0xE6;
      fclose(f);
      return legacy ? -1 : 0;
   }

   /*
    * Layout gate before the CRC: a mismatched build must not read a save whose
    * structure it does not understand, even if the bytes are perfectly intact.
    */
   if(rec[2] != SAVE_LAYOUT_STAMP)
   {
      fclose(f);
      C_Printf(FC_ERROR "Savegame %s was written by a different build "
                        "(layout 0x%08x, expected 0x%08x); not loading it.\n",
               filename, rec[2], (uint32_t)SAVE_LAYOUT_STAMP);
      return 0;
   }

   /* The stored CRC covers everything before the trailer. */
   uint32_t body = 0;
   long remaining = size - sizeof(rec);
   if(fseek(f, 0, SEEK_SET) != 0)
   {
      fclose(f);
      return 0;
   }
   unsigned char buf[65536];
   while(remaining > 0)
   {
      const size_t want = (size_t)(remaining < (long)sizeof(buf) ? remaining : (long)sizeof(buf));
      const size_t n = fread(buf, 1, want, f);
      if(n == 0) break;
      body = (uint32_t)crc32(body, buf, (uInt)n);
      remaining -= (long)n;
   }
   fclose(f);
   return remaining == 0 && body == rec[1] ? 1 : 0;
}

bool P_SaveCurrentLevel(char *filename, char *description)
{
   int i;
   char name2[VERSIONSIZE];
   const char *fn;
   SaveOutBuffer savefile;
   SaveArchive arc(&savefile);

   if(!savefile.createFile(filename, 512*1024, OutBuffer::NENDIAN))
   {
      const char *str =
         errno ? strerror(errno) : FC_ERROR "Could not save game: Error unknown";
      doom_printf("%s", str);
      return false;
   }

   // Enable buffered IO exceptions
   savefile.setThrowing(true);

   try
   {
      arc.archiveCString(description, SAVESTRINGSIZE);
      
      // killough 2/22/98: "proprietary" version string :-)
      memset(name2, 0, sizeof(name2));
      sprintf(name2, VERSIONID);
   
      arc.archiveCString(name2, VERSIONSIZE);

      arc.writeSaveVersion();
   
      // killough 2/14/98: save old compatibility flag:
      // haleyjd 06/16/10: save "inmasterlevels" state
      int tempskill = (int)gameskill;
      
      arc << compatibility << tempskill << inmanageddir;
      arc << vanilla_mode;
   
      // sf: use string rather than episode, map
      for(i = 0; i < 8; i++)
      {
         int8_t lvc = levelmapname[i];
         arc << lvc;
      }

      // haleyjd 06/16/10: support for saving/loading levels in managed wad
      // directories.

      if((fn = W_GetManagedDirFN(g_dir))) // returns null if g_dir == &w_GlobalDir
      {
         // save length of managed directory filename string and
         // managed directory filename string
         arc.writeLString(fn);
      }
      else
      {
         // just save 0; there is no name to save
         size_t len = 0;
         arc.archiveSize(len);
      }
  
      // killough 3/16/98, 12/98: store lump name checksum
      // FIXME/TODO: Will be simple with future save format
      /*
      uint64_t checksum = G_Signature(g_dir);
      savefile.Write(&checksum, sizeof(checksum));

      // killough 3/16/98: store pwad filenames in savegame  
      for(wfileadd_t *file = wadfiles; file->filename; ++file)
      {
         const char *fn = file->filename;
         savefile.Write(fn, strlen(fn));
         savefile.WriteUint8((uint8_t)'\n');
      }
      savefile.WriteUint8(0);
      */
  
      for(i = 0; i < MAXPLAYERS; i++)
         arc << playeringame[i];

      for(; i < MIN_MAXPLAYERS; i++)         // killough 2/28/98
      {
         bool dummy = 0;
         arc << dummy;
      }

      // jff 3/17/98 save idmus state
      int tempGameType = (int)GameType;
      arc << idmusnum << tempGameType;

      byte options[GAME_OPTION_SIZE];
      G_WriteOptions(options);    // killough 3/1/98: save game options
      savefile.write(options, sizeof(options));
   
      //killough 11/98: save entire word
      arc << leveltime;
   
      // killough 11/98: save revenant tracer state
      uint8_t tracerState = (uint8_t)((gametic-basetic) & 255);
      arc << tracerState;

      arc << dmflags;
   
      // killough 3/22/98: add Z_CheckHeap after each call to ensure consistency
      // haleyjd 07/06/09: just Z_CheckHeap after the end. This stuff works by now.
   
      P_NumberThinkers();    // turn ptrs to numbers

      P_ArchivePlayers(arc);
      P_ArchiveWorld(arc);
      P_ArchiveLevelInfo(arc);
      P_ArchivePolyObjects(arc); // haleyjd 03/27/06
      P_ArchiveThinkers(arc);
      P_ArchiveRNG(arc);    // killough 1/18/98: save RNG information
      P_ArchiveMap(arc);    // killough 1/22/98: save automap information
      P_ArchiveSoundSequences(arc);
      P_ArchiveButtons(arc);
      P_ArchiveACS(arc);            // davidph 05/30/12

      P_DeNumberThinkers();

      uint8_t cmarker = 0xE6; // consistency marker
      arc << cmarker;
      savefile.writeTrailer();
   }
   catch(BufferedIOException)
   {
      // An IO error occurred while trying to save.
      const char *str =
         errno ? strerror(errno) : FC_ERROR "Could not save game: Error unknown";
      doom_printf("%s", str);

      // Close the file and remove it
      savefile.setThrowing(false);
      savefile.close();
      remove(filename);
      return false;
   }

   // Sync the complete file once, after the checksum has been appended.
   if(!savefile.closeChecked(true))
   {
      doom_printf("Could not save game: final write failed");
      remove(filename);
      return false;
   }

   // Check the heap.
   Z_CheckHeap();

   if(!hub_changelevel) // sf: no 'game saved' message for hubs
      doom_printf("%s", DEH_String("GGSAVED"));  // Ty 03/27/98 - externalized
   return true;
}


//============================================================================
// 
// Loading -- Main Routine
//

bool P_LoadGame(const char *filename, char *description)
{
   int i;
   //uint64_t checksum, rchecksum;
   InBuffer loadfile;
   SaveArchive arc(&loadfile);
   char savedDescription[SAVESTRINGSIZE];

   // v0.9: reject a corrupt checkpoint before parsing it. A mismatch used to
   // surface as an I_Error mid-parse, which on Android calls exit(-1) and takes
   // the whole wallpaper process down. Returning false lets the caller fall
   // back to a fresh campaign instead.
   const int crcState = VerifySaveCRC(filename);
   if(crcState == 0)
   {
      C_Printf(FC_ERROR "Savegame %s failed its checksum; not loading it.\n", filename);
      return false;
   }

   if(!loadfile.openFile(filename, InBuffer::NENDIAN))
   {
      C_Printf(FC_ERROR "Failed to load savegame %s\n", filename);
      C_SetConsole();
      return false;
   }

   // Enable buffered IO exceptions
   loadfile.setThrowing(true);

   try
   {
      arc.archiveCString(savedDescription, SAVESTRINGSIZE);

      if(!arc.readSaveVersion())
         return false;

      // killough 2/14/98: load compatibility mode
      // haleyjd 06/16/10: reload "inmasterlevels" state
      int tempskill;
      arc << compatibility << tempskill << inmanageddir;

      gameskill = (skill_t)tempskill;
  
      arc << vanilla_mode;  // -vanilla setting
      if(vanilla_mode)      // use UDoom version (no point for longtics now).
      {
         // All the other settings (save longtics) are stored in the save
         demo_version = 109;
         demo_subversion = 0;
      }
      else
      {
         demo_version    = version;    // killough 7/19/98: use this version's id
         demo_subversion = subversion; // haleyjd 06/17/01
      }

      // sf: use string rather than episode, map
      for(i = 0; i < 8; i++)
      {
         int8_t lvc;
         arc << lvc;
         gamemapname[i] = (char)lvc;
      }
      gamemapname[8] = '\0'; // ending nullptr

      G_SetGameMap(); // get gameepisode, map

      // start out g_dir pointing at wGlobalDir again
      g_dir = &wGlobalDir;

      // haleyjd 06/16/10: if the level was saved in a map loaded under a managed
      // directory, we need to restore the managed directory to g_dir when loading
      // the game here. When this is the case, the file name of the managed directory
      // has been saved into the save game.
      size_t len;
      arc.archiveSize(len);

      if(len)
      {
         WadDirectory *dir;

         // read a name of len bytes 
         char *fn = ecalloc(char *, 1, len);
         arc.archiveCString(fn, len);

         // Try to get an existing managed wad first. If none such exists, try
         // adding it now. If that doesn't work, the normal error message appears
         // for a missing wad.
         // Note: set d_dir as well, so G_InitNew won't overwrite with wGlobalDir!
         if((dir = W_GetManagedWad(fn)) || (dir = W_AddManagedWad(fn)))
            g_dir = d_dir = dir;

         // done with temporary file name
         efree(fn);

         // 11/04/12: Since we loaded a managed directory wad, initialize the
         // mission. This will take care of any special data loading 
         // requirements, such as metadata for NR4TL.
         W_InitManagedMission(inmanageddir);
      }
   
      // killough 3/16/98, 12/98: check lump name checksum
      // FIXME/TODO: advanced savegame verification is needed
      /*
      checksum = G_Signature(g_dir);

      loadfile.Read(&rchecksum, sizeof(rchecksum));

      if(memcmp(&checksum, &rchecksum, sizeof checksum))
      {
         char *msg = ecalloc(char *, 1, strlen((const char *)(save_p + sizeof checksum)) + 128);
         strcpy(msg,"Incompatible Savegame!!!\n");
         if(save_p[sizeof checksum])
            strcat(strcat(msg,"Wads expected:\n\n"), (char *)(save_p + sizeof checksum));
         strcat(msg, "\nAre you sure?");
         C_Puts(msg);
         G_LoadGameErr(msg);
         efree(msg);
         return;
      }
      */

      for(i = 0; i < MAXPLAYERS; ++i)
         arc << playeringame[i];

      for(; i < MIN_MAXPLAYERS; i++) // killough 2/28/98
      {
         bool dummy = 0;
         arc << dummy;
      }

      // jff 3/17/98 restore idmus music
      // jff 3/18/98 account for unsigned byte
      // killough 11/98: simplify
      // haleyjd 04/14/03: game type
      // note: don't set DefaultGameType from save games
      int tempGameType;
      arc << idmusnum << tempGameType;

      GameType = (gametype_t)tempGameType;

      /* cph 2001/05/23 - Must read options before we set up the level */
      byte options[GAME_OPTION_SIZE];
      loadfile.read(options, sizeof(options));

      G_ReadOptions(options);
 
      // load a base level
      // sf: in hubs, use g_doloadlevel instead of g_initnew
      if(hub_changelevel)
      {
         G_SetWorldSkill(gameskill);
         G_DoLoadLevel();
      }
      else
      {
         // IOANCH 20140713: guard against creating bot map if demo is playing
         if(singledemo)
            BotMap::demoPlayingFlag = true;
         G_InitNew(gameskill, gamemapname);
         if(singledemo)
            BotMap::demoPlayingFlag = false;
      }

      // killough 3/1/98: Read game options
      // killough 11/98: move down to here
   
      // cph - MBF needs to reread the savegame options because 
      // G_InitNew rereads the WAD options. The demo playback code does 
      // this too.
      G_ReadOptions(options);
      G_SetWorldSkill(gameskill);

      // get the times
      arc << leveltime;

      // killough 11/98: load revenant tracer state
      uint8_t tracerState;
      arc << tracerState;
      basetic = gametic - tracerState;

      // haleyjd 04/14/03: load dmflags
      arc << dmflags;

      // dearchive all the modifications
      P_ArchivePlayers(arc);
      P_ArchiveWorld(arc);
      P_ArchiveLevelInfo(arc);
      P_ArchivePolyObjects(arc);    // haleyjd 03/27/06
      P_ArchiveThinkers(arc);
      P_ArchiveRNG(arc);            // killough 1/18/98: load RNG information
      P_ArchiveMap(arc);            // killough 1/22/98: load automap information
      P_UnArchiveSoundSequences(arc);
      P_ArchiveButtons(arc);
      P_ArchiveACS(arc);            // davidph 05/30/12

      P_FreeThinkerTable();

      uint8_t cmarker;
      arc << cmarker;
      if(cmarker != 0xE6)
      {
         // Corruption is reported to the caller, not fatal: I_Error exits the
         // process on Android. The CRC check above catches most damage; this
         // catches a structurally valid file whose marker was overwritten.
         C_Printf(FC_ERROR "Bad savegame %s: marker is 0x%x\n", filename, cmarker);
         loadfile.close();
         return false;
      }

      // haleyjd: move up Z_CheckHeap to before Z_Free (safer)
      Z_CheckHeap(); 
   }
   catch(const BufferedIOException &)
   {
      // A truncated legacy save can have no trailer to validate up front.
      if(thinker_p) P_FreeThinkerTable();
      loadfile.close();
      C_Printf(FC_ERROR "Savegame %s ended before its world was read; not loading it.\n", filename);
      return false;
   }
   catch(...)
   {
      // FIXME/TODO: I hate fatal errors, don't know what to do right now.
      I_Error("P_LoadGame: Savegame read error\n");
   }

   loadfile.close();

   if (setsizeneeded)
      R_ExecuteSetViewSize();
   
   // draw the pattern into the back screen
   R_FillBackScreen(scaledwindow);

   // haleyjd 02/09/10: wake up status bar again
   ST_Start();

   // killough 12/98: support -recordfrom and -loadgame -playdemo
   if(!command_loadgame)
      singledemo = false;         // Clear singledemo flag if loading from menu
   else if(singledemo)
   {
      gameaction = ga_loadgame; // Mark that we're loading a game before demo
      G_DoPlayDemo();           // This will detect it and won't reinit level
   }
   else       // Loading games from menu isn't allowed during demo recordings,
      if(demorecording) // So this can only possibly be a -recordfrom command.
         G_BeginRecording(); // Start the -recordfrom, since the game was loaded.

   // sf: if loading a hub level, restore position relative to sector
   //  for 'seamless' travel between levels
   if(hub_changelevel) 
      P_RestorePlayerPosition();
   if(description)
   {
      memcpy(description, savedDescription, SAVESTRINGSIZE);
      description[SAVESTRINGSIZE] = '\0';
   }
   return true;
}

//----------------------------------------------------------------------------
//
// $Log: p_saveg.c,v $
// Revision 1.17  1998/05/03  23:10:22  killough
// beautification
//
// Revision 1.16  1998/04/19  01:16:06  killough
// Fix boss brain spawn crashes after loadgames
//
// Revision 1.15  1998/03/28  18:02:17  killough
// Fix boss spawner savegame crash bug
//
// Revision 1.14  1998/03/23  15:24:36  phares
// Changed pushers to linedef control
//
// Revision 1.13  1998/03/23  03:29:54  killough
// Fix savegame crash caused in P_ArchiveWorld
//
// Revision 1.12  1998/03/20  00:30:12  phares
// Changed friction to linedef control
//
// Revision 1.11  1998/03/09  07:20:23  killough
// Add generalized scrollers
//
// Revision 1.10  1998/03/02  12:07:18  killough
// fix stuck-in wall loadgame bug, automap status
//
// Revision 1.9  1998/02/24  08:46:31  phares
// Pushers, recoil, new friction, and over/under work
//
// Revision 1.8  1998/02/23  04:49:42  killough
// Add automap marks and properties to saved state
//
// Revision 1.7  1998/02/23  01:02:13  jim
// fixed elevator size, comments
//
// Revision 1.4  1998/02/17  05:43:33  killough
// Fix savegame crashes and monster sleepiness
// Save new RNG info
// Fix original plats height bug
//
// Revision 1.3  1998/02/02  22:17:55  jim
// Extended linedef types
//
// Revision 1.2  1998/01/26  19:24:21  phares
// First rev with no ^Ms
//
// Revision 1.1.1.1  1998/01/19  14:03:07  rand
// Lee's Jan 19 sources
//
//----------------------------------------------------------------------------
