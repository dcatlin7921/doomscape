// Emacs style mode select   -*- C++ -*-
//-----------------------------------------------------------------------------
//
// DoomScape Android Video Driver (bridge backend)
//
// A HALVideoDriver that renders the engine's paletted framebuffer into an
// internal ARGB8888 buffer and exports it through the desktop bridge. The
// Java WallpaperService reads the bridge frame file and blits it to its
// Canvas. This keeps the engine independent of any single Surface, so the
// same engine can serve both the preview and the real wallpaper.
//
//-----------------------------------------------------------------------------

#ifdef __ANDROID__

#include <SDL.h>
#include <cstring>
#include <cstdio>
#include <cstdlib>

#include "i_video.h"
#include "i_platform.h"
#include "z_zone.h"
#include "doomstat.h"
#include "i_system.h"
#include "v_misc.h"
#include "w_wad.h"
#include "desktop_bridge.h"

class AndroidVideoDriver : public HALVideoDriver
{
protected:
   void SetPrimaryBuffer() override;
   void UnsetPrimaryBuffer() override;

public:
   void FinishUpdate() override;
   void ReadScreen(byte *scr) override;
   void SetPalette(byte *pal) override;
   void ShutdownGraphics() override;
   void ShutdownGraphicsPartway() override;
   bool InitGraphicsMode() override;

private:
   SDL_Surface *primary_surface = nullptr;
   /*
    * A wrapper surface around rgbaBuffer, created once with it rather than per
    * frame. FinishUpdate used to call SDL_CreateRGBSurfaceFrom and
    * SDL_FreeSurface on every rendered frame purely to satisfy DD_Export's
    * signature — about 126,000 alloc/free pairs an hour on the engine thread, in
    * the hot path between the palette pass and the seqlock copy.
    */
   SDL_Surface *export_surface = nullptr;
   byte *rgbaBuffer = nullptr;
   int rgbaWidth = 0;
   int rgbaHeight = 0;
   byte palette[768];
   bool havePalette = false;
   // Pre-expanded palette: one 32-bit word per index, in the exact byte order
   // the destination expects (little-endian 0xFFRRGGBB, i.e. B,G,R,0xFF when
   // stored to memory). Built once per palette change so the per-frame loop is
   // a single load and a single store per pixel.
   uint32_t palette32[256] = {};
};

bool AndroidVideoDriver::InitGraphicsMode()
{
   // Mirror the SDL driver's contract: set the video metrics and allocate the
   // primary buffer before I_InitGraphicsMode calls V_Init(). Returning false
   // means "no error"; the caller treats true as failure.
   /*
    * Honour the mode the engine asked for.
    *
    * This used to pin 640x480 unconditionally, which made the resolution
    * presets inert. `video W H` set i_videomode, called I_SetMode(), and the
    * driver rebuilt its surface at 640x480 whatever had been requested: a
    * v1.8.7 check driving the engine over its socket showed 320x200, 400x300
    * and 640x400 all exporting 640x480, so the Render detail control in
    * settings reported a change that never happened.
    *
    * The old comment's concern — a 4:3 shape, because the engine's projection
    * assumes one — is unaffected: the wallpaper still scales and crops at blit
    * time. Resolution is a separate axis from aspect, and it is the one the
    * caller is choosing.
    *
    * Parsed rather than trusted: i_videomode is a string built from a socket
    * command, so it is validated here and a malformed or out-of-range value
    * falls back to 640x480 rather than allocating something absurd.
    */
   int wantW = 640, wantH = 480;
   if(i_videomode && *i_videomode)
   {
      int w = 0, h = 0;
      if(sscanf(i_videomode, "%dx%d", &w, &h) == 2 &&
         w >= 320 && h >= 200 && w <= 2048 && h <= 2048)
      {
         wantW = w;
         wantH = h;
      }
   }
   video.width     = wantW;
   video.height    = wantH;
   video.bitdepth  = 8;
   video.pixelsize = 1;

   UnsetPrimaryBuffer();
   SetPrimaryBuffer();

   // Set the initial palette so frames are coloured before the first
   // SetPalette() call from the game.
   SetPalette(static_cast<byte *>(wGlobalDir.cacheLumpName("PLAYPAL", PU_CACHE)));

   return false;
}

void AndroidVideoDriver::SetPrimaryBuffer()
{
   const int bump = (video.width == 704 || video.width == 1408) ? 16 : 0;
   primary_surface = SDL_CreateRGBSurfaceWithFormat(0, video.width + bump, video.height,
                                                    8, SDL_PIXELFORMAT_INDEX8);
   if(!primary_surface)
      I_Error("AndroidVideoDriver::SetPrimaryBuffer: cannot create surface\n");
   video.screens[0] = static_cast<byte *>(primary_surface->pixels);
   video.pitch = primary_surface->pitch;

   rgbaWidth = video.width;
   rgbaHeight = video.height;
   rgbaBuffer = static_cast<byte *>(malloc(static_cast<size_t>(rgbaWidth) * rgbaHeight * 4));
   /*
    * Wrap the buffer once. The masks describe ARGB8888, matching what the palette
    * expansion below writes; see SetPalette for the byte-order history.
    */
   if(export_surface)
   {
      /* Free the wrapper before the buffer it points at. */
      SDL_FreeSurface(export_surface);
      export_surface = nullptr;
   }
   if(rgbaBuffer)
   {
      export_surface = SDL_CreateRGBSurfaceFrom(rgbaBuffer, rgbaWidth, rgbaHeight, 32,
                                                rgbaWidth * 4,
                                                0x00FF0000, 0x0000FF00, 0x000000FF, 0xFF000000);
   }
   if(!rgbaBuffer)
      I_Error("AndroidVideoDriver::SetPrimaryBuffer: out of memory\n");
   memset(rgbaBuffer, 0, static_cast<size_t>(rgbaWidth) * rgbaHeight * 4);
}

void AndroidVideoDriver::UnsetPrimaryBuffer()
{
   if(primary_surface)
   {
      SDL_FreeSurface(primary_surface);
      primary_surface = nullptr;
   }
   video.screens[0] = nullptr;
   if(rgbaBuffer)
   {
      free(rgbaBuffer);
      rgbaBuffer = nullptr;
   }
}

void AndroidVideoDriver::SetPalette(byte *pal)
{
   if(pal)
   {
      memcpy(palette, pal, 768);
      // Expand to 32-bit words once, in the byte order the consumer expects.
      //
      // Bitmap.Config.ARGB_8888 reads a pixel as byte[0]=R byte[1]=G byte[2]=B
      // byte[3]=A, so on a little-endian device the word must be 0xAABBGGRR.
      //
      // This used to be written as 0xFFRRGGBB, which stores B,G,R,A. That made
      // red and blue swap: DOOM's red HUD digits (PLAYPAL 182 = 179,0,0) were
      // read back as (0,0,179). Proven by reading the raw bytes out of
      // doom_frame.bin and comparing against the consumer's own PNG.
      for(int i = 0; i < 256; i++)
      {
         const uint32_t r = palette[i * 3 + 0];
         const uint32_t g = palette[i * 3 + 1];
         const uint32_t b = palette[i * 3 + 2];
         palette32[i] = 0xFF000000u | (b << 16) | (g << 8) | r;
      }
      havePalette = true;
   }
}

void AndroidVideoDriver::ReadScreen(byte *scr)
{
   if(scr && primary_surface)
      memcpy(scr, primary_surface->pixels, static_cast<size_t>(video.width) * video.height);
}

void AndroidVideoDriver::FinishUpdate()
{
   if(!primary_surface || !rgbaBuffer)
      return;

   // One 32-bit load and one 32-bit store per pixel. The 4-wide unroll lets
   // the compiler keep four independent chains in flight; the scalar tail
   // handles widths that are not a multiple of four.
   const byte *src = static_cast<const byte *>(primary_surface->pixels);
   const int srcPitch = primary_surface->pitch;
   const int width4 = rgbaWidth & ~3;
   for(int y = 0; y < rgbaHeight; y++)
   {
      const byte *srow = src + static_cast<size_t>(y) * srcPitch;
      uint32_t *drow = reinterpret_cast<uint32_t *>(rgbaBuffer +
                                                    static_cast<size_t>(y) * rgbaWidth * 4);
      int x = 0;
      for(; x < width4; x += 4)
      {
         drow[x + 0] = palette32[srow[x + 0]];
         drow[x + 1] = palette32[srow[x + 1]];
         drow[x + 2] = palette32[srow[x + 2]];
         drow[x + 3] = palette32[srow[x + 3]];
      }
      for(; x < rgbaWidth; x++)
         drow[x] = palette32[srow[x]];
   }

   /*
    * Export through the cached wrapper. No allocation, no free: the surface and
    * the buffer share a lifetime, both owned by SetPrimaryBuffer.
    */
   if(export_surface)
      DD_Export(export_surface);
}

void AndroidVideoDriver::ShutdownGraphicsPartway()
{
   UnsetPrimaryBuffer();
}

void AndroidVideoDriver::ShutdownGraphics()
{
   ShutdownGraphicsPartway();
}

static AndroidVideoDriver s_android_video_driver;

HALVideoDriver *DoomScape_GetAndroidVideoDriver()
{
   return &s_android_video_driver;
}

#endif // __ANDROID__
