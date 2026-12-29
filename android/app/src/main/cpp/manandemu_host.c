/*
 * Manandemu minimal libretro host (original code for this project).
 *
 * dlopen a bundled libretro core by path, run it with video rendered
 * into an ANativeWindow, pull-based audio, joypad + pointer input, and
 * SRAM save/load. 0.6.7: SOFTWARE path only. On device the core never
 * asked melonds_render_mode and never called SET_HW_RENDER (hw_frames=0)
 * even with EGL up, so EGL is no longer initialised, preferred HW render
 * is NONE, SET_HW_RENDER is refused cleanly, and the threaded software
 * renderer is forced enabled (Java forced it disabled; core help says
 * leave enabled). HW/EGL code below stays dormant for a future attempt.
 */
#define _GNU_SOURCE 1 /* RTLD_DEFAULT for get_proc_address fallback */
#include <jni.h>
#include <android/log.h>
#include <android/native_window.h>
#include <android/native_window_jni.h>
#include <EGL/egl.h>
#include <GLES3/gl3.h>
#include <dlfcn.h>
#include <stdarg.h>
#include <stdbool.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <pthread.h>
#include <unistd.h>
#include <signal.h>
#include <fcntl.h>
#include <time.h>
#include <ucontext.h>
#include <sys/stat.h>
#include <errno.h>

#define LOG_TAG "ManandemuHost"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

/* ---- Minimal libretro API declarations (public ABI) ---- */
#define RETRO_ENVIRONMENT_EXPERIMENTAL 0x10000
enum {
    /* Official libretro.h command numbers. 0.6.3 had these off by one
     * from GET_AUDIO_VIDEO_ENABLE on: e.g. SET_MESSAGE_EXT (60) was
     * handled as GET_MESSAGE_INTERFACE_VERSION (writing 1 into the
     * message pointer) and GET_INPUT_MAX_USERS (61) as SET_MESSAGE_EXT
     * (snprintf %s on an integer) -> SIGSEGV in the :nds process. */
    ENV_SET_ROTATION = 1,
    ENV_GET_OVERSCAN = 2,
    ENV_GET_CAN_DUPE = 3,
    ENV_SET_MESSAGE = 6,
    ENV_SHUTDOWN = 7,
    ENV_SET_PERFORMANCE_LEVEL = 8,
    ENV_GET_SYSTEM_DIRECTORY = 9,
    ENV_SET_PIXEL_FORMAT = 10,
    ENV_SET_INPUT_DESCRIPTORS = 11,
    ENV_SET_KEYBOARD_CALLBACK = 12,
    ENV_SET_DISK_CONTROL_INTERFACE = 13,
    ENV_SET_HW_RENDER = 14,
    ENV_GET_VARIABLE = 15,
    ENV_SET_VARIABLES = 16,
    ENV_GET_VARIABLE_UPDATE = 17,
    ENV_SET_SUPPORT_NO_GAME = 18,
    ENV_GET_LIBRETRO_PATH = 19,
    ENV_SET_FRAME_TIME_CALLBACK = 20,
    ENV_SET_AUDIO_CALLBACK = 21,
    ENV_GET_RUMBLE_INTERFACE = 23,
    ENV_GET_INPUT_DEVICE_CAPABILITIES = 24,
    ENV_GET_SENSOR_INTERFACE = 25,
    ENV_GET_LOG_INTERFACE = 27,
    ENV_GET_PERF_INTERFACE = 28,
    ENV_GET_CONTENT_DIRECTORY = 30,
    ENV_GET_SAVE_DIRECTORY = 31,
    ENV_SET_SYSTEM_AV_INFO = 32,
    ENV_SET_PROC_ADDRESS_CALLBACK = 33,
    ENV_SET_SUBSYSTEM_INFO = 34,
    ENV_SET_CONTROLLER_INFO = 35,
    ENV_SET_MEMORY_MAPS = 36,
    ENV_SET_GEOMETRY = 37,
    ENV_GET_USERNAME = 38,
    ENV_GET_LANGUAGE = 39,
    ENV_GET_CURRENT_SOFTWARE_FRAMEBUFFER = 40,
    ENV_GET_HW_RENDER_INTERFACE = 41,
    ENV_SET_SUPPORT_ACHIEVEMENTS = 42,
    ENV_SET_HW_RENDER_CONTEXT_NEGOTIATION_INTERFACE = 43,
    ENV_SET_SERIALIZATION_QUIRKS = 44,
    ENV_GET_VFS_INTERFACE = 45,
    ENV_GET_LED_INTERFACE = 46,
    ENV_GET_AUDIO_VIDEO_ENABLE = 47,
    ENV_GET_MIDI_INTERFACE = 48,
    ENV_GET_FASTFORWARDING = 49,
    ENV_GET_TARGET_REFRESH_RATE = 50,
    ENV_GET_INPUT_BITMASKS = 51,
    ENV_GET_CORE_OPTIONS_VERSION = 52,
    ENV_SET_CORE_OPTIONS = 53,
    ENV_SET_CORE_OPTIONS_INTL = 54,
    ENV_SET_CORE_OPTIONS_DISPLAY = 55,
    ENV_GET_PREFERRED_HW_RENDER = 56,
    ENV_GET_DISK_CONTROL_INTERFACE_VERSION = 57,
    ENV_SET_DISK_CONTROL_EXT_INTERFACE = 58,
    ENV_GET_MESSAGE_INTERFACE_VERSION = 59,
    ENV_SET_MESSAGE_EXT = 60,
    ENV_GET_INPUT_MAX_USERS = 61,
    ENV_SET_AUDIO_BUFFER_STATUS_CALLBACK = 62,
    ENV_SET_MINIMUM_AUDIO_LATENCY = 63,
    ENV_SET_FASTFORWARDING_OVERRIDE = 64,
    ENV_SET_CONTENT_INFO_OVERRIDE = 65,
    ENV_GET_GAME_INFO_EXT = 66,
    ENV_SET_CORE_OPTIONS_V2 = 67,
    ENV_SET_CORE_OPTIONS_V2_INTL = 68,
    ENV_SET_CORE_OPTIONS_UPDATE_DISPLAY_CALLBACK = 69,
    ENV_SET_VARIABLE = 70,
    ENV_GET_THROTTLE_STATE = 71,
    ENV_GET_SAVESTATE_CONTEXT = 72,
    ENV_GET_HW_RENDER_CONTEXT_NEGOTIATION_INTERFACE_SUPPORT = 73,
    ENV_GET_JIT_CAPABLE = 74,
    ENV_GET_MICROPHONE_INTERFACE = 75,
    ENV_GET_DEVICE_POWER = 77,
    ENV_SET_NETPACKET_INTERFACE = 78
};
enum { PIXFMT_0RGB1555 = 0, PIXFMT_XRGB8888 = 1, PIXFMT_RGB565 = 2 };
enum { DEVICE_JOYPAD = 1, DEVICE_POINTER = 6 };
enum { MEMORY_SAVE_RAM = 0 };

struct retro_system_info {
    const char *library_name;
    const char *library_version;
    const char *valid_extensions;
    bool need_fullpath;
    bool block_extract;
};
struct retro_game_geometry {
    unsigned base_width, base_height, max_width, max_height;
    float aspect_ratio;
};
struct retro_system_timing { double fps; double sample_rate; };
struct retro_system_av_info {
    struct retro_game_geometry geometry;
    struct retro_system_timing timing;
};
struct retro_game_info {
    const char *path;
    const void *data;
    size_t size;
    const char *meta;
};
struct retro_variable { const char *key; const char *value; };
struct retro_log_callback {
    void (*log)(int level, const char *fmt, ...);
};
struct retro_message_ext {
    const char *msg;
    unsigned duration;
    unsigned priority;
    int level;
    int target;
    int type;
    int progress;
};
struct retro_rumble_interface {
    bool (*set_rumble_state)(unsigned port, int effect, uint16_t strength);
};
enum { HWCTX_NONE = 0, HWCTX_OPENGL = 1, HWCTX_OPENGLES2 = 2,
       HWCTX_OPENGL_CORE = 3, HWCTX_OPENGLES3 = 4, HWCTX_OPENGLES_VERSION = 5 };
/* Field order is the libretro ABI: core fills context_type/reset/destroy,
 * depth/stencil/bottom_left_origin/version; frontend fills
 * get_current_framebuffer/get_proc_address. */
struct retro_hw_render_callback {
    int context_type;
    void (*context_reset)(void);
    uintptr_t (*get_current_framebuffer)(void);
    void *(*get_proc_address)(const char *sym);
    bool depth, stencil, bottom_left_origin;
    unsigned version_major, version_minor;
    bool cache_context;
    void (*context_destroy)(void);
    bool debug_context;
};
struct retro_core_option_value { const char *value, *label; };
#define CORE_OPTION_VALUES_MAX 128 /* RETRO_NUM_CORE_OPTION_VALUES_MAX */
struct retro_core_option_definition {
    const char *key, *desc, *info;
    struct retro_core_option_value values[CORE_OPTION_VALUES_MAX];
    const char *default_value;
};
struct retro_core_option_v2_definition {
    const char *key, *desc, *desc_categorized, *info, *info_categorized,
               *category_key;
    struct retro_core_option_value values[CORE_OPTION_VALUES_MAX];
    const char *default_value;
};
struct retro_core_options_v2 {
    void *categories;
    struct retro_core_option_v2_definition *definitions;
};
struct retro_core_options_intl {
    struct retro_core_option_definition *us, *local;
};
struct retro_core_options_v2_intl {
    struct retro_core_options_v2 *us, *local;
};

typedef bool (*env_cb_t)(unsigned cmd, void *data);
typedef void (*video_cb_t)(const void *data, unsigned w, unsigned h, size_t pitch);
typedef void (*audio_cb_t)(int16_t left, int16_t right);
typedef size_t (*audio_batch_cb_t)(const int16_t *data, size_t frames);
typedef void (*input_poll_cb_t)(void);
typedef int16_t (*input_state_cb_t)(unsigned port, unsigned device,
                                    unsigned index, unsigned id);

/* ---- Host state ---- */
static void *g_core_handle = NULL;
static bool g_running = false;
static ANativeWindow *g_window = NULL;
static int g_window_w = 0, g_window_h = 0;
static volatile int g_view_w = 0, g_view_h = 0;
static volatile int g_layout = 0; /*0 side(2nd left) 1 stacked 2 top-only 3 bottom-only 4 side swapped 5 stacked swapped*/
/* ManandEmu 0.6.0 visual hacks: scaling multiplier + shader preset.
 * shader: 0 none 1 bilinear 2 sharp_bilinear 3 lcd_grid 4 crt 5 color_boost */
static volatile int g_scale_hack = 1;
static volatile int g_shader_hack = 0;
/* last Primary (top) screen, ARGB, for Learning Screen OCR capture */
static uint32_t g_capture[256 * 192];
static volatile int g_capture_w = 0, g_capture_h = 0;
static pthread_mutex_t g_capture_lock = PTHREAD_MUTEX_INITIALIZER;
static int g_pixel_format = PIXFMT_0RGB1555;
static unsigned g_frame_w = 0, g_frame_h = 0;
static double g_fps = 60.0, g_sample_rate = 44100.0;
static volatile int g_input_mask = 0;
static volatile int g_pointer_x = 0, g_pointer_y = 0;
static volatile int g_pointer_pressed = 0;
static long g_frames = 0, g_hw_frames = 0;
static long g_null_frames = 0, g_lock_fails = 0, g_audio_frames = 0;
static long g_nonblack = -1; /* sampled non-black pixels in last frame */
static pthread_mutex_t g_window_lock = PTHREAD_MUTEX_INITIALIZER;
static char g_system_dir[1024] = "";
static char g_save_dir[1024] = "";
static char g_last_error[512] = "";
static char g_core_msg[512] = ""; /* last message the core showed */
static bool g_shutdown = false;
static void *g_game_data = NULL; /* ROM bytes handed to the core (0.6.5) */
static size_t g_game_size = 0;
/* Core Settings (melonDS page) overrides, set from Java before start. */
static struct { char key[64], value[64]; } g_overrides[8];
static int g_n_overrides;
static long g_nonblack_top = -1, g_nonblack_bot = -1;
static long g_mean_lum_top = -1, g_mean_lum_bot = -1; /* 0..255, sampled */
/* GLES3 HW render state (emu thread only). */
static EGLDisplay g_egl_dpy = EGL_NO_DISPLAY;
static EGLContext g_egl_ctx = EGL_NO_CONTEXT;
static EGLSurface g_egl_surf = EGL_NO_SURFACE; /* NO_SURFACE = surfaceless */
static bool g_egl_ready = false;
static struct retro_hw_render_callback g_hw_cb;
static bool g_hw_active = false, g_hw_reset_pending = false;
static GLuint g_hw_fbo = 0, g_hw_tex = 0, g_hw_ds = 0;
static unsigned g_hw_fbo_w = 0, g_hw_fbo_h = 0;
static uint8_t *g_hw_buf = NULL, *g_hw_row = NULL;
static size_t g_hw_buf_cap = 0, g_hw_row_cap = 0;
static bool g_first_frame_logged = false;

static void (*p_retro_init)(void);
static void (*p_retro_deinit)(void);
static void (*p_retro_set_environment)(env_cb_t);
static void (*p_retro_set_video_refresh)(video_cb_t);
static void (*p_retro_set_audio_sample)(audio_cb_t);
static void (*p_retro_set_audio_sample_batch)(audio_batch_cb_t);
static void (*p_retro_set_input_poll)(input_poll_cb_t);
static void (*p_retro_set_input_state)(input_state_cb_t);
static void (*p_retro_get_system_info)(struct retro_system_info *);
static void (*p_retro_get_system_av_info)(struct retro_system_av_info *);
static bool (*p_retro_load_game)(const struct retro_game_info *);
static void (*p_retro_unload_game)(void);
static void (*p_retro_run)(void);
static void *(*p_retro_get_memory_data)(unsigned);
static size_t (*p_retro_get_memory_size)(unsigned);

/* Audio ring buffer (interleaved stereo int16). */
#define AUDIO_RING_SAMPLES (1 << 16)
static int16_t g_audio_ring[AUDIO_RING_SAMPLES];
static size_t g_audio_head = 0, g_audio_tail = 0;
static pthread_mutex_t g_audio_lock = PTHREAD_MUTEX_INITIALIZER;

static void audio_push(const int16_t *data, size_t samples) {
    pthread_mutex_lock(&g_audio_lock);
    for (size_t i = 0; i < samples; i++) {
        size_t next = (g_audio_head + 1) % AUDIO_RING_SAMPLES;
        if (next == g_audio_tail) break; /* drop on overflow */
        g_audio_ring[g_audio_head] = data[i];
        g_audio_head = next;
    }
    pthread_mutex_unlock(&g_audio_lock);
}

/* Crash stage log: last stage before a native crash, in
 * GBA DS/nds_crash.log. Signal handler uses only async-signal-safe calls. */
static char g_crash_log[1024] = "";
static void crash_stage(const char *msg) {
    if (!g_crash_log[0]) return;
    int fd = open(g_crash_log, O_WRONLY | O_CREAT | O_APPEND, 0644);
    if (fd < 0) return;
    char buf[640];
    int n = snprintf(buf, sizeof(buf), "[host pid %d] %s\n", (int)getpid(), msg);
    if (n > 0) { ssize_t w = write(fd, buf, (size_t)n); (void)w; }
    close(fd);
}
/* Boot/error diagnostics beside nds_crash.log: nds_boot.log and
 * (0.6.5) nds_error.log for load failures. */
static void named_log(const char *name, const char *fmt, va_list ap) {
    if (!g_crash_log[0]) return;
    char path[1024];
    snprintf(path, sizeof(path), "%s", g_crash_log);
    char *slash = strrchr(path, '/');
    if (slash) snprintf(slash + 1, sizeof(path) - (size_t)(slash + 1 - path), "%s", name);
    int fd = open(path, O_WRONLY | O_CREAT | O_APPEND, 0644);
    if (fd < 0) return;
    char buf[1024];
    int n = vsnprintf(buf, sizeof(buf), fmt, ap);
    if (n > 0) {
        if (n >= (int)sizeof(buf) - 1) n = (int)sizeof(buf) - 2;
        buf[n++] = '\n';
        ssize_t w = write(fd, buf, (size_t)n); (void)w;
    }
    close(fd);
}
static void boot_log(const char *fmt, ...) {
    va_list ap; va_start(ap, fmt); named_log("nds_boot.log", fmt, ap); va_end(ap);
}
static void error_log(const char *fmt, ...) {
    va_list ap; va_start(ap, fmt); named_log("nds_error.log", fmt, ap); va_end(ap);
}
static void crash_signal(int sig, siginfo_t *info, void *uctx) {
    char msg[256];
    void *fault = info ? info->si_addr : NULL;
    unsigned long pc = 0, lr = 0;
#if defined(__aarch64__)
    if (uctx) {
        ucontext_t *uc = (ucontext_t *)uctx;
        pc = (unsigned long)uc->uc_mcontext.pc;
        lr = (unsigned long)uc->uc_mcontext.regs[30];
    }
#else
    (void)uctx;
#endif
    snprintf(msg, sizeof(msg),
             "NATIVE CRASH signal %d (%s) fault=%p pc=0x%lx lr=0x%lx",
             sig, sig == SIGSEGV ? "SIGSEGV" : sig == SIGABRT ? "SIGABRT" :
             sig == SIGBUS ? "SIGBUS" : sig == SIGFPE ? "SIGFPE" : "?",
             fault, pc, lr);
    crash_stage(msg);
    signal(sig, SIG_DFL);
    raise(sig);
}
JNIEXPORT void JNICALL
Java_id_manandemu_app_NativeHost_nativeSetCrashLog(JNIEnv *env, jclass clazz,
                                                   jstring path) {
    (void)clazz;
    const char *p = path ? (*env)->GetStringUTFChars(env, path, NULL) : NULL;
    if (p) snprintf(g_crash_log, sizeof(g_crash_log), "%s", p);
    if (p) (*env)->ReleaseStringUTFChars(env, path, p);
    struct sigaction sa; memset(&sa, 0, sizeof(sa));
    sa.sa_sigaction = crash_signal;
    sa.sa_flags = SA_SIGINFO;
    sigaction(SIGSEGV, &sa, NULL);
    sigaction(SIGABRT, &sa, NULL);
    sigaction(SIGBUS, &sa, NULL);
    sigaction(SIGFPE, &sa, NULL);
    crash_stage("crash handler installed");
}

static int g_core_log_lines;
static void core_log(int level, const char *fmt, ...) {
    char buf[1024];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    size_t n = strlen(buf);
    while (n && (buf[n-1] == '\n' || buf[n-1] == '\r')) buf[--n] = 0;
    LOGI("[core] %s", buf);
    /* Renderer fallback/init messages must land in nds_boot.log. */
    if (g_core_log_lines < 300) {
        g_core_log_lines++;
        boot_log("[core lvl=%d] %s", level, buf);
        if (g_core_log_lines == 300) boot_log("[core] log cap 300 reached");
    }
}

static bool rumble_stub(unsigned port, int effect, uint16_t strength) {
    (void)port; (void)effect; (void)strength;
    return true;
}
static void present_frame(const void *data, unsigned w, unsigned h,
                          size_t pitch, int fmt, bool is_hw);

/* ---- GLES3 HW render: surfaceless/pbuffer EGL + host FBO ---- */
static bool egl_make_current(void) {
    static bool fail_logged;
    if (!g_egl_ready) return false;
    if (eglGetCurrentContext() == g_egl_ctx) { fail_logged = false; return true; }
    if (eglMakeCurrent(g_egl_dpy, g_egl_surf, g_egl_surf, g_egl_ctx)) {
        fail_logged = false;
        return true;
    }
    if (!fail_logged) {
        fail_logged = true;
        boot_log("EGL makeCurrent FAILED err=0x%x", eglGetError());
    }
    return false;
}
static bool hw_ensure_fbo(unsigned w, unsigned h) {
    if (!egl_make_current()) return false;
    if (g_hw_fbo && w <= g_hw_fbo_w && h <= g_hw_fbo_h) return true;
    unsigned nw = w > g_hw_fbo_w ? w : g_hw_fbo_w;
    unsigned nh = h > g_hw_fbo_h ? h : g_hw_fbo_h;
    if (nw < 1024) nw = 1024;
    if (nh < 1024) nh = 1024;
    if (nw > 4096 || nh > 4096) {
        boot_log("HW FBO request %ux%u too large, keeping %ux%u",
                 w, h, g_hw_fbo_w, g_hw_fbo_h);
        return g_hw_fbo != 0;
    }
    if (g_hw_fbo) glDeleteFramebuffers(1, &g_hw_fbo);
    if (g_hw_tex) glDeleteTextures(1, &g_hw_tex);
    if (g_hw_ds) glDeleteRenderbuffers(1, &g_hw_ds);
    g_hw_fbo = g_hw_tex = g_hw_ds = 0;
    glGenTextures(1, &g_hw_tex);
    glBindTexture(GL_TEXTURE_2D, g_hw_tex);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE);
    glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE);
    glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA8, (GLsizei)nw, (GLsizei)nh, 0,
                 GL_RGBA, GL_UNSIGNED_BYTE, NULL);
    glGenFramebuffers(1, &g_hw_fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, g_hw_fbo);
    glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0,
                           GL_TEXTURE_2D, g_hw_tex, 0);
    glGenRenderbuffers(1, &g_hw_ds);
    glBindRenderbuffer(GL_RENDERBUFFER, g_hw_ds);
    glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH24_STENCIL8,
                          (GLsizei)nw, (GLsizei)nh);
    glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT,
                              GL_RENDERBUFFER, g_hw_ds);
    GLenum st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    if (st != GL_FRAMEBUFFER_COMPLETE) { /* retry color-only */
        boot_log("HW FBO with depth/stencil incomplete status=0x%x, retrying color-only", st);
        glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_STENCIL_ATTACHMENT,
                                  GL_RENDERBUFFER, 0);
        glDeleteRenderbuffers(1, &g_hw_ds);
        g_hw_ds = 0;
        st = glCheckFramebufferStatus(GL_FRAMEBUFFER);
    }
    glBindFramebuffer(GL_FRAMEBUFFER, 0);
    glBindTexture(GL_TEXTURE_2D, 0);
    glBindRenderbuffer(GL_RENDERBUFFER, 0);
    if (st != GL_FRAMEBUFFER_COMPLETE) {
        boot_log("HW FBO %ux%u FAILED status=0x%x glerr=0x%x", nw, nh, st, glGetError());
        glDeleteFramebuffers(1, &g_hw_fbo);
        glDeleteTextures(1, &g_hw_tex);
        g_hw_fbo = g_hw_tex = 0;
        g_hw_fbo_w = g_hw_fbo_h = 0;
        return false;
    }
    g_hw_fbo_w = nw;
    g_hw_fbo_h = nh;
    boot_log("HW FBO ready id=%u %ux%u depth_stencil=%d", g_hw_fbo, nw, nh, g_hw_ds != 0);
    return true;
}
static uintptr_t hw_get_current_framebuffer(void) {
    hw_ensure_fbo(g_frame_w ? g_frame_w : 256, g_frame_h ? g_frame_h : 384);
    return (uintptr_t)g_hw_fbo;
}
static void *hw_get_proc_address(const char *sym) {
    void *p = (void *)eglGetProcAddress(sym);
    if (!p) p = dlsym(RTLD_DEFAULT, sym); /* core GLES fns on some drivers */
    return p;
}
/* Create the EGL/GLES3 context before retro_set_environment/load_game so
 * melonds_render_mode can be answered from g_egl_ready. Failure leaves
 * g_egl_ready=false: render mode forced to Software, HW refused. */
static bool egl_init(void) {
    if (g_egl_ready) return true;
    g_egl_dpy = eglGetDisplay(EGL_DEFAULT_DISPLAY);
    if (g_egl_dpy == EGL_NO_DISPLAY) {
        boot_log("EGL FAILED: eglGetDisplay err=0x%x", eglGetError());
        return false;
    }
    EGLint emaj = 0, emin = 0;
    if (!eglInitialize(g_egl_dpy, &emaj, &emin)) {
        boot_log("EGL FAILED: eglInitialize err=0x%x", eglGetError());
        g_egl_dpy = EGL_NO_DISPLAY;
        return false;
    }
    eglBindAPI(EGL_OPENGL_ES_API);
    /* 0x40 = EGL_OPENGL_ES3_BIT(_KHR); literal avoids header variance. */
    const EGLint cfg_attrs[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT,
        EGL_RENDERABLE_TYPE, 0x40,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_ALPHA_SIZE, 8,
        EGL_DEPTH_SIZE, 24, EGL_STENCIL_SIZE, 8, EGL_NONE
    };
    const EGLint cfg_attrs_min[] = {
        EGL_SURFACE_TYPE, EGL_PBUFFER_BIT, EGL_RENDERABLE_TYPE, 0x40,
        EGL_RED_SIZE, 8, EGL_GREEN_SIZE, 8, EGL_BLUE_SIZE, 8, EGL_NONE
    };
    EGLConfig cfg;
    EGLint ncfg = 0;
    if (!eglChooseConfig(g_egl_dpy, cfg_attrs, &cfg, 1, &ncfg) || ncfg < 1) {
        boot_log("EGL config RGBA8+D24S8 not found err=0x%x, trying minimal", eglGetError());
        if (!eglChooseConfig(g_egl_dpy, cfg_attrs_min, &cfg, 1, &ncfg) || ncfg < 1) {
            boot_log("EGL FAILED: no GLES3 config err=0x%x", eglGetError());
            eglTerminate(g_egl_dpy);
            g_egl_dpy = EGL_NO_DISPLAY;
            return false;
        }
    }
    /* Prefer ES 3.1 (melonDS "OpenGL (Compute)" needs it), fall back 3.0.
     * 0x30FB = EGL_CONTEXT_MINOR_VERSION(_KHR). An ES3 context also
     * serves a core asking for OPENGLES2. */
    const EGLint ctx31[] = {EGL_CONTEXT_CLIENT_VERSION, 3, 0x30FB, 1, EGL_NONE};
    const EGLint ctx30[] = {EGL_CONTEXT_CLIENT_VERSION, 3, EGL_NONE};
    g_egl_ctx = eglCreateContext(g_egl_dpy, cfg, EGL_NO_CONTEXT, ctx31);
    if (g_egl_ctx == EGL_NO_CONTEXT) {
        boot_log("EGL ES3.1 context failed err=0x%x, trying ES3.0", eglGetError());
        g_egl_ctx = eglCreateContext(g_egl_dpy, cfg, EGL_NO_CONTEXT, ctx30);
    }
    if (g_egl_ctx == EGL_NO_CONTEXT) {
        boot_log("EGL FAILED: eglCreateContext err=0x%x", eglGetError());
        eglTerminate(g_egl_dpy);
        g_egl_dpy = EGL_NO_DISPLAY;
        return false;
    }
    g_egl_surf = EGL_NO_SURFACE;
    bool surfaceless = eglMakeCurrent(g_egl_dpy, EGL_NO_SURFACE,
                                      EGL_NO_SURFACE, g_egl_ctx);
    if (!surfaceless) {
        const EGLint pb_attrs[] = {EGL_WIDTH, 16, EGL_HEIGHT, 16, EGL_NONE};
        g_egl_surf = eglCreatePbufferSurface(g_egl_dpy, cfg, pb_attrs);
        if (g_egl_surf == EGL_NO_SURFACE ||
            !eglMakeCurrent(g_egl_dpy, g_egl_surf, g_egl_surf, g_egl_ctx)) {
            boot_log("EGL FAILED: makeCurrent (surfaceless+pbuffer) err=0x%x", eglGetError());
            if (g_egl_surf != EGL_NO_SURFACE) eglDestroySurface(g_egl_dpy, g_egl_surf);
            eglDestroyContext(g_egl_dpy, g_egl_ctx);
            eglTerminate(g_egl_dpy);
            g_egl_dpy = EGL_NO_DISPLAY;
            g_egl_ctx = EGL_NO_CONTEXT;
            g_egl_surf = EGL_NO_SURFACE;
            return false;
        }
    }
    g_egl_ready = true;
    boot_log("EGL OK %d.%d %s GL_VERSION=%s RENDERER=%s", emaj, emin,
             surfaceless ? "surfaceless" : "pbuffer16",
             (const char *)glGetString(GL_VERSION),
             (const char *)glGetString(GL_RENDERER));
    if (!hw_ensure_fbo(256, 384)) {
        boot_log("EGL OK but FBO failed: falling back to software renderer");
        /* egl_cleanup() is defined below; inline teardown via flag path */
        g_egl_ready = false;
        eglMakeCurrent(g_egl_dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
        if (g_egl_surf != EGL_NO_SURFACE) eglDestroySurface(g_egl_dpy, g_egl_surf);
        eglDestroyContext(g_egl_dpy, g_egl_ctx);
        eglTerminate(g_egl_dpy);
        g_egl_dpy = EGL_NO_DISPLAY;
        g_egl_ctx = EGL_NO_CONTEXT;
        g_egl_surf = EGL_NO_SURFACE;
        return false;
    }
    return true;
}
/* Call the core's context_destroy while our context is still current.
 * Only if context_reset actually ran (g_hw_active). */
static void hw_context_destroy(void) {
    if (g_hw_active && g_hw_cb.context_destroy && egl_make_current()) {
        boot_log("calling core context_destroy");
        g_hw_cb.context_destroy();
    }
    g_hw_active = false;
    g_hw_reset_pending = false;
}
static void egl_cleanup(void) {
    if (g_egl_dpy == EGL_NO_DISPLAY) { g_egl_ready = false; return; }
    if (g_egl_ready && egl_make_current()) {
        if (g_hw_fbo) glDeleteFramebuffers(1, &g_hw_fbo);
        if (g_hw_tex) glDeleteTextures(1, &g_hw_tex);
        if (g_hw_ds) glDeleteRenderbuffers(1, &g_hw_ds);
    }
    g_hw_fbo = g_hw_tex = g_hw_ds = 0;
    g_hw_fbo_w = g_hw_fbo_h = 0;
    eglMakeCurrent(g_egl_dpy, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT);
    if (g_egl_surf != EGL_NO_SURFACE) eglDestroySurface(g_egl_dpy, g_egl_surf);
    if (g_egl_ctx != EGL_NO_CONTEXT) eglDestroyContext(g_egl_dpy, g_egl_ctx);
    eglTerminate(g_egl_dpy);
    g_egl_dpy = EGL_NO_DISPLAY;
    g_egl_ctx = EGL_NO_CONTEXT;
    g_egl_surf = EGL_NO_SURFACE;
    g_egl_ready = false;
    g_hw_active = false;
    g_hw_reset_pending = false;
    memset(&g_hw_cb, 0, sizeof(g_hw_cb));
    free(g_hw_buf); g_hw_buf = NULL; g_hw_buf_cap = 0;
    free(g_hw_row); g_hw_row = NULL; g_hw_row_cap = 0;
    boot_log("EGL cleanup done");
}

/* ---- Core-option definition logging (diagnostics) ---- */
static void log_option_values(const char *src, const char *key,
                              struct retro_core_option_value *vals,
                              const char *def) {
    (void)vals;
    boot_log("core option def [%s] %s default=%s",
             src, key, def ? def : "(null)");
}
static void parse_option_defs_v1(const char *src,
                                 struct retro_core_option_definition *defs) {
    if (!defs) return;
    int i;
    for (i = 0; i < 512 && defs[i].key; i++)
        log_option_values(src, defs[i].key, defs[i].values, defs[i].default_value);
    boot_log("core option defs [%s] count=%d", src, i);
}
static void parse_option_defs_v2(const char *src,
                                 struct retro_core_option_v2_definition *defs) {
    if (!defs) return;
    int i;
    for (i = 0; i < 512 && defs[i].key; i++)
        log_option_values(src, defs[i].key, defs[i].values, defs[i].default_value);
    boot_log("core option defs [%s] count=%d", src, i);
}
static char g_var_logged[64][64];
static int g_n_var_logged;
static void log_var_once(const char *key, const char *val) {
    if (!key) key = "?";
    for (int i = 0; i < g_n_var_logged; i++)
        if (!strcmp(g_var_logged[i], key)) return;
    if (g_n_var_logged < 64)
        snprintf(g_var_logged[g_n_var_logged++], 64, "%s", key);
    boot_log("GET_VARIABLE %s -> %s", key, val ? val : "(core default)");
}
static bool environment_dispatch(unsigned cmd, void *data) {
    /* Cores may probe with data == NULL; never deref it blindly. */
    if (!data) {
        switch (cmd) {
            case ENV_SET_SUPPORT_NO_GAME:
            case ENV_SET_PERFORMANCE_LEVEL:
                return true;
            default:
                return false;
        }
    }
    switch (cmd) {
        case ENV_GET_OVERSCAN:
            *(bool *)data = false;
            return true;
        case ENV_SET_ROTATION:
        case ENV_SET_PERFORMANCE_LEVEL:
        case ENV_SET_SUPPORT_NO_GAME:
            return true;
        case ENV_GET_RUMBLE_INTERFACE:
            ((struct retro_rumble_interface *)data)->set_rumble_state = rumble_stub;
            return true;
        case ENV_GET_JIT_CAPABLE:
            *(bool *)data = true;
            return true;
        case ENV_GET_CAN_DUPE:
            *(bool *)data = true;
            return true;
        case ENV_GET_SYSTEM_DIRECTORY:
        case ENV_GET_CONTENT_DIRECTORY:
            *(const char **)data = g_system_dir;
            return true;
        case ENV_GET_SAVE_DIRECTORY:
            *(const char **)data = g_save_dir;
            return true;
        case ENV_SET_PIXEL_FORMAT:
            g_pixel_format = *(const int *)data;
            LOGI("pixel format %d", g_pixel_format);
            return g_pixel_format == PIXFMT_0RGB1555 ||
                   g_pixel_format == PIXFMT_XRGB8888 ||
                   g_pixel_format == PIXFMT_RGB565;
        case ENV_GET_VARIABLE: {
            /* Force only what we know is valid: built-in BIOS/firmware,
             * direct boot, and the renderer matching our capability
             * (OpenGL when the EGL/GLES3 context is up, else Software).
             * Everything else (console mode, screen layout, threaded
             * renderer) keeps the core default unless Java overrode it
             * via nativeSetCoreOption, which always wins. */
            static const struct { const char *key, *value; } forced[] = {
                {"melonds_sysfile_mode", "builtin"},
                {"melonds_boot_mode", "direct"},
            };
            struct retro_variable *var = (struct retro_variable *)data;
            var->value = NULL; /* core default for everything else */
            if (var->key && !strcmp(var->key, "melonds_threaded_renderer")) {
                /* Java forced "disabled"; core help: leave enabled.
                 * Prime suspect for unfinished/black software frames. */
                var->value = "enabled";
                boot_log("GET_VARIABLE melonds_threaded_renderer -> enabled (host-forced, Java override ignored)");
                return true;
            }
            if (var->key) {
                for (int i = 0; i < g_n_overrides; i++)
                    if (!strcmp(var->key, g_overrides[i].key)) {
                        var->value = g_overrides[i].value;
                        break;
                    }
                if (!var->value && !strcmp(var->key, "melonds_render_mode"))
                    var->value = "Software"; /* single chosen path, see header */
                if (!var->value)
                    for (size_t i = 0; i < sizeof(forced) / sizeof(forced[0]); i++)
                        if (!strcmp(var->key, forced[i].key)) {
                            var->value = forced[i].value;
                            break;
                        }
            }
            log_var_once(var->key, var->value);
            return true;
        }
        case ENV_SET_MESSAGE: {
            const char *msg = *(const char *const *)data;
            if (msg) {
                snprintf(g_core_msg, sizeof(g_core_msg), "%s", msg);
                LOGI("[core message] %s", msg);
                boot_log("[core message] %s", msg);
            }
            return true;
        }
        case ENV_SET_MESSAGE_EXT: {
            const struct retro_message_ext *m =
                (const struct retro_message_ext *)data;
            if (m->msg) {
                snprintf(g_core_msg, sizeof(g_core_msg), "%s", m->msg);
                LOGI("[core message ext] %s", m->msg);
                boot_log("[core message ext] %s", m->msg);
            }
            return true;
        }
        case ENV_SHUTDOWN:
            g_shutdown = true;
            snprintf(g_core_msg, sizeof(g_core_msg),
                     "Core meminta berhenti (shutdown). %s", g_core_msg);
            LOGE("core requested shutdown");
            return true;
        case ENV_GET_PREFERRED_HW_RENDER:
            *(unsigned *)data = HWCTX_NONE; /* software path */
            return true;
        case ENV_SET_HW_RENDER: {
            struct retro_hw_render_callback *cb =
                (struct retro_hw_render_callback *)data;
            bool type_ok = cb->context_type == HWCTX_OPENGLES3 ||
                           cb->context_type == HWCTX_OPENGLES2 ||
                           (cb->context_type == HWCTX_OPENGLES_VERSION &&
                            cb->version_major <= 3);
            if (!g_egl_ready || !type_ok || !cb->context_reset ||
                !egl_make_current() ||
                !hw_ensure_fbo(g_frame_w ? g_frame_w : 256,
                               g_frame_h ? g_frame_h : 384)) {
                boot_log("SET_HW_RENDER REJECTED type=%d ver=%u.%u egl_ready=%d (core must fall back to software)",
                         cb->context_type, cb->version_major,
                         cb->version_minor, g_egl_ready ? 1 : 0);
                return false;
            }
            g_hw_cb = *cb;
            cb->get_current_framebuffer = hw_get_current_framebuffer;
            cb->get_proc_address = hw_get_proc_address;
            g_hw_cb.get_current_framebuffer = hw_get_current_framebuffer;
            g_hw_cb.get_proc_address = hw_get_proc_address;
            boot_log("SET_HW_RENDER ACCEPTED type=%d ver=%u.%u depth=%d stencil=%d bottom_left=%d fbo=%u %ux%u",
                     cb->context_type, cb->version_major, cb->version_minor,
                     cb->depth ? 1 : 0, cb->stencil ? 1 : 0,
                     cb->bottom_left_origin ? 1 : 0,
                     g_hw_fbo, g_hw_fbo_w, g_hw_fbo_h);
            if (g_running) { /* re-request mid-run: reset right away */
                g_hw_cb.context_reset();
                g_hw_active = true;
                boot_log("context_reset called (immediate, mid-run)");
            } else {
                /* During load_game: defer to just after it succeeds,
                 * the order RetroArch uses and cores are tested with. */
                g_hw_reset_pending = true;
            }
            return true;
        }
        case ENV_GET_INPUT_DEVICE_CAPABILITIES:
            *(uint64_t *)data = (1ull << DEVICE_JOYPAD) | (1ull << DEVICE_POINTER);
            return true;
        case ENV_GET_INPUT_MAX_USERS:
            *(unsigned *)data = 1;
            return true;
        case ENV_GET_MESSAGE_INTERFACE_VERSION:
            *(unsigned *)data = 1;
            return true;
        case ENV_GET_DISK_CONTROL_INTERFACE_VERSION:
            *(unsigned *)data = 0;
            return true;
        /* Modern registration calls we can safely accept and ignore:
         * refusing them makes some cores treat loading as failed. */
        case ENV_SET_INPUT_DESCRIPTORS:
        case ENV_SET_KEYBOARD_CALLBACK:
        case ENV_SET_DISK_CONTROL_INTERFACE:
        case ENV_SET_DISK_CONTROL_EXT_INTERFACE:
        case ENV_SET_CONTROLLER_INFO:
        case ENV_SET_SUBSYSTEM_INFO:
        case ENV_SET_MEMORY_MAPS:
        case ENV_SET_PROC_ADDRESS_CALLBACK:
        case ENV_SET_AUDIO_BUFFER_STATUS_CALLBACK:
        case ENV_SET_MINIMUM_AUDIO_LATENCY:
        case ENV_SET_FASTFORWARDING_OVERRIDE:
        case ENV_SET_CORE_OPTIONS_UPDATE_DISPLAY_CALLBACK:
        case ENV_SET_VARIABLE:
        case ENV_SET_SUPPORT_ACHIEVEMENTS:
        case ENV_SET_SERIALIZATION_QUIRKS:
            return true;
        case ENV_GET_VARIABLE_UPDATE:
            *(bool *)data = false;
            return true;
        case ENV_SET_VARIABLES: { /* legacy: value="desc; v1|v2|...", default=v1 */
            struct retro_variable *vars = (struct retro_variable *)data;
            int i;
            for (i = 0; i < 512 && vars[i].key; i++) {
                const char *v = vars[i].value ? vars[i].value : "";
                const char *semi = strstr(v, "; ");
                char def[64] = "";
                if (semi) {
                    const char *bar = strchr(semi + 2, '|');
                    size_t dn = bar ? (size_t)(bar - (semi + 2)) : strlen(semi + 2);
                    if (dn >= sizeof(def)) dn = sizeof(def) - 1;
                    memcpy(def, semi + 2, dn);
                }
                boot_log("core option def [SET_VARIABLES] %s default=%s",
                         vars[i].key, def[0] ? def : "(?)");
            }
            boot_log("SET_VARIABLES count=%d", i);
            return true;
        }
        case ENV_SET_CORE_OPTIONS:
            parse_option_defs_v1("SET_CORE_OPTIONS",
                                 (struct retro_core_option_definition *)data);
            return true;
        case ENV_SET_CORE_OPTIONS_INTL:
            parse_option_defs_v1("SET_CORE_OPTIONS_INTL",
                                 ((struct retro_core_options_intl *)data)->us);
            return true;
        case ENV_SET_CORE_OPTIONS_V2:
            parse_option_defs_v2("SET_CORE_OPTIONS_V2",
                                 ((struct retro_core_options_v2 *)data)->definitions);
            return true;
        case ENV_SET_CORE_OPTIONS_V2_INTL: {
            struct retro_core_options_v2 *us =
                ((struct retro_core_options_v2_intl *)data)->us;
            parse_option_defs_v2("SET_CORE_OPTIONS_V2_INTL",
                                 us ? us->definitions : NULL);
            return true;
        }
        case ENV_SET_CORE_OPTIONS_DISPLAY:
            return true;
        case ENV_GET_LOG_INTERFACE:
            ((struct retro_log_callback *)data)->log = core_log;
            return true;
        case ENV_SET_GEOMETRY: {
            const struct retro_game_geometry *g =
                (const struct retro_game_geometry *)data;
            g_frame_w = g->base_width;
            g_frame_h = g->base_height;
            if (g_egl_ready && g->max_width && g->max_height)
                hw_ensure_fbo(g->max_width, g->max_height);
            return true;
        }
        case ENV_SET_SYSTEM_AV_INFO: {
            const struct retro_system_av_info *av =
                (const struct retro_system_av_info *)data;
            g_fps = av->timing.fps;
            g_sample_rate = av->timing.sample_rate;
            g_frame_w = av->geometry.base_width;
            g_frame_h = av->geometry.base_height;
            if (g_egl_ready && av->geometry.max_width && av->geometry.max_height)
                hw_ensure_fbo(av->geometry.max_width, av->geometry.max_height);
            return true;
        }
        case ENV_GET_USERNAME:
            *(const char **)data = "ManandEmu";
            return true;
        case ENV_GET_LANGUAGE:
            *(unsigned *)data = 0; /* English */
            return true;
        case ENV_GET_CORE_OPTIONS_VERSION:
            *(unsigned *)data = 2;
            return true;
        case ENV_GET_AUDIO_VIDEO_ENABLE:
            *(int *)data = 3; /* audio + video */
            return true;
        case ENV_GET_FASTFORWARDING:
            *(bool *)data = false;
            return true;
        case ENV_GET_TARGET_REFRESH_RATE:
            *(float *)data = 60.0f;
            return true;
        case ENV_GET_INPUT_BITMASKS:
            *(bool *)data = true; /* joypad id 256 returns the full mask */
            return true;
        case ENV_SET_CONTENT_INFO_OVERRIDE:
        case ENV_GET_GAME_INFO_EXT:
        case ENV_GET_VFS_INTERFACE:
        case ENV_GET_SENSOR_INTERFACE:
        case ENV_GET_MICROPHONE_INTERFACE:
        case ENV_GET_DEVICE_POWER:
        case ENV_SET_NETPACKET_INTERFACE:
        case ENV_SET_AUDIO_CALLBACK:
        case ENV_SET_FRAME_TIME_CALLBACK:
        case ENV_GET_CURRENT_SOFTWARE_FRAMEBUFFER:
        case ENV_GET_HW_RENDER_INTERFACE:
        case ENV_GET_LIBRETRO_PATH:
        case ENV_GET_PERF_INTERFACE:
        case ENV_GET_THROTTLE_STATE:
        case ENV_GET_SAVESTATE_CONTEXT:
        case ENV_SET_HW_RENDER_CONTEXT_NEGOTIATION_INTERFACE:
        case ENV_GET_HW_RENDER_CONTEXT_NEGOTIATION_INTERFACE_SUPPORT:
            /* Refused on purpose: the core must use its fallback path
             * (internal VFS, regular game_info, no mic/sensor/power). */
            return false;
        default:
            return false; /* wrapper logs cmd+result to boot log */
    }
}

/* Normalize: cores OR in RETRO_ENVIRONMENT_EXPERIMENTAL (e.g. melonDS
 * sends SET_MEMORY_MAPS as 36|0x10000); dispatch on the base command so
 * known commands are not refused. First sight of each cmd is logged
 * with its result to nds_boot.log. */
static bool g_env_seen[128];
static bool environment_cb(unsigned cmd, void *data) {
    unsigned base = cmd & ~RETRO_ENVIRONMENT_EXPERIMENTAL;
    bool r = environment_dispatch(base, data);
    if (base < 128 && !g_env_seen[base]) {
        g_env_seen[base] = true;
        boot_log("env cmd=%u exp=%d data=%s -> %s", base,
                 !!(cmd & RETRO_ENVIRONMENT_EXPERIMENTAL),
                 data ? "ptr" : "NULL", r ? "true" : "false");
    }
    return r;
}

static uint32_t convert_pixel(const uint8_t *src, int fmt) {
    if (fmt == PIXFMT_XRGB8888) {
        uint32_t v;
        memcpy(&v, src, 4);
        uint32_t r = (v >> 16) & 0xFF, g = (v >> 8) & 0xFF, b = v & 0xFF;
        return 0xFF000000u | (b << 16) | (g << 8) | r; /* ABGR for RGBA_8888 LE */
    }
    uint16_t v;
    memcpy(&v, src, 2);
    uint32_t r, g, b;
    if (fmt == PIXFMT_RGB565) {
        r = ((v >> 11) & 0x1F) << 3;
        g = ((v >> 5) & 0x3F) << 2;
        b = (v & 0x1F) << 3;
    } else { /* 0RGB1555 */
        r = ((v >> 10) & 0x1F) << 3;
        g = ((v >> 5) & 0x1F) << 3;
        b = (v & 0x1F) << 3;
    }
    return 0xFF000000u | (b << 16) | (g << 8) | r;
}

static void blit_fit(const uint8_t *data, size_t pitch, int bpp,
                     unsigned sx, unsigned sy, unsigned sw, unsigned sh,
                     ANativeWindow_Buffer *buffer,
                     int dx, int dy, int dw, int dh, int fmt) {
    if (!sw || !sh || dw <= 0 || dh <= 0) return;
    double scale = (double)dw / sw;
    double sy_scale = (double)dh / sh;
    if (sy_scale < scale) scale = sy_scale;
    int ow = (int)(sw * scale), oh = (int)(sh * scale);
    if (ow < 1) ow = 1;
    if (oh < 1) oh = 1;
    int ox = dx + (dw - ow) / 2, oy = dy + (dh - oh) / 2;
    const uint32_t step = (uint32_t)(65536.0 / scale);
    const bool blend = g_shader_hack == 1 || g_shader_hack == 2 || g_scale_hack > 1;
    const bool plain = !blend && g_shader_hack < 3;
    for (int y = 0; y < oh; y++) {
        unsigned src_y = sy + (unsigned)(((uint64_t)y * step) >> 16);
        if (src_y >= sy + sh) src_y = sy + sh - 1;
        const uint8_t *src_row = data + (size_t)src_y * pitch;
        int ty = oy + y;
        if (ty < 0 || ty >= buffer->height) continue;
        uint32_t *dst_row = (uint32_t *)((uint8_t *)buffer->bits +
                                          (size_t)ty * buffer->stride * 4);
        if (plain && fmt == PIXFMT_XRGB8888 && ox >= 0 && ox + ow <= buffer->width) {
            const uint32_t *in = (const uint32_t *)src_row + sx;
            uint32_t *out = dst_row + ox, fx = 0;
            for (int x = 0; x < ow; x++, fx += step) {
                uint32_t v = in[(fx >> 16) < sw ? (fx >> 16) : sw - 1];
                out[x] = 0xFF000000u | ((v & 0xFFu) << 16) | (v & 0xFF00u) | ((v >> 16) & 0xFFu);
            }
            continue;
        }
        for (int x = 0; x < ow; x++) {
            unsigned src_x = sx + (unsigned)(((uint64_t)x * step) >> 16);
            if (src_x >= sx + sw) src_x = sx + sw - 1;
            int tx = ox + x;
            if (tx < 0 || tx >= buffer->width) continue;
            uint32_t px = convert_pixel(src_row + (size_t)src_x * bpp, fmt);
            if (blend && src_x + 1 < sx + sw) {
                double fx = (double)x / scale - (double)(src_x - sx);
                if (fx > 0.5) {
                    uint32_t q = convert_pixel(src_row + (size_t)(src_x + 1) * bpp, fmt);
                    unsigned r = ((px & 0xFF) + (q & 0xFF)) / 2;
                    unsigned g = (((px >> 8) & 0xFF) + ((q >> 8) & 0xFF)) / 2;
                    unsigned b = (((px >> 16) & 0xFF) + ((q >> 16) & 0xFF)) / 2;
                    px = 0xFF000000u | (b << 16) | (g << 8) | r;
                }
            }
            /* shader hacks (software, per dest pixel) */
            int sh = g_shader_hack;
            if (sh == 3) { /* LCD grid: darken cell edges */
                int cell = g_scale_hack > 1 ? g_scale_hack * 2 : 3;
                if (x % cell == cell - 1 || y % cell == cell - 1)
                    px = (px & 0xFF000000u) | (((px >> 1) & 0x7F7F7Fu));
            } else if (sh == 4) { /* CRT scanlines */
                if (y % 3 == 2) px = (px & 0xFF000000u) | (((px >> 1) & 0x7F7F7Fu));
            } else if (sh == 5) { /* color boost / gamma */
                unsigned r = px & 0xFF, g = (px >> 8) & 0xFF, b = (px >> 16) & 0xFF;
                r = r + (255 - r) * r / 512; g = g + (255 - g) * g / 512; b = b + (255 - b) * b / 512;
                if (r > 255) r = 255; if (g > 255) g = 255; if (b > 255) b = 255;
                px = 0xFF000000u | (b << 16) | (g << 8) | r;
            }
            dst_row[tx] = px;
        }
    }
}

/* Shared presentation for software frames and HW readback (already
 * top-down BGRA bytes = XRGB8888 layout, fmt=PIXFMT_XRGB8888). */
static void present_frame(const void *data, unsigned w, unsigned h,
                          size_t pitch, int fmt, bool is_hw) {
    if (w == 0 || h == 0) return;
    g_frame_w = w;
    g_frame_h = h;
    int bpp = (fmt == PIXFMT_XRGB8888) ? 4 : 2;
    if (pitch < (size_t)w * bpp) pitch = (size_t)w * bpp; /* stride guard */
    /* Source halves: stacked frame (h>w) or side-by-side frame. */
    unsigned ax=0, ay=0, aw=w, ah=h, bx=0, by=0, bw=w, bh=h;
    if (h > w) { ah = h/2; by = h/2; bh = h - ah; }
    else if (w > h) { aw = w/2; bx = w/2; bw = w - aw; }
    /* Non-black sample of both halves (top/bottom, or left/right for a
     * side-by-side frame) + raw Primary capture for OCR, downsampled to
     * fit 256x192 so upscaled HW frames still capture. Before any window
     * work, so a missing/recreated surface can never black the capture. */
    /* Sampled stats per half. nonblack = luminance>16 (NOT any-nonzero:
     * garbage like 0x00000001 counted as a full nonblack frame before
     * while the screen was black). Same numbers feed boot log, stats
     * and the Java watchdog, so they cannot contradict each other. */
    struct { long nb, n, sum_lum, sum_r, sum_g, sum_b; int mn, mx; }
        st[2] = {{0,0,0,0,0,0,255,0},{0,0,0,0,0,0,255,0}};
    const unsigned hx[2] = {ax, bx}, hy[2] = {ay, by};
    const unsigned hw2[2] = {aw, bw}, hh2[2] = {ah, bh};
    for (int half = 0; half < 2; half++)
        for (unsigned y = 0; y < hh2[half]; y += 4) {
            const uint8_t *row = (const uint8_t *)data +
                (size_t)(hy[half] + y) * pitch;
            for (unsigned x = 0; x < hw2[half]; x += 4) {
                uint32_t px = convert_pixel(
                    row + (size_t)(hx[half] + x) * bpp, fmt);
                int r = px & 0xFF, g = (px >> 8) & 0xFF, b = (px >> 16) & 0xFF;
                int lum = (r * 77 + g * 150 + b * 29) >> 8;
                st[half].n++; st[half].sum_lum += lum;
                st[half].sum_r += r; st[half].sum_g += g; st[half].sum_b += b;
                if (lum > 16) st[half].nb++;
                if (lum < st[half].mn) st[half].mn = lum;
                if (lum > st[half].mx) st[half].mx = lum;
            }
        }
    long nb_top = st[0].nb, nb_bot = st[1].nb;
    bool diag = (g_frames == 1 || g_frames == 60 || g_frames % 600 == 0);
    if (diag) {
        for (int half = 0; half < 2; half++) {
            unsigned cx = hx[half] + hw2[half] / 2, cy = hy[half] + hh2[half] / 2;
            const uint8_t *c = (const uint8_t *)data + (size_t)cy * pitch +
                               (size_t)cx * bpp;
            const uint8_t *tl = (const uint8_t *)data + (size_t)hy[half] * pitch +
                                (size_t)hx[half] * bpp;
            const uint8_t *br = (const uint8_t *)data +
                (size_t)(hy[half] + hh2[half] - 1) * pitch +
                (size_t)(hx[half] + hw2[half] - 1) * bpp;
            uint32_t rawc = 0, rawt = 0, rawb = 0;
            memcpy(&rawc, c, bpp); memcpy(&rawt, tl, bpp); memcpy(&rawb, br, bpp);
            long n = st[half].n ? st[half].n : 1;
            boot_log("diag frame %ld %s raw_center=0x%08x raw_tl=0x%08x raw_br=0x%08x meanRGB=%ld,%ld,%ld lum mean=%ld min=%d max=%d nonblack_lum=%ld/%ld",
                     g_frames, half ? "bot" : "top", rawc, rawt, rawb,
                     st[half].sum_r / n, st[half].sum_g / n, st[half].sum_b / n,
                     st[half].sum_lum / n, st[half].mn, st[half].mx,
                     st[half].nb, st[half].n);
        }
    }
    {
        unsigned cw = aw < 256 ? aw : 256, ch = ah < 192 ? ah : 192;
        pthread_mutex_lock(&g_capture_lock);
        for (unsigned y = 0; y < ch; y++) {
            const uint8_t *row = (const uint8_t *)data +
                (size_t)(ay + y * ah / ch) * pitch;
            for (unsigned x = 0; x < cw; x++) {
                uint32_t v = convert_pixel(
                    row + (size_t)(ax + x * aw / cw) * bpp, fmt);
                g_capture[y * cw + x] = 0xFF000000u | ((v & 0xFF) << 16) |
                                        (v & 0xFF00u) | ((v >> 16) & 0xFF);
            }
        }
        g_capture_w = (int)cw; g_capture_h = (int)ch;
        g_nonblack = g_nonblack_top = nb_top;
        g_nonblack_bot = nb_bot;
        g_mean_lum_top = st[0].n ? st[0].sum_lum / st[0].n : 0;
        g_mean_lum_bot = st[1].n ? st[1].sum_lum / st[1].n : 0;
        pthread_mutex_unlock(&g_capture_lock);
    }
    if (!g_first_frame_logged) {
        g_first_frame_logged = true;
        boot_log("first frame %s %ux%u pitch=%zu fmt=%d nonblack_top=%ld nonblack_bot=%ld",
                 is_hw ? "HW" : "software", w, h, pitch, fmt, nb_top, nb_bot);
    }
    if (g_frames == 1 || g_frames % 600 == 0)
        boot_log("frame %ld %s %ux%u pitch=%zu fmt=%d nonblack_top=%ld nonblack_bot=%ld hw_frames=%ld null=%ld lock_fails=%ld audio=%ld layout=%d view=%dx%d",
                 g_frames, is_hw ? "HW" : "SW", w, h, pitch, fmt,
                 nb_top, nb_bot, g_hw_frames, g_null_frames, g_lock_fails,
                 g_audio_frames, g_layout, g_view_w, g_view_h);
    pthread_mutex_lock(&g_window_lock);
    if (!g_window) {
        if (diag) boot_log("diag frame %ld present: NO WINDOW attached", g_frames);
        pthread_mutex_unlock(&g_window_lock);
        return;
    }
    int vw = g_view_w > 0 ? g_view_w : (int)w;
    int vh = g_view_h > 0 ? g_view_h : (int)h;
    /* Software blit cost grows with the buffer: compose at about 2x the DS
     * screen size (3x for the grid/scanline shaders) with the view's aspect
     * and let the hardware compositor scale it to the display. */
    {
        int ss = (g_shader_hack == 3 || g_shader_hack == 4) ? 3 : 2;
        int boxes_x = (g_layout == 0 || g_layout == 4) ? 2 : 1;
        int boxes_y = (g_layout == 1 || g_layout == 5) ? 2 : 1;
        double kx = (double)vw / (256 * ss * boxes_x);
        double ky = (double)vh / (192 * ss * boxes_y);
        double k = kx > ky ? kx : ky; /* the fitted picture's scale */
        if (k > 1.0) {
            vw = (int)(vw / k + 0.5);
            vh = (int)(vh / k + 0.5);
        }
    }
    if (vw != g_window_w || vh != g_window_h) {
        int gr = ANativeWindow_setBuffersGeometry(g_window, vw, vh,
                                                  WINDOW_FORMAT_RGBA_8888);
        boot_log("setBuffersGeometry %dx%d RGBA_8888 -> %d (frame %ld)",
                 vw, vh, gr, g_frames);
        g_window_w = vw;
        g_window_h = vh;
    }
    ANativeWindow_Buffer buffer;
    int lock_r = ANativeWindow_lock(g_window, &buffer, NULL);
    if (lock_r != 0) {
        g_lock_fails++;
        if (diag || g_lock_fails == 1)
            boot_log("ANativeWindow_lock FAILED r=%d frame=%ld fails=%ld",
                     lock_r, g_frames, g_lock_fails);
        pthread_mutex_unlock(&g_window_lock);
        return;
    }
    if (diag)
        boot_log("diag frame %ld window buffer %dx%d stride=%d format=%d (1=RGBA8888 2=RGBX8888) view=%dx%d layout=%d",
                 g_frames, buffer.width, buffer.height, buffer.stride,
                 buffer.format, vw, vh, g_layout);
    for (int y = 0; y < buffer.height; y++) {
        uint32_t *row = (uint32_t *)((uint8_t *)buffer.bits +
                                     (size_t)y * buffer.stride * 4);
        for (int x = 0; x < buffer.width; x++) row[x] = 0xFF0B0B12u;
    }
    if (g_layout == 2) {
        blit_fit(data, pitch, bpp, ax, ay, aw, ah, &buffer,
                 0, 0, buffer.width, buffer.height, fmt);
    } else if (g_layout == 3) {
        blit_fit(data, pitch, bpp, bx, by, bw, bh, &buffer,
                 0, 0, buffer.width, buffer.height, fmt);
    } else if (g_layout == 4 || g_layout == 0) {
        /* 0.6.5 dual side-by-side: each box ~49% of the width, thin
         * proportional margins, identical boxes. 4 = Primary left,
         * 0 = swapped (Secondary left). */
        int bw2 = buffer.width * 49 / 100;
        int m = (buffer.width - bw2 * 2) / 3;
        int lx = m, rx = buffer.width - m - bw2;
        if (g_layout == 4) {
            blit_fit(data, pitch, bpp, ax, ay, aw, ah, &buffer, lx, 0, bw2, buffer.height, fmt);
            blit_fit(data, pitch, bpp, bx, by, bw, bh, &buffer, rx, 0, bw2, buffer.height, fmt);
        } else {
            blit_fit(data, pitch, bpp, bx, by, bw, bh, &buffer, lx, 0, bw2, buffer.height, fmt);
            blit_fit(data, pitch, bpp, ax, ay, aw, ah, &buffer, rx, 0, bw2, buffer.height, fmt);
        }
    } else { /* 1 = Primary top, 5 = swapped stacked; boxes ~49% height */
        int bh2 = buffer.height * 49 / 100;
        int m = (buffer.height - bh2 * 2) / 3;
        int ty = m, by2 = buffer.height - m - bh2;
        if (g_layout == 5) {
            blit_fit(data, pitch, bpp, bx, by, bw, bh, &buffer, 0, ty, buffer.width, bh2, fmt);
            blit_fit(data, pitch, bpp, ax, ay, aw, ah, &buffer, 0, by2, buffer.width, bh2, fmt);
        } else {
            blit_fit(data, pitch, bpp, ax, ay, aw, ah, &buffer, 0, ty, buffer.width, bh2, fmt);
            blit_fit(data, pitch, bpp, bx, by, bw, bh, &buffer, 0, by2, buffer.width, bh2, fmt);
        }
    }
    if (diag && buffer.width > 0 && buffer.height > 0) {
        uint32_t *crow = (uint32_t *)((uint8_t *)buffer.bits +
            (size_t)(buffer.height / 2) * buffer.stride * 4);
        boot_log("diag frame %ld dst_center=0x%08x dst_tl=0x%08x (ABGR word)",
                 g_frames, crow[buffer.width / 2],
                 ((uint32_t *)buffer.bits)[0]);
    }
    int post_r = ANativeWindow_unlockAndPost(g_window);
    if (diag || post_r != 0)
        boot_log("unlockAndPost frame=%ld -> %d", g_frames, post_r);
    pthread_mutex_unlock(&g_window_lock);
}


/* HW frame: core rendered into our FBO; read it back, flip if the core
 * used bottom-left origin, swizzle RGBA->BGRA, present as XRGB8888. */
static void hw_present(unsigned w, unsigned h, size_t pitch) {
    (void)pitch; /* meaningless for HW frames */
    if (!g_hw_active || !g_hw_fbo || w == 0 || h == 0) {
        if (g_hw_frames == 1)
            boot_log("HW frame dropped: active=%d fbo=%u %ux%u",
                     g_hw_active ? 1 : 0, g_hw_fbo, w, h);
        return;
    }
    if (w > g_hw_fbo_w || h > g_hw_fbo_h) {
        boot_log("HW frame %ux%u exceeds FBO %ux%u: growing (this frame clipped)",
                 w, h, g_hw_fbo_w, g_hw_fbo_h);
        hw_ensure_fbo(w, h);
    }
    unsigned rw = w < g_hw_fbo_w ? w : g_hw_fbo_w;
    unsigned rh = h < g_hw_fbo_h ? h : g_hw_fbo_h;
    size_t need = (size_t)rw * rh * 4;
    if (need > g_hw_buf_cap) {
        uint8_t *nb = realloc(g_hw_buf, need);
        if (!nb) { boot_log("HW readback alloc failed %zu bytes", need); return; }
        g_hw_buf = nb;
        g_hw_buf_cap = need;
    }
    if (!egl_make_current()) return;
    GLint prev_fbo = 0;
    glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prev_fbo);
    glBindFramebuffer(GL_FRAMEBUFFER, g_hw_fbo);
    glPixelStorei(GL_PACK_ALIGNMENT, 1);
    glReadPixels(0, 0, (GLsizei)rw, (GLsizei)rh, GL_RGBA,
                 GL_UNSIGNED_BYTE, g_hw_buf);
    GLenum err = glGetError();
    glBindFramebuffer(GL_FRAMEBUFFER, (GLuint)prev_fbo);
    if (err != GL_NO_ERROR && (g_hw_frames == 1 || g_hw_frames % 600 == 0))
        boot_log("glReadPixels glerr=0x%x %ux%u", err, rw, rh);
    for (size_t i = 0; i < (size_t)rw * rh; i++) { /* RGBA -> BGRA */
        uint8_t t = g_hw_buf[i * 4];
        g_hw_buf[i * 4] = g_hw_buf[i * 4 + 2];
        g_hw_buf[i * 4 + 2] = t;
        g_hw_buf[i * 4 + 3] = 0xFF;
    }
    if (g_hw_cb.bottom_left_origin && rh > 1) { /* row 0 is image bottom */
        size_t rowsz = (size_t)rw * 4;
        if (rowsz > g_hw_row_cap) {
            uint8_t *nr = realloc(g_hw_row, rowsz);
            if (nr) { g_hw_row = nr; g_hw_row_cap = rowsz; }
        }
        if (g_hw_row) {
            for (unsigned y = 0; y < rh / 2; y++) {
                uint8_t *a = g_hw_buf + (size_t)y * rowsz;
                uint8_t *b = g_hw_buf + (size_t)(rh - 1 - y) * rowsz;
                memcpy(g_hw_row, a, rowsz);
                memcpy(a, b, rowsz);
                memcpy(b, g_hw_row, rowsz);
            }
        }
    }
    present_frame(g_hw_buf, rw, rh, (size_t)rw * 4, PIXFMT_XRGB8888, true);
}
static void video_cb(const void *data, unsigned w, unsigned h, size_t pitch) {
    g_frames++;
    if (data == (const void *)-1) { /* RETRO_HW_FRAME_BUFFER_VALID */
        g_hw_frames++;
        hw_present(w, h, pitch);
        return;
    }
    if (!data) { g_null_frames++; return; } /* duped frame: keep last posted */
    present_frame(data, w, h, pitch, g_pixel_format, false);
}

static void audio_cb(int16_t left, int16_t right) {
    int16_t pair[2] = {left, right};
    audio_push(pair, 2);
}
static size_t audio_batch_cb(const int16_t *data, size_t frames) {
    g_audio_frames += (long)frames;
    audio_push(data, frames * 2);
    return frames;
}
static void input_poll_cb(void) {}
static int16_t input_state_cb(unsigned port, unsigned device,
                              unsigned index, unsigned id) {
    (void)index;
    if (port != 0) return 0;
    if (device == DEVICE_JOYPAD) {
        if (id == 256) return (int16_t)g_input_mask; /* bitmask query */
        if (id < 16) return (g_input_mask >> id) & 1;
        return 0;
    }
    if (device == DEVICE_POINTER) {
        if (id == 0) return (int16_t)g_pointer_x;
        if (id == 1) return (int16_t)g_pointer_y;
        if (id == 2) return (int16_t)g_pointer_pressed;
    }
    return 0;
}

#define LOAD_SYM(name)                                                     \
    do {                                                                   \
        crash_stage("dlsym " #name);                                       \
        *(void **)(&p_##name) = dlsym(g_core_handle, #name);               \
        if (!p_##name) {                                                   \
            snprintf(g_last_error, sizeof(g_last_error),                   \
                     "missing symbol %s: %s", #name, dlerror());           \
            crash_stage(g_last_error);                                     \
            return false;                                                  \
        }                                                                  \
    } while (0)

static bool load_core_symbols(void) {
    LOAD_SYM(retro_init);
    LOAD_SYM(retro_deinit);
    LOAD_SYM(retro_set_environment);
    LOAD_SYM(retro_set_video_refresh);
    LOAD_SYM(retro_set_audio_sample);
    LOAD_SYM(retro_set_audio_sample_batch);
    LOAD_SYM(retro_set_input_poll);
    LOAD_SYM(retro_set_input_state);
    LOAD_SYM(retro_get_system_info);
    LOAD_SYM(retro_get_system_av_info);
    LOAD_SYM(retro_load_game);
    LOAD_SYM(retro_unload_game);
    LOAD_SYM(retro_run);
    LOAD_SYM(retro_get_memory_data);
    LOAD_SYM(retro_get_memory_size);
    return true;
}

/* ---- JNI ---- */

JNIEXPORT jstring JNICALL
Java_id_manandemu_app_NativeHost_nativeCoreInfo(JNIEnv *env, jclass clazz,
                                                jstring core_path) {
    (void)clazz;
    const char *path = (*env)->GetStringUTFChars(env, core_path, NULL);
    char out[1024];
    void *handle = dlopen(path, RTLD_NOW | RTLD_LOCAL);
    if (!handle) {
        snprintf(out, sizeof(out), "ERROR dlopen: %s", dlerror());
    } else {
        void (*get_info)(struct retro_system_info *) =
            (void (*)(struct retro_system_info *))dlsym(handle, "retro_get_system_info");
        if (!get_info) {
            snprintf(out, sizeof(out), "ERROR no retro_get_system_info");
        } else {
            struct retro_system_info info;
            memset(&info, 0, sizeof(info));
            get_info(&info);
            snprintf(out, sizeof(out), "%s %s | ext: %s | need_fullpath: %s",
                     info.library_name ? info.library_name : "?",
                     info.library_version ? info.library_version : "?",
                     info.valid_extensions ? info.valid_extensions : "?",
                     info.need_fullpath ? "yes" : "no");
        }
        dlclose(handle);
    }
    (*env)->ReleaseStringUTFChars(env, core_path, path);
    return (*env)->NewStringUTF(env, out);
}

JNIEXPORT void JNICALL
Java_id_manandemu_app_NativeHost_nativeSetCoreOption(JNIEnv *env, jclass clazz,
                                                     jstring key, jstring value) {
    (void)clazz;
    const char *k = (*env)->GetStringUTFChars(env, key, NULL);
    const char *v = (*env)->GetStringUTFChars(env, value, NULL);
    if (k && v) {
        int i;
        for (i = 0; i < g_n_overrides; i++)
            if (!strcmp(g_overrides[i].key, k)) break;
        if (i == g_n_overrides && g_n_overrides < 8) g_n_overrides++;
        if (i < 8) {
            snprintf(g_overrides[i].key, sizeof(g_overrides[i].key), "%s", k);
            snprintf(g_overrides[i].value, sizeof(g_overrides[i].value), "%s", v);
        }
    }
    if (k) (*env)->ReleaseStringUTFChars(env, key, k);
    if (v) (*env)->ReleaseStringUTFChars(env, value, v);
}


/* 0.6.5: melonDS DS declares need_fullpath=false, so the core reads the
 * ROM from retro_game_info.data/size, NOT from path. The host used to
 * pass path only with data=NULL/size=0, hence the core's "Loaded an
 * empty file as content". Read the whole ROM here (SD card included),
 * log size + header, and keep the buffer alive until unload/stop. */
static bool read_game_file(const char *game, char *err, size_t errn) {
    struct stat st;
    if (stat(game, &st) != 0 || st.st_size <= 0) {
        snprintf(err, errn, "ERROR file game kosong/tidak terbaca: %s (%s)",
                 game, strerror(errno));
        return false;
    }
    FILE *f = fopen(game, "rb");
    if (!f) {
        snprintf(err, errn, "ERROR tidak bisa membuka game: %s (%s)",
                 game, strerror(errno));
        return false;
    }
    void *data = malloc((size_t)st.st_size);
    if (!data) { fclose(f); snprintf(err, errn, "ERROR memori habis membaca ROM %lld byte", (long long)st.st_size); return false; }
    size_t got = 0;
    while (got < (size_t)st.st_size) {
        size_t n = fread((char *)data + got, 1, (size_t)st.st_size - got, f);
        if (n == 0) break;
        got += n;
    }
    fclose(f);
    if (got != (size_t)st.st_size) {
        snprintf(err, errn, "ERROR ROM terbaca sebagian: %zu dari %lld byte (%s)",
                 got, (long long)st.st_size, game);
        free(data);
        return false;
    }
    g_game_data = data; g_game_size = got;
    const unsigned char *b = data;
    char hex[64] = ""; size_t hn = got < 16 ? got : 16;
    for (size_t i = 0; i < hn; i++) snprintf(hex + i * 3, sizeof(hex) - i * 3, "%02x ", b[i]);
    /* NDS header: game title at 0x00 (12 chars), game code at 0x0C. */
    char title[13] = ""; memcpy(title, b, got < 12 ? got : 12);
    boot_log("game file size=%zu header=[%s] title='%s'", got, hex, title);
    crash_stage("nativeStart: game file read into memory");
    return true;
}
static void free_game_file(void) {
    free(g_game_data); g_game_data = NULL; g_game_size = 0;
}

JNIEXPORT jstring JNICALL
Java_id_manandemu_app_NativeHost_nativeStart(JNIEnv *env, jclass clazz,
                                             jstring core_path, jstring game_path,
                                             jstring system_dir, jstring save_dir,
                                             jobject surface) {
    (void)clazz;
    if (g_running) return (*env)->NewStringUTF(env, "ERROR already running");
    const char *core = (*env)->GetStringUTFChars(env, core_path, NULL);
    const char *game = (*env)->GetStringUTFChars(env, game_path, NULL);
    const char *sys = (*env)->GetStringUTFChars(env, system_dir, NULL);
    const char *save = (*env)->GetStringUTFChars(env, save_dir, NULL);
    snprintf(g_system_dir, sizeof(g_system_dir), "%s", sys);
    snprintf(g_save_dir, sizeof(g_save_dir), "%s", save);

    g_core_msg[0] = 0;
    g_shutdown = false;
    if (access(core, R_OK) != 0 || access(game, R_OK) != 0) {
        char result[1024];
        snprintf(result, sizeof(result),
                 "ERROR file tidak bisa dibaca. Core: %s (%s). Game: %s (%s)",
                 core, access(core, R_OK) == 0 ? "ok" : "TIDAK ADA",
                 game, access(game, R_OK) == 0 ? "ok" : "TIDAK ADA");
        (*env)->ReleaseStringUTFChars(env, core_path, core);
        (*env)->ReleaseStringUTFChars(env, game_path, game);
        (*env)->ReleaseStringUTFChars(env, system_dir, sys);
        (*env)->ReleaseStringUTFChars(env, save_dir, save);
        return (*env)->NewStringUTF(env, result);
    }
    crash_stage("nativeStart: files readable, taking surface");
    g_window = ANativeWindow_fromSurface(env, surface);
    g_window_w = g_window_h = 0;
    g_frames = g_hw_frames = g_null_frames = g_lock_fails = g_audio_frames = 0;
    g_nonblack = g_nonblack_top = g_nonblack_bot = -1;
    g_mean_lum_top = g_mean_lum_bot = -1;
    memset(g_env_seen, 0, sizeof(g_env_seen));
    g_core_log_lines = 0;
    g_hw_active = g_hw_reset_pending = false;
    g_first_frame_logged = false;
    g_n_var_logged = 0;
    memset(&g_hw_cb, 0, sizeof(g_hw_cb));
    g_pixel_format = PIXFMT_0RGB1555;
    pthread_mutex_lock(&g_audio_lock);
    g_audio_head = g_audio_tail = 0;
    pthread_mutex_unlock(&g_audio_lock);

    char result[1024];
    crash_stage("nativeStart: dlopen core");
    dlerror(); /* clear */
    g_core_handle = dlopen(core, RTLD_NOW | RTLD_LOCAL);
    if (!g_core_handle) {
        const char *e = dlerror();
        snprintf(result, sizeof(result), "ERROR dlopen core: %s",
                 e ? e : "(no dlerror)");
        crash_stage(result);
        goto done;
    }
    crash_stage("nativeStart: dlopen ok, loading symbols");
    if (!load_core_symbols()) {
        snprintf(result, sizeof(result), "ERROR %s", g_last_error);
        dlclose(g_core_handle);
        g_core_handle = NULL;
        goto done;
    }
    /* Software path only (see header): do NOT init EGL. g_egl_ready
     * stays false, GET_PREFERRED_HW_RENDER=NONE, render_mode=Software,
     * SET_HW_RENDER refused, threaded software renderer forced on. */
    crash_stage("nativeStart: software render path (no EGL)");
    boot_log("render path=SOFTWARE egl_init=skipped preferred_hw=NONE threaded_renderer=enabled(forced)");
    /* All callbacks before retro_init, as libretro frontends do: the
     * core may already present its error screen while loading. */
    crash_stage("nativeStart: symbols ok, retro_set_environment");
    p_retro_set_environment(environment_cb);
    crash_stage("nativeStart: retro_set_video_refresh");
    p_retro_set_video_refresh(video_cb);
    crash_stage("nativeStart: retro_set_audio_sample");
    p_retro_set_audio_sample(audio_cb);
    crash_stage("nativeStart: retro_set_audio_sample_batch");
    p_retro_set_audio_sample_batch(audio_batch_cb);
    crash_stage("nativeStart: retro_set_input_poll");
    p_retro_set_input_poll(input_poll_cb);
    crash_stage("nativeStart: retro_set_input_state");
    p_retro_set_input_state(input_state_cb);
    struct retro_system_info sysinfo;
    memset(&sysinfo, 0, sizeof(sysinfo));
    p_retro_get_system_info(&sysinfo);
    boot_log("core %s %s need_fullpath=%d system_dir=%s writable=%d save_dir=%s writable=%d",
             sysinfo.library_name ? sysinfo.library_name : "?",
             sysinfo.library_version ? sysinfo.library_version : "?",
             sysinfo.need_fullpath ? 1 : 0, g_system_dir,
             access(g_system_dir, W_OK) == 0, g_save_dir,
             access(g_save_dir, W_OK) == 0);
    crash_stage("nativeStart: retro_init");
    p_retro_init();
    crash_stage("nativeStart: retro_init ok");
    if (!read_game_file(game, result, sizeof(result))) {
        error_log("%s", result);
        crash_stage(result);
        p_retro_deinit();
        egl_cleanup();
        dlclose(g_core_handle);
        g_core_handle = NULL;
        goto done;
    }

    struct retro_game_info game_info;
    memset(&game_info, 0, sizeof(game_info));
    game_info.path = game;
    game_info.data = g_game_data;
    game_info.size = g_game_size;
    crash_stage("nativeStart: retro_load_game (sysfile=builtin/HLE)");
    boot_log("retro_load_game game=%s data=%p size=%zu sysfile=builtin boot=direct egl_ready=%d render_forced=%s pixfmt=%d",
             game, g_game_data, g_game_size, g_egl_ready ? 1 : 0,
             "Software", g_pixel_format);
    bool loaded = p_retro_load_game(&game_info);
    crash_stage(loaded ? "nativeStart: retro_load_game ok"
                       : "nativeStart: retro_load_game FAILED");
    if (!loaded) {
        boot_log("load_game FAILED msg=%s", g_core_msg);
        error_log("load_game FAILED game=%s size=%zu msg=%s", game, g_game_size, g_core_msg);
        free_game_file();
        snprintf(result, sizeof(result),
                 "ERROR core gagal memuat game. Pesan core: %s",
                 g_core_msg[0] ? g_core_msg : "(tidak ada)");
        hw_context_destroy(); /* no-op unless context_reset already ran */
        p_retro_deinit();
        egl_cleanup();
        dlclose(g_core_handle);
        g_core_handle = NULL;
        goto done;
    }
    if (g_hw_reset_pending) {
        if (egl_make_current()) {
            crash_stage("nativeStart: context_reset after load_game");
            g_hw_cb.context_reset();
            g_hw_active = true;
            g_hw_reset_pending = false;
            boot_log("context_reset called after load_game, HW render active");
        } else {
            boot_log("context_reset SKIPPED: EGL context not current");
        }
    }
    struct retro_system_av_info av;
    memset(&av, 0, sizeof(av));
    p_retro_get_system_av_info(&av);
    g_fps = av.timing.fps > 0 ? av.timing.fps : 60.0;
    g_sample_rate = av.timing.sample_rate > 0 ? av.timing.sample_rate : 44100.0;
    g_frame_w = av.geometry.base_width;
    g_frame_h = av.geometry.base_height;
    g_running = true;
    snprintf(result, sizeof(result), "OK %ux%u fps=%.2f rate=%.0f",
             g_frame_w, g_frame_h, g_fps, g_sample_rate);
    crash_stage(result);
    boot_log("load_game OK %s pixfmt=%d", result, g_pixel_format);
    LOGI("started: %s", result);
done:
    (*env)->ReleaseStringUTFChars(env, core_path, core);
    (*env)->ReleaseStringUTFChars(env, game_path, game);
    (*env)->ReleaseStringUTFChars(env, system_dir, sys);
    (*env)->ReleaseStringUTFChars(env, save_dir, save);
    return (*env)->NewStringUTF(env, result);
}

JNIEXPORT void JNICALL
Java_id_manandemu_app_NativeHost_nativeRunFrame(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    if (g_running && p_retro_run) {
        if (g_hw_active) egl_make_current(); /* context is per-thread */
        if (g_frames == 0) crash_stage("nativeRunFrame: first frame");
        p_retro_run();
        if (g_frames == 1) crash_stage("nativeRunFrame: first frame done");
    }
}

JNIEXPORT void JNICALL
Java_id_manandemu_app_NativeHost_nativeStop(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    bool was_running = g_running;
    g_running = false;
    if (g_core_handle) {
        /* Context current for unload (core may free GL there), then
         * context_destroy, then deinit, then our FBO/EGL teardown. */
        if (g_hw_active) egl_make_current();
        if (was_running && p_retro_unload_game) p_retro_unload_game();
        hw_context_destroy();
        if (p_retro_deinit) p_retro_deinit();
        dlclose(g_core_handle);
        g_core_handle = NULL;
    }
    egl_cleanup();
    free_game_file();
    pthread_mutex_lock(&g_window_lock);
    if (g_window) {
        ANativeWindow_release(g_window);
        g_window = NULL;
    }
    pthread_mutex_unlock(&g_window_lock);
}

/* 0.6.3: surface recreated (layout/rotation) — swap the window under the
 * running core instead of restarting it (the restart raced nativeStop
 * and left a black screen). NULL detaches; frames keep capturing. */
JNIEXPORT void JNICALL
Java_id_manandemu_app_NativeHost_nativeSetSurface(JNIEnv *env, jclass clazz,
                                                  jobject surface) {
    (void)clazz;
    ANativeWindow *win = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
    pthread_mutex_lock(&g_window_lock);
    if (g_window) ANativeWindow_release(g_window);
    g_window = win;
    g_window_w = g_window_h = 0;
    pthread_mutex_unlock(&g_window_lock);
    boot_log("nativeSetSurface %s frames=%ld", win ? "attached" : "detached", g_frames);
}

JNIEXPORT void JNICALL
Java_id_manandemu_app_NativeHost_nativeSetViewport(JNIEnv *env, jclass clazz,
                                                   jint w, jint h, jint layout) {
    (void)env; (void)clazz;
    g_view_w = w; g_view_h = h; g_layout = layout;
}

JNIEXPORT void JNICALL
Java_id_manandemu_app_NativeHost_nativeSetVisual(JNIEnv *env, jclass clazz,
                                                 jint scaleHack, jint shaderHack) {
    (void)env; (void)clazz;
    g_scale_hack = scaleHack < 1 ? 1 : scaleHack > 4 ? 4 : scaleHack;
    g_shader_hack = shaderHack < 0 ? 0 : shaderHack > 5 ? 5 : shaderHack;
}

/* Copy the last Primary screen into out (ARGB); returns w<<16|h or 0. */
JNIEXPORT jint JNICALL
Java_id_manandemu_app_NativeHost_nativeCaptureTop(JNIEnv *env, jclass clazz,
                                                  jintArray out) {
    (void)clazz;
    pthread_mutex_lock(&g_capture_lock);
    int w = g_capture_w, h = g_capture_h;
    if (w > 0 && h > 0 && (*env)->GetArrayLength(env, out) >= w * h)
        (*env)->SetIntArrayRegion(env, out, 0, w * h, (const jint *)g_capture);
    else
        w = h = 0;
    pthread_mutex_unlock(&g_capture_lock);
    return (w << 16) | h;
}

JNIEXPORT void JNICALL
Java_id_manandemu_app_NativeHost_nativeSetInput(JNIEnv *env, jclass clazz,
                                                jint mask) {
    (void)env; (void)clazz;
    g_input_mask = mask;
}

JNIEXPORT void JNICALL
Java_id_manandemu_app_NativeHost_nativeSetPointer(JNIEnv *env, jclass clazz,
                                                  jfloat x, jfloat y,
                                                  jboolean pressed) {
    (void)env; (void)clazz;
    if (x < 0) x = 0; if (x > 1) x = 1;
    if (y < 0) y = 0; if (y > 1) y = 1;
    g_pointer_x = (int)(x * 65534.0f) - 32767;
    g_pointer_y = (int)(y * 65534.0f) - 32767;
    g_pointer_pressed = pressed ? 1 : 0;
}

JNIEXPORT jint JNICALL
Java_id_manandemu_app_NativeHost_nativeReadAudio(JNIEnv *env, jclass clazz,
                                                 jshortArray out) {
    (void)clazz;
    jsize capacity = (*env)->GetArrayLength(env, out);
    jshort *dst = (*env)->GetShortArrayElements(env, out, NULL);
    int copied = 0;
    pthread_mutex_lock(&g_audio_lock);
    while (copied < capacity && g_audio_tail != g_audio_head) {
        dst[copied++] = g_audio_ring[g_audio_tail];
        g_audio_tail = (g_audio_tail + 1) % AUDIO_RING_SAMPLES;
    }
    pthread_mutex_unlock(&g_audio_lock);
    (*env)->ReleaseShortArrayElements(env, out, dst, 0);
    return copied;
}

JNIEXPORT jboolean JNICALL
Java_id_manandemu_app_NativeHost_nativeSaveRam(JNIEnv *env, jclass clazz,
                                               jstring path) {
    (void)clazz;
    if (!g_running || !p_retro_get_memory_data) return JNI_FALSE;
    void *data = p_retro_get_memory_data(MEMORY_SAVE_RAM);
    size_t size = p_retro_get_memory_size(MEMORY_SAVE_RAM);
    if (!data || size == 0) return JNI_FALSE;
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    FILE *f = fopen(p, "wb");
    bool ok = false;
    if (f) {
        ok = fwrite(data, 1, size, f) == size;
        fclose(f);
    }
    (*env)->ReleaseStringUTFChars(env, path, p);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_id_manandemu_app_NativeHost_nativeLoadRam(JNIEnv *env, jclass clazz,
                                               jstring path) {
    (void)clazz;
    if (!g_running || !p_retro_get_memory_data) return JNI_FALSE;
    void *data = p_retro_get_memory_data(MEMORY_SAVE_RAM);
    size_t size = p_retro_get_memory_size(MEMORY_SAVE_RAM);
    if (!data || size == 0) return JNI_FALSE;
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    FILE *f = fopen(p, "rb");
    bool ok = false;
    if (f) {
        ok = fread(data, 1, size, f) > 0;
        fclose(f);
    }
    (*env)->ReleaseStringUTFChars(env, path, p);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jstring JNICALL
Java_id_manandemu_app_NativeHost_nativeStats(JNIEnv *env, jclass clazz) {
    (void)clazz;
    char out[1024];
    snprintf(out, sizeof(out),
             "frames=%ld hw_frames=%ld null=%ld lock_fails=%ld nonblack=%ld nonblack_top=%ld nonblack_bot=%ld mean_lum_top=%ld mean_lum_bot=%ld path=software hw_active=%d egl=%d audio=%ld size=%ux%u fps=%.2f rate=%.0f pixfmt=%d shutdown=%d msg=%s",
             g_frames, g_hw_frames, g_null_frames, g_lock_fails, g_nonblack,
             g_nonblack_top, g_nonblack_bot, g_mean_lum_top, g_mean_lum_bot,
             g_hw_active ? 1 : 0,
             g_egl_ready ? 1 : 0, g_audio_frames, g_frame_w, g_frame_h, g_fps,
             g_sample_rate, g_pixel_format, g_shutdown ? 1 : 0, g_core_msg);
    return (*env)->NewStringUTF(env, out);
}
