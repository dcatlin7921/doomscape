// DoomScape Android JNI bridge.
//
// The engine's desktop main() is reused as-is: nativeStartEngine() runs it on a
// dedicated thread with a synthesized argv. The engine renders into an internal
// buffer and exports frames through the desktop bridge frame file; the Java
// WallpaperService reads that file and blits it to its Canvas.

#ifdef __ANDROID__

#include <jni.h>
#include <android/log.h>
#include <pthread.h>
#include <unistd.h>
#include <cstdio>
#include <cstring>
#include <cctype>
#include <string>
#include <vector>

#include "d_main.h"
#include "m_argv.h"
#include "i_system.h"

#define LOG_TAG "DoomScape"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, LOG_TAG, __VA_ARGS__)

extern "C" int SDL_main(int argc, char **argv);
extern "C" void SDL_SetMainReady(void);

namespace {

JavaVM *gJavaVM = nullptr;
jclass gSdlActivityClass = nullptr;
int g_logcat_pipe[2] = {-1, -1};
pthread_t g_logcat_thread;

pthread_t g_engine_thread;
bool g_engine_started = false;
bool g_engine_stop = false;
std::string g_argv_storage[32];
char *g_argv[32];
int g_argc = 0;

extern "C" int Android_JNI_SetupThread(void);

// ---------------------------------------------------------------------------
// Engine fault capture
//
// The engine reports failures with printf/fprintf. Those lines went to logcat
// and nowhere else, so on a device there was no record: the buffer rotates
// within minutes, and a wallpaper has no console. Every "it just stopped" report
// was therefore unfalsifiable — including the corrupt-checkpoint case, where
// I_Error ends the process with status 0 and leaves nothing at all.
//
// This keeps a small ring of the engine's most recent output plus a count of the
// lines that looked like errors, so Java can publish them into the app's own
// diagnostic log, where they survive rotation and reach a user's report.
//
// Classification is a heuristic over free-form text. It is deliberately biased
// towards keeping too much: a line kept that did not matter costs a few bytes,
// a line dropped that did costs the diagnosis.
// ---------------------------------------------------------------------------

const int kEngineRingLines = 32;
const int kEngineRingChars = 512;

pthread_mutex_t g_fault_mutex = PTHREAD_MUTEX_INITIALIZER;
std::string g_engine_ring[kEngineRingLines];
int g_engine_ring_next = 0;   // where the next line goes
int g_engine_ring_count = 0;  // lines stored, saturating at kEngineRingLines
char g_last_engine_error[kEngineRingChars] = {0};
int g_engine_error_count = 0;
int g_engine_exit_rc = 0;
bool g_engine_exited = false;

// Case-insensitive substring test, so "ERROR:", "Error:" and "error:" all match
// without the caller having to normalise anything.
bool containsNoCase(const char *hay, const char *needle)
{
   if (!hay || !needle || !*needle)
      return false;
   for (const char *p = hay; *p; ++p)
   {
      const char *a = p;
      const char *b = needle;
      while (*a && *b && tolower((unsigned char)*a) == tolower((unsigned char)*b))
      {
         ++a;
         ++b;
      }
      if (!*b)
         return true;
   }
   return false;
}

// 0 = info, 1 = warn, 2 = error.
int classifyEngineLine(const char *line)
{
   static const char *errors[] = {
      "i_error", "fatal", "assertion", "assert failed", "abort",
      "error:", "sdl_error", "segmentation", "terminate called",
   };
   static const char *warns[] = {
      "warning", "could not", "cannot", "failed", "failure", "not found",
      "unable to", "refus", "ignor",
   };
   for (size_t i = 0; i < sizeof(errors) / sizeof(errors[0]); ++i)
      if (containsNoCase(line, errors[i]))
         return 2;
   for (size_t i = 0; i < sizeof(warns) / sizeof(warns[0]); ++i)
      if (containsNoCase(line, warns[i]))
         return 1;
   return 0;
}

// Called from the logcat reader thread for every engine line.
void recordEngineLine(const char *line)
{
   int kind = classifyEngineLine(line);
   pthread_mutex_lock(&g_fault_mutex);
   g_engine_ring[g_engine_ring_next] = line;
   g_engine_ring_next = (g_engine_ring_next + 1) % kEngineRingLines;
   if (g_engine_ring_count < kEngineRingLines)
      ++g_engine_ring_count;
   if (kind == 2)
   {
      ++g_engine_error_count;
      snprintf(g_last_engine_error, sizeof(g_last_engine_error), "%s", line);
   }
   pthread_mutex_unlock(&g_fault_mutex);
}

// Cleared at every engine start so one run's complaints cannot be read as the
// next run's.
void resetEngineFaults()
{
   pthread_mutex_lock(&g_fault_mutex);
   for (int i = 0; i < kEngineRingLines; ++i)
      g_engine_ring[i].clear();
   g_engine_ring_next = 0;
   g_engine_ring_count = 0;
   g_engine_error_count = 0;
   g_last_engine_error[0] = 0;
   g_engine_exit_rc = 0;
   g_engine_exited = false;
   pthread_mutex_unlock(&g_fault_mutex);
}

// Tell SDL's Android backend that its Java side is set up. Without this the
// mid* method IDs stay null and Android_VideoInit aborts.
static void setupSdlJava(JNIEnv *env)
{
   if (!gSdlActivityClass)
   {
      LOGE("SDLActivity class not cached");
      return;
   }
   jmethodID setup = env->GetStaticMethodID(gSdlActivityClass, "nativeSetupJNI", "()I");
   if (!setup)
   {
      LOGE("nativeSetupJNI not found");
      env->ExceptionClear();
      return;
   }
   env->CallStaticVoidMethod(gSdlActivityClass, setup);
   if (env->ExceptionCheck())
   {
      LOGE("nativeSetupJNI threw");
      env->ExceptionClear();
   }
   LOGI("SDL Java setup complete");
}

// Route the engine's stdout/stderr into logcat so startup diagnostics are
// visible. The engine prints its progress with printf/fprintf.
//
// Every line is also recorded for Java to collect (see recordEngineLine), and
// logged at a level that matches what it says rather than always INFO: an
// engine error that arrives in logcat indistinguishable from progress output is
// an error nobody greps for.
void *logcat_reader_fn(void *)
{
   char line[1024];
   FILE *f = fdopen(g_logcat_pipe[0], "r");
   if (!f)
      return nullptr;
   while (fgets(line, sizeof(line), f))
   {
      size_t n = strlen(line);
      while (n && (line[n - 1] == '\n' || line[n - 1] == '\r'))
         line[--n] = 0;
      if (!n)
         continue;
      int kind = classifyEngineLine(line);
      recordEngineLine(line);
      int prio = (kind == 2) ? ANDROID_LOG_ERROR
               : (kind == 1) ? ANDROID_LOG_WARN
                             : ANDROID_LOG_INFO;
      __android_log_print(prio, "DoomScapeEngine", "%s", line);
   }
   return nullptr;
}

void *engine_thread_fn(void *)
{
   LOGI("engine thread starting: argc=%d", g_argc);

   // Route the engine's stdout/stderr into logcat so its startup diagnostics
   // are visible. The engine reports progress and errors with printf/fprintf.
   if (pipe(g_logcat_pipe) == 0)
   {
      pthread_create(&g_logcat_thread, nullptr, logcat_reader_fn, nullptr);
      dup2(g_logcat_pipe[1], STDOUT_FILENO);
      dup2(g_logcat_pipe[1], STDERR_FILENO);
      close(g_logcat_pipe[1]);
      setvbuf(stdout, nullptr, _IOLBF, 0);
      setvbuf(stderr, nullptr, _IONBF, 0);
   }

   // Attach this thread to the JVM so SDL's JNI calls work.
   Android_JNI_SetupThread();
   JNIEnv *env = nullptr;
   if (gJavaVM->GetEnv((void **)&env, JNI_VERSION_1_6) == JNI_OK)
      setupSdlJava(env);
   // We are calling SDL_main ourselves rather than going through SDL's
   // platform entry point, so tell SDL the main function is ready.
   SDL_SetMainReady();
   int rc = SDL_main(g_argc, g_argv);

   // The engine has ended. On Android this is always news: nothing in the app
   // asks it to stop (nativeStopEngine sets a flag nothing reads), so a return
   // here means it fell over. Recording the status and the last thing it said is
   // what turns "the wallpaper froze" into a specific failure.
   //
   // rc is 0 even for I_Error, which exits the process rather than returning, so
   // the status alone is not the diagnosis — the captured output is.
   {
      pthread_mutex_lock(&g_fault_mutex);
      g_engine_exited = true;
      g_engine_exit_rc = rc;
      pthread_mutex_unlock(&g_fault_mutex);
   }
   if (rc == 0)
      LOGW("engine thread exited: rc=%d (last error: %s)", rc,
           g_last_engine_error[0] ? g_last_engine_error : "none captured");
   else
      LOGE("engine thread exited: rc=%d (last error: %s)", rc,
           g_last_engine_error[0] ? g_last_engine_error : "none captured");
   return nullptr;
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL
Java_com_doomscape_wallpaper_DoomEngine_nativeStartEngine(
    JNIEnv *env, jclass, jstring jwad, jstring jbase, jstring juser,
    jstring jframe, jstring jsocket, jint width, jint height, jint skill,
    jstring jcampaign, jboolean automaticSkill)
{
   if (g_engine_started)
   {
      LOGI("nativeStartEngine: already running");
      return JNI_TRUE;
   }

   // Capture the JavaVM and the SDLActivity class for use on the engine thread.
   env->GetJavaVM(&gJavaVM);

   if (!gSdlActivityClass)
   {
      jclass local = env->FindClass("org/libsdl/app/SDLActivity");
      if (local)
      {
         gSdlActivityClass = (jclass)env->NewGlobalRef(local);
         env->DeleteLocalRef(local);
      }
      else
      {
         LOGE("SDLActivity not found on Java thread");
         env->ExceptionClear();
      }
   }

   const char *wad = env->GetStringUTFChars(jwad, nullptr);
   const char *base = env->GetStringUTFChars(jbase, nullptr);
   const char *user = env->GetStringUTFChars(juser, nullptr);
   const char *frame = env->GetStringUTFChars(jframe, nullptr);
   const char *socket = env->GetStringUTFChars(jsocket, nullptr);
   const char *campaign = jcampaign ? env->GetStringUTFChars(jcampaign, nullptr) : nullptr;

   // Android app processes start with cwd "/" which is unreadable; move to
   // the writable files directory so the engine's relative paths resolve.
   if (chdir(user) != 0)
      LOGW("chdir(%s) failed", user);

   // Match the driver's clamp so the engine never rejects the mode.
   if (width < 320) width = 320;
   if (height < 200) height = 200;
   if (width > 2048) width = 2048;
   if (height > 2048) height = 2048;
   if (skill < 0) skill = 0;
   if (skill > 4) skill = 4;

   LOGI("nativeStartEngine: wad=%s base=%s user=%s frame=%s socket=%s %dx%d skill=%d",
        wad, base, user, frame, socket, width, height, skill);

   g_argc = 0;
   g_argv_storage[g_argc++] = "eternity";
   g_argv_storage[g_argc++] = "-iwad";
   g_argv_storage[g_argc++] = wad;
   g_argv_storage[g_argc++] = "-base";
   g_argv_storage[g_argc++] = base;
   g_argv_storage[g_argc++] = "-user";
   g_argv_storage[g_argc++] = user;
   g_argv_storage[g_argc++] = "-warp";
   g_argv_storage[g_argc++] = "1";
   g_argv_storage[g_argc++] = "-skill";
   g_argv_storage[g_argc++] = std::to_string(skill + 1);
   g_argv_storage[g_argc++] = "-nosound";
   g_argv_storage[g_argc++] = "-vwidth";
   g_argv_storage[g_argc++] = std::to_string(width);
   g_argv_storage[g_argc++] = "-vheight";
   g_argv_storage[g_argc++] = std::to_string(height);

   // Enable the desktop bridge so the engine exports frames to the shared
   // frame file the wallpaper reads.
   setenv("DOOM_DESKTOP_FRAME", frame, 1);
   setenv("DOOM_DESKTOP_ENGINE_SOCKET", socket, 1);
   setenv("DOOM_DESKTOP_CAMPAIGN_START", campaign ? campaign : "", 1);
   setenv("DOOM_DESKTOP_AUTO_SKILL", automaticSkill ? "1" : "0", 1);

   for (int i = 0; i < g_argc; i++)
      g_argv[i] = const_cast<char *>(g_argv_storage[i].c_str());
   g_argv[g_argc] = nullptr;

   env->ReleaseStringUTFChars(jwad, wad);
   env->ReleaseStringUTFChars(jbase, base);
   env->ReleaseStringUTFChars(juser, user);
   env->ReleaseStringUTFChars(jframe, frame);
   env->ReleaseStringUTFChars(jsocket, socket);
   if(campaign) env->ReleaseStringUTFChars(jcampaign, campaign);

   g_engine_stop = false;
   // Start each run with a clean complaint history, so one engine's errors can
   // never be read as its successor's.
   resetEngineFaults();
   if (pthread_create(&g_engine_thread, nullptr, engine_thread_fn, nullptr) != 0)
   {
      LOGE("nativeStartEngine: pthread_create failed");
      return JNI_FALSE;
   }
   g_engine_started = true;
   return JNI_TRUE;
}

extern "C" JNIEXPORT void JNICALL
Java_com_doomscape_wallpaper_DoomEngine_nativeStopEngine(JNIEnv *, jclass)
{
   LOGI("nativeStopEngine");
   g_engine_stop = true;
}

// ---------------------------------------------------------------------------
// Fault capture accessors. Called from Java threads (already attached to the
// JVM), never from the engine thread, so no attach dance is needed here.
// ---------------------------------------------------------------------------

// How many engine lines looked like errors this run. Monotonic, so Java can
// poll it cheaply and only read the tail when the number moves.
extern "C" JNIEXPORT jint JNICALL
Java_com_doomscape_wallpaper_DoomEngine_nativeEngineErrorCount(JNIEnv *, jclass)
{
   pthread_mutex_lock(&g_fault_mutex);
   int n = g_engine_error_count;
   pthread_mutex_unlock(&g_fault_mutex);
   return n;
}

// The most recent error-shaped line, or null. The single most useful string the
// engine produces when it fails.
extern "C" JNIEXPORT jstring JNICALL
Java_com_doomscape_wallpaper_DoomEngine_nativeLastEngineError(JNIEnv *env, jclass)
{
   pthread_mutex_lock(&g_fault_mutex);
   std::string s(g_last_engine_error);
   pthread_mutex_unlock(&g_fault_mutex);
   if (s.empty())
      return nullptr;
   return env->NewStringUTF(s.c_str());
}

// The last kEngineRingLines lines of engine output, oldest first, newline
// separated. Context matters: I_Error's own line is usually preceded by the
// line saying what it was doing.
extern "C" JNIEXPORT jstring JNICALL
Java_com_doomscape_wallpaper_DoomEngine_nativeEngineLogTail(JNIEnv *env, jclass)
{
   pthread_mutex_lock(&g_fault_mutex);
   std::string out;
   for (int i = 0; i < g_engine_ring_count; ++i)
   {
      int idx = (g_engine_ring_next - g_engine_ring_count + i
                 + 2 * kEngineRingLines) % kEngineRingLines;
      out += g_engine_ring[idx];
      out += '\n';
   }
   pthread_mutex_unlock(&g_fault_mutex);
   if (out.empty())
      return nullptr;
   return env->NewStringUTF(out.c_str());
}

// Whether SDL_main has returned in this process.
extern "C" JNIEXPORT jboolean JNICALL
Java_com_doomscape_wallpaper_DoomEngine_nativeEngineHasExited(JNIEnv *, jclass)
{
   pthread_mutex_lock(&g_fault_mutex);
   bool e = g_engine_exited;
   pthread_mutex_unlock(&g_fault_mutex);
   return e ? JNI_TRUE : JNI_FALSE;
}

// SDL_main's return status. Meaningful only once nativeEngineHasExited is true.
extern "C" JNIEXPORT jint JNICALL
Java_com_doomscape_wallpaper_DoomEngine_nativeEngineExitRc(JNIEnv *, jclass)
{
   pthread_mutex_lock(&g_fault_mutex);
   int rc = g_engine_exit_rc;
   pthread_mutex_unlock(&g_fault_mutex);
   return rc;
}

#endif // __ANDROID__
