// mousefg -- Lossless Scaling frame generation for the Unity player (libmousefg.so).
//
// The frame generation engine is Bloodframe (libbloodframe.so, C API in bb_lsfg.h), the same one
// D:\Games\Bloodborne-Android uses; it runs Lossless Scaling's own shaders, read at run time from
// the player's Lossless.dll (never part of the APK). Bloodborne's renderer calls the engine from
// its own presenter. Unity's presenter is closed, so this library gets between Unity and Vulkan:
//
//   1. install() patches the `dlsym` slot in libunity.so's GOT. Unity finds Vulkan with
//      dlopen("libvulkan.so") + dlsym, and asks vkGetInstanceProcAddr / vkGetDeviceProcAddr for
//      the rest; it gets ours instead.
//   2. Through that, a handful of Vulkan functions are wrapped (the table at the end): device
//      creation (the extensions for sharing images), swapchain creation (more images, FIFO,
//      transfer usage), vkAcquireNextImageKHR (see State::held) and vkQueuePresentKHR.
//   3. For every frame Unity presents: the swapchain image is copied into one of two shared
//      AHardwareBuffers, the engine makes the in-between frames on its own VkDevice, each is copied
//      into a swapchain image of its own, and a pacer thread presents them and then the real frame,
//      spaced evenly over the frame interval.
//
// Nothing is hooked unless the launcher turned frame generation on and a Lossless.dll is there.
// Any failure turns it off for the rest of the run; the game goes on with its own frames.
// State and reasons: logcat tag MouseFG, and the status file the launcher shows.
#define VK_USE_PLATFORM_ANDROID_KHR
#include <vulkan/vulkan.h>

#include <android/hardware_buffer.h>
#include <android/log.h>
#include <dlfcn.h>
#include <elf.h>
#include <jni.h>
#include <link.h>
#include <pthread.h>
#include <sys/mman.h>
#include <time.h>
#include <unistd.h>

#include <atomic>
#include <condition_variable>
#include <cstdarg>
#include <cstdio>
#include <cstring>
#include <deque>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "bb_lsfg.h"

namespace {

#define TAG "MouseFG"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGW(...) __android_log_print(ANDROID_LOG_WARN, TAG, __VA_ARGS__)

constexpr int MaxGen = 3;          // generated frames per real one, at most (x4)
constexpr int Slots = 6;           // frames in flight, at most
constexpr uint64_t WarmupFrames = 4; // the engine's history; nothing is generated from fewer
constexpr uint64_t WaitNs = 2'000'000'000ull;

// ---- settings (from the launcher, through FrameGen.java) -------------------------------------
struct Settings {
    int multiplier = 0;
    float flow = 0.75f;
    int performance = 1;
    int fp16 = 1;
    std::string dll, status;
} cfg;

// ---- real Vulkan --------------------------------------------------------------------------------
#define DEV_FUNCS(X) \
    X(DestroyDevice) X(GetDeviceQueue) X(CreateSwapchainKHR) X(DestroySwapchainKHR) \
    X(GetSwapchainImagesKHR) X(AcquireNextImageKHR) X(QueuePresentKHR) X(QueueSubmit) \
    X(QueueWaitIdle) X(DeviceWaitIdle) X(CreateCommandPool) X(DestroyCommandPool) \
    X(AllocateCommandBuffers) X(ResetCommandBuffer) X(BeginCommandBuffer) X(EndCommandBuffer) \
    X(CmdPipelineBarrier) X(CmdCopyImage) X(CmdBlitImage) X(CreateSemaphore) X(DestroySemaphore) \
    X(CreateFence) X(DestroyFence) X(WaitForFences) X(ResetFences) X(CreateImage) X(DestroyImage) \
    X(AllocateMemory) X(FreeMemory) X(BindImageMemory) X(GetAndroidHardwareBufferPropertiesANDROID) \
    X(GetSemaphoreFdKHR) X(ImportSemaphoreFdKHR)
#define DEV_FUNCS_OPTIONAL(X) X(GetDeviceQueue2) X(QueueSubmit2) X(QueueSubmit2KHR)

struct DeviceFns {
#define X(n) PFN_vk##n n = nullptr;
    DEV_FUNCS(X) DEV_FUNCS_OPTIONAL(X)
#undef X
} vk;

PFN_vkGetInstanceProcAddr real_gipa = nullptr;
PFN_vkGetDeviceProcAddr real_gdpa = nullptr;

// ---- engine -------------------------------------------------------------------------------------
struct Engine {
    void* lib = nullptr;
    decltype(&bb_lsfg_init) init = nullptr;
    decltype(&bb_lsfg_create_context) create_context = nullptr;
    decltype(&bb_lsfg_present) present = nullptr;
    decltype(&bb_lsfg_wait) wait = nullptr;
    decltype(&bb_lsfg_destroy_context) destroy_context = nullptr;
    decltype(&bb_lsfg_shutdown) shutdown = nullptr;
    decltype(&bb_lsfg_shader_set) shader_set = nullptr;
    decltype(&bb_lsfg_diagnostics) diagnostics = nullptr;
    BbLsfgInfo info{};
    bool started = false;
} eng;

struct Shared {
    AHardwareBuffer* ahb = nullptr;
    VkImage image = VK_NULL_HANDLE;
    VkDeviceMemory memory = VK_NULL_HANDLE;
    bool used = false; // came back from the engine's device before: its layout is GENERAL
};

// One real frame and the frames generated before it, from the copy to the last present.
struct Slot {
    VkCommandBuffer copy_cmd = VK_NULL_HANDLE, gen_cmd[MaxGen] = {};
    VkSemaphore input_ready = VK_NULL_HANDLE; // the copy is done; exported to the engine as a sync file
    VkSemaphore real_ready = VK_NULL_HANDLE;  // the copy is done; the real frame's present waits for it
    VkSemaphore batch_wait = VK_NULL_HANDLE;  // the engine is done with the inputs; the next copy waits
    VkSemaphore acquired[MaxGen] = {}, out_wait[MaxGen] = {}, gen_ready[MaxGen] = {};
    VkFence copy_fence = VK_NULL_HANDLE, gen_fence[MaxGen] = {};
    bool copy_pending = false, gen_pending[MaxGen] = {};
    bool batch_imported = false;
    // what the pacer presents
    VkQueue queue = VK_NULL_HANDLE;
    VkSwapchainKHR swapchain = VK_NULL_HANDLE;
    uint32_t real_index = 0, gen_index[MaxGen] = {};
    int gen_count = 0;
    bool real_waits = false; // real_ready was signalled by a submission
    double interval_ms = 0;
    bool busy = false;
};

struct State {
    VkInstance instance = VK_NULL_HANDLE;
    VkPhysicalDevice phys = VK_NULL_HANDLE;
    VkDevice device = VK_NULL_HANDLE;
    bool device_ok = false; // the device has what sharing needs
    std::atomic<bool> failed{false};

    // queue -> family, as Unity asked for them
    struct QueueFamily { VkQueue queue; uint32_t family; };
    std::vector<QueueFamily> queues;
    std::mutex queue_mutex; // every vkQueue* call on the device: Unity's thread and the pacer

    // the swapchain frames are generated for
    VkSwapchainKHR swapchain = VK_NULL_HANDLE;
    VkFormat format = VK_FORMAT_UNDEFINED;
    VkExtent2D extent{};
    std::vector<VkImage> images;
    bool raw_copy = false;     // RGBA8 swapchain: bytes are copied as they are
    int32_t shared_format = 0; // 37 RGBA8 or 97 RGBA16F

    // per-device objects
    VkCommandPool pool = VK_NULL_HANDLE;
    uint32_t pool_family = ~0u;
    Slot slots[Slots];
    bool slots_made = false;

    // the engine's context
    int ctx = -1;
    Shared input[2], output[MaxGen];
    uint64_t frame = 0; // presents into the context: the parity picks the input buffer
    uint64_t cycle = 0;
    int batch_pending = -1; // slot whose batch_wait the next copy waits for
    bool sync_host = false; // no sync files: wait on the CPU

    // pacing
    double last_call_ms = 0, interval_ms = 33.3;
    int skip_generation = 0;
    std::mutex pacer_mutex;
    std::condition_variable pacer_cv;
    std::deque<Slot*> pacer_queue;
    std::thread pacer;
    bool pacer_quit = false;
    std::atomic<int> deferred{VK_SUCCESS}; // a present result Unity has not seen yet
    // Swapchain images acquired and not presented yet, Unity's and ours (under pacer_mutex).
    // Android fails an acquire beyond what the swapchain allows at once instead of waiting, and
    // Unity does not survive that: every acquire waits here for the pacer first.
    int held = 0, allowed = 1;
    // Time between two frames handed to the screen, for the log (under pacer_mutex).
    double shown_last_ms = 0, gap_sum = 0, gap_min = 0, gap_max = 0;
    uint32_t gap_count = 0;

    // statistics
    double stats_start_ms = 0;
    uint32_t stats_real = 0, stats_gen = 0;
    std::string shader_set = "?";
} g;

double now_ms() {
    timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return ts.tv_sec * 1000.0 + ts.tv_nsec / 1e6;
}

void sleep_until_ms(double t) {
    timespec ts;
    ts.tv_sec = static_cast<time_t>(t / 1000.0);
    ts.tv_nsec = static_cast<long>((t - ts.tv_sec * 1000.0) * 1e6);
    clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, nullptr);
}

// One line for the launcher ("Last run: ..."), whole file each time.
void status(const char* fmt, ...) {
    char line[700];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(line, sizeof line, fmt, ap);
    va_end(ap);
    LOGI("%s", line);
    if (cfg.status.empty()) return;
    const std::string part = cfg.status + ".part";
    if (FILE* f = fopen(part.c_str(), "w")) {
        fprintf(f, "%s\n", line);
        fclose(f);
        rename(part.c_str(), cfg.status.c_str());
    }
}

bool active() { return g.device_ok && !g.failed.load(std::memory_order_relaxed); }

// ---- frame pacing (frame generation off) ---------------------------------------------------------
// Unity on Android caps its frame rate with a timer on the CPU that makes up for a late frame with
// early ones, and hands frames to the screen whenever the GPU is done: at a 40 fps cap the frames
// were shown 16-50 ms apart. Unity's own pacer (Swappy, "Optimized Frame Pacing") is a library its
// Gradle build compiles in, which this port does not have. So this does what Swappy does on
// Vulkan: every frame gets a time to be shown (VK_GOOGLE_display_timing) on an even grid of the
// game's frame interval, and Unity's render thread is held in vkQueuePresentKHR until the slot
// before it, so the game itself runs at that rhythm (its CPU cap is lifted, FrameRate.cs).
//
// The lead: how much later than its slot a frame is asked to be shown, i.e. how much more than one
// interval the GPU and the screen get. It goes up at once when the screen reports a frame shown
// later than asked, beyond the screen's own delay (to what that frame needed, at most one
// interval), and down 1 ms per 5 s without one. So a busy GPU gets a deeper queue (one more
// swapchain image is asked for) instead of frames shown whenever they are done. A frame handed over too late even for that starts a new grid.
// (Tried and dropped: timing each frame from when the one before was really shown. With the game
// held until that report there is too little overlap; the title screen fell from 40 to 35 fps.)
// The interval comes from the game's frame-rate setting (mousefg_set_frame_interval).
struct Pace {
    bool installed = false;               // the hook is in, for pacing only
    bool timing = false;                  // the device has VK_GOOGLE_display_timing
    std::atomic<int64_t> interval_ns{0};  // 0: not paced
    VkSwapchainKHR swapchain = VK_NULL_HANDLE;
    PFN_vkGetPastPresentationTimingGOOGLE past = nullptr;
    int64_t last_slot = 0;
    uint32_t next_id = 1;
    int64_t lead = 0;
    bool lead_wanted = false;
    int64_t lead_fixed = -1;              // >= 0: set by hand (tools/urp.sh lead=), no learning
    // The screen shows a frame a little after the time asked for even when it was ready in time
    // (about one refresh here): the smallest delay of the last few seconds is that, not lateness.
    int64_t screen_delay = -1, delay_min = -1;
    int64_t used_lead[64] = {};           // per present id
    // for the log every 5 s
    uint64_t last_actual = 0;
    int64_t stats_start = 0;
    uint32_t shown = 0, off = 0, late = 0, rebased = 0;
    double gap_min = 0, gap_max = 0;
} pace;

constexpr int64_t LeadStepDown = 1'000'000;

int64_t now_ns() {
    timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return int64_t(ts.tv_sec) * 1'000'000'000 + ts.tv_nsec;
}

void sleep_until_ns(int64_t t) {
    timespec ts{time_t(t / 1'000'000'000), long(t % 1'000'000'000)};
    clock_nanosleep(CLOCK_MONOTONIC, TIMER_ABSTIME, &ts, nullptr);
}

void pace_stats(VkDevice device, int64_t interval) {
    VkPastPresentationTimingGOOGLE done[16];
    uint32_t n = 16;
    if (pace.past && pace.past(device, pace.swapchain, &n, done) >= 0) {
        for (uint32_t i = 0; i < n; ++i) {
            const uint64_t at = done[i].actualPresentTime;
            if (!at) continue;
            const int64_t delay = int64_t(at) - int64_t(done[i].desiredPresentTime);
            if (delay >= 0 && (pace.delay_min < 0 || delay < pace.delay_min)) pace.delay_min = delay;
            if (pace.screen_delay >= 0 && delay > pace.screen_delay + 3'000'000) {
                // Later than the screen's own delay explains: the frame was not ready in time.
                const int64_t slot = int64_t(done[i].desiredPresentTime) - pace.used_lead[done[i].presentID % 64];
                const int64_t need = std::min(int64_t(at) - slot - pace.screen_delay + 1'000'000, interval);
                if (need > pace.lead) pace.lead = need;
                pace.lead_wanted = true;
                ++pace.late;
            }
            if (pace.last_actual && at > pace.last_actual) {
                const double gap = double(at - pace.last_actual) / 1e6, want = double(interval) / 1e6;
                if (pace.shown == 0 || gap < pace.gap_min) pace.gap_min = gap;
                if (gap > pace.gap_max) pace.gap_max = gap;
                if (gap < want - 2.0 || gap > want + 2.0) ++pace.off;
                ++pace.shown;
            }
            pace.last_actual = at;
        }
    }
    const int64_t now = now_ns();
    if (!pace.stats_start) pace.stats_start = now;
    if (now - pace.stats_start < 5'000'000'000) return;
    if (pace.shown)
        LOGI("paced at %.1f ms: %u frames shown, %.1f fps, gaps %.1f-%.1f ms, %u off the interval, %u later than asked, "
             "%u new grids, lead %.1f ms, screen delay %.1f ms",
             double(interval) / 1e6, pace.shown, pace.shown * 1e9 / double(now - pace.stats_start), pace.gap_min,
             pace.gap_max, pace.off, pace.late, pace.rebased, double(pace.lead) / 1e6, double(pace.screen_delay) / 1e6);
    if (pace.delay_min >= 0) pace.screen_delay = pace.delay_min;
    pace.delay_min = -1;
    if (!pace.lead_wanted) pace.lead = std::max<int64_t>(0, pace.lead - LeadStepDown);
    pace.lead_wanted = false;
    pace.stats_start = now;
    pace.shown = pace.off = pace.late = pace.rebased = 0;
    pace.gap_min = pace.gap_max = 0;
}

VkResult pace_present(VkQueue queue, const VkPresentInfoKHR* info) {
    const int64_t interval = pace.interval_ns.load(std::memory_order_relaxed);
    if (!pace.timing || interval <= 0 || info->swapchainCount != 1 || info->pSwapchains[0] != pace.swapchain) {
        pace.last_slot = 0;
        pace.last_actual = 0;   // the statistics start again with the next paced frame
        std::scoped_lock lock{g.queue_mutex};
        return vk.QueuePresentKHR(queue, info);
    }
    int64_t now = now_ns();
    // The previous frame's slot comes first: hold the game until then.
    if (pace.last_slot > now + 2 * interval) pace.last_slot = 0;   // the interval got shorter
    if (pace.last_slot > now) {
        sleep_until_ns(pace.last_slot);
        now = now_ns();
    }
    if (pace.lead_fixed >= 0) pace.lead = pace.lead_fixed;
    if (pace.lead > interval) pace.lead = interval;
    // The next slot of the grid, unless the frame comes too late even for its lead: a new grid.
    int64_t slot = pace.last_slot ? pace.last_slot + interval : 0;
    if (!slot || slot + pace.lead < now + 2'000'000) {
        if (slot) ++pace.rebased;
        slot = now + interval;
    }
    const uint32_t id = pace.next_id++;
    pace.used_lead[id % 64] = pace.lead;
    VkPresentTimeGOOGLE when{id, uint64_t(slot + pace.lead)};
    VkPresentTimesInfoGOOGLE times{VK_STRUCTURE_TYPE_PRESENT_TIMES_INFO_GOOGLE, info->pNext, 1, &when};
    VkPresentInfoKHR timed = *info;
    timed.pNext = &times;
    VkResult r;
    {
        std::scoped_lock lock{g.queue_mutex};
        r = vk.QueuePresentKHR(queue, &timed);
    }
    pace.last_slot = slot;
    pace_stats(g.device, interval);
    return r;
}

// ---- pacer --------------------------------------------------------------------------------------
void present_one(Slot& s, uint32_t index, VkSemaphore wait) {
    VkPresentInfoKHR info{VK_STRUCTURE_TYPE_PRESENT_INFO_KHR};
    info.waitSemaphoreCount = wait ? 1 : 0;
    info.pWaitSemaphores = &wait;
    info.swapchainCount = 1;
    info.pSwapchains = &s.swapchain;
    info.pImageIndices = &index;
    VkResult r;
    {
        std::scoped_lock lock{g.queue_mutex};
        r = vk.QueuePresentKHR(s.queue, &info);
    }
    if (r != VK_SUCCESS) {
        // Unity hears of it at its next present. An error outweighs "suboptimal".
        int seen = g.deferred.load();
        if (seen == VK_SUCCESS || (seen > 0 && r < 0)) g.deferred.store(r);
    }
    {
        std::scoped_lock lock{g.pacer_mutex};
        if (g.held > 0) --g.held;
        const double now = now_ms();
        const double gap = now - g.shown_last_ms;
        if (g.shown_last_ms > 0 && gap < 200.0) {
            g.gap_sum += gap;
            if (g.gap_count == 0 || gap < g.gap_min) g.gap_min = gap;
            if (g.gap_count == 0 || gap > g.gap_max) g.gap_max = gap;
            ++g.gap_count;
        }
        g.shown_last_ms = now;
    }
    g.pacer_cv.notify_all();
}

// An image of the frame generation swapchain, once the pacer has given enough of them back.
VkResult acquire_gated(uint64_t timeout, VkSemaphore semaphore, VkFence fence, uint32_t* index) {
    {
        std::unique_lock lock{g.pacer_mutex};
        g.pacer_cv.wait_for(lock, std::chrono::seconds(2), [] { return g.held < g.allowed; });
    }
    const VkResult r = vk.AcquireNextImageKHR(g.device, g.swapchain, timeout, semaphore, fence, index);
    if (r == VK_SUCCESS || r == VK_SUBOPTIMAL_KHR) {
        std::scoped_lock lock{g.pacer_mutex};
        ++g.held;
    }
    return r;
}

VKAPI_ATTR VkResult VKAPI_CALL hk_AcquireNextImageKHR(VkDevice device, VkSwapchainKHR swapchain, uint64_t timeout,
                                                       VkSemaphore semaphore, VkFence fence, uint32_t* index) {
    if (!active() || swapchain != g.swapchain || swapchain == VK_NULL_HANDLE)
        return vk.AcquireNextImageKHR(device, swapchain, timeout, semaphore, fence, index);
    return acquire_gated(timeout, semaphore, fence, index);
}

void pacer_main() {
    double last_present = 0;
    for (;;) {
        Slot* s;
        size_t waiting;
        {
            std::unique_lock lock{g.pacer_mutex};
            g.pacer_cv.wait(lock, [] { return g.pacer_quit || !g.pacer_queue.empty(); });
            if (g.pacer_queue.empty()) return;
            s = g.pacer_queue.front();
            waiting = g.pacer_queue.size();
        }
        // Every frame of the cycle gets the same share of the frame interval. Behind (more cycles
        // wait): half of it, to catch up without a jump.
        double step = s->interval_ms / (s->gen_count + 1);
        if (step < 2.0) step = 2.0;
        if (step > 50.0) step = 50.0;
        if (waiting > 2) step *= 0.5;
        for (int k = 0; k < s->gen_count; ++k) {
            // The generated frame is shown when the GPU has it, not when it was asked for: the
            // spacing then follows the frames, whatever the GPU's backlog is.
            vk.WaitForFences(g.device, 1, &s->gen_fence[k], VK_TRUE, WaitNs);
            const double target = last_present + (k == 0 ? step * 0.7 : step);
            if (target > now_ms()) sleep_until_ms(target);
            present_one(*s, s->gen_index[k], s->gen_ready[k]);
            last_present = now_ms();
        }
        if (s->gen_count > 0) {
            const double target = last_present + step;
            if (target > now_ms()) sleep_until_ms(target);
        }
        present_one(*s, s->real_index, s->real_waits ? s->real_ready : VK_NULL_HANDLE);
        last_present = now_ms();
        {
            std::scoped_lock lock{g.pacer_mutex};
            g.pacer_queue.pop_front();
            s->busy = false;
        }
        g.pacer_cv.notify_all();
    }
}

// Everything handed to the pacer is on screen (or failed) when this returns.
void flush_pacer() {
    std::unique_lock lock{g.pacer_mutex};
    g.pacer_cv.wait_for(lock, std::chrono::seconds(4), [] { return g.pacer_queue.empty(); });
}

// ---- shared images ------------------------------------------------------------------------------
void destroy_shared(Shared& s) {
    if (s.image) vk.DestroyImage(g.device, s.image, nullptr);
    if (s.memory) vk.FreeMemory(g.device, s.memory, nullptr);
    if (s.ahb) AHardwareBuffer_release(s.ahb);
    s = {};
}

bool create_shared(Shared& s, uint64_t usage, bool output, std::string& why) {
    const bool rgba8 = g.shared_format == VK_FORMAT_R8G8B8A8_UNORM;
    AHardwareBuffer_Desc desc{};
    desc.width = g.extent.width;
    desc.height = g.extent.height;
    desc.layers = 1;
    desc.format = rgba8 ? AHARDWAREBUFFER_FORMAT_R8G8B8A8_UNORM : AHARDWAREBUFFER_FORMAT_R16G16B16A16_FLOAT;
    desc.usage = usage;
    if (AHardwareBuffer_allocate(&desc, &s.ahb) != 0 || !s.ahb) {
        why = "a shared buffer could not be allocated";
        return false;
    }
    VkAndroidHardwareBufferFormatPropertiesANDROID format_props{
        VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_FORMAT_PROPERTIES_ANDROID};
    VkAndroidHardwareBufferPropertiesANDROID props{VK_STRUCTURE_TYPE_ANDROID_HARDWARE_BUFFER_PROPERTIES_ANDROID,
                                                   &format_props};
    if (vk.GetAndroidHardwareBufferPropertiesANDROID(g.device, s.ahb, &props) != VK_SUCCESS) {
        why = "the driver does not describe the shared buffer";
        return false;
    }
    if (format_props.format != static_cast<VkFormat>(g.shared_format)) {
        why = "the driver maps the shared buffer to another format";
        return false;
    }
    VkExternalMemoryImageCreateInfo external{VK_STRUCTURE_TYPE_EXTERNAL_MEMORY_IMAGE_CREATE_INFO};
    external.handleTypes = VK_EXTERNAL_MEMORY_HANDLE_TYPE_ANDROID_HARDWARE_BUFFER_BIT_ANDROID;
    VkImageCreateInfo ici{VK_STRUCTURE_TYPE_IMAGE_CREATE_INFO, &external};
    ici.imageType = VK_IMAGE_TYPE_2D;
    ici.format = format_props.format;
    ici.extent = {g.extent.width, g.extent.height, 1};
    ici.mipLevels = 1;
    ici.arrayLayers = 1;
    ici.samples = VK_SAMPLE_COUNT_1_BIT;
    ici.tiling = VK_IMAGE_TILING_OPTIMAL;
    ici.usage = output ? VK_IMAGE_USAGE_TRANSFER_SRC_BIT : VK_IMAGE_USAGE_TRANSFER_DST_BIT;
    ici.sharingMode = VK_SHARING_MODE_EXCLUSIVE;
    ici.initialLayout = VK_IMAGE_LAYOUT_UNDEFINED;
    if (vk.CreateImage(g.device, &ici, nullptr, &s.image) != VK_SUCCESS) {
        why = "the shared image could not be created";
        return false;
    }
    PFN_vkGetPhysicalDeviceMemoryProperties get_memory = reinterpret_cast<PFN_vkGetPhysicalDeviceMemoryProperties>(
        real_gipa(g.instance, "vkGetPhysicalDeviceMemoryProperties"));
    VkPhysicalDeviceMemoryProperties memory{};
    get_memory(g.phys, &memory);
    uint32_t type = ~0u;
    for (uint32_t i = 0; i < memory.memoryTypeCount; ++i) {
        if (!(props.memoryTypeBits & (1u << i))) continue;
        if (type == ~0u) type = i;
        if (memory.memoryTypes[i].propertyFlags & VK_MEMORY_PROPERTY_DEVICE_LOCAL_BIT) {
            type = i;
            break;
        }
    }
    if (type == ~0u) {
        why = "no memory type for the shared buffer";
        return false;
    }
    VkMemoryDedicatedAllocateInfo dedicated{VK_STRUCTURE_TYPE_MEMORY_DEDICATED_ALLOCATE_INFO};
    dedicated.image = s.image;
    VkImportAndroidHardwareBufferInfoANDROID import{VK_STRUCTURE_TYPE_IMPORT_ANDROID_HARDWARE_BUFFER_INFO_ANDROID,
                                                    &dedicated};
    import.buffer = s.ahb;
    VkMemoryAllocateInfo mai{VK_STRUCTURE_TYPE_MEMORY_ALLOCATE_INFO, &import};
    mai.allocationSize = props.allocationSize;
    mai.memoryTypeIndex = type;
    if (vk.AllocateMemory(g.device, &mai, nullptr, &s.memory) != VK_SUCCESS) {
        why = "the shared buffer could not be imported";
        return false;
    }
    if (vk.BindImageMemory(g.device, s.image, s.memory, 0) != VK_SUCCESS) {
        why = "the shared buffer could not be bound";
        return false;
    }
    return true;
}

// The engine's context and the buffers it works on. The caller has flushed the pacer.
void destroy_context() {
    if (g.ctx >= 0) {
        if (g.frame > 0) eng.wait(g.ctx, WaitNs);
        {
            std::scoped_lock lock{g.queue_mutex};
            vk.DeviceWaitIdle(g.device);
        }
        eng.destroy_context(g.ctx);
        g.ctx = -1;
    }
    for (Shared& s : g.input) destroy_shared(s);
    for (Shared& s : g.output) destroy_shared(s);
    g.frame = 0;
    g.batch_pending = -1;
}

// Off for the rest of the run. Frames already with the pacer are still shown.
void disable(const char* fmt, ...) {
    char why[600];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(why, sizeof why, fmt, ap);
    va_end(ap);
    if (g.failed.exchange(true)) return;
    status("off: %s", why);
    if (g.device && eng.started) {
        flush_pacer();
        destroy_context();
        eng.shutdown();
        eng.started = false;
    }
}

bool load_engine() {
    if (eng.lib) return true;
    eng.lib = dlopen("libbloodframe.so", RTLD_NOW | RTLD_LOCAL);
    if (!eng.lib) {
        disable("libbloodframe.so did not load: %s", dlerror());
        return false;
    }
#define LOAD(n) (eng.n = reinterpret_cast<decltype(eng.n)>(dlsym(eng.lib, "bb_lsfg_" #n)))
    if (!LOAD(init) || !LOAD(create_context) || !LOAD(present) || !LOAD(wait) || !LOAD(destroy_context) ||
        !LOAD(shutdown) || !LOAD(shader_set) || !LOAD(diagnostics)) {
        disable("libbloodframe.so lacks the bb_lsfg API");
        return false;
    }
#undef LOAD
    return true;
}

void note_shader_set() {
    char reason[256] = {};
    const int set = eng.shader_set(reason, sizeof reason);
    g.shader_set = set == BB_LSFG_SET_FP16_SPIRV ? "FP16" : set == BB_LSFG_SET_FP32_SPIRV ? "FP32" : "FP32 (translated)";
    LOGI("shaders %s (%s)", g.shader_set.c_str(), reason);
}

bool start_engine() {
    if (eng.started) return true;
    if (!load_engine()) return false;
    PFN_vkGetPhysicalDeviceProperties2 props2 = reinterpret_cast<PFN_vkGetPhysicalDeviceProperties2>(
        real_gipa(g.instance, "vkGetPhysicalDeviceProperties2"));
    if (!props2) {
        disable("the game's Vulkan instance is older than 1.1");
        return false;
    }
    VkPhysicalDeviceIDProperties ids{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_ID_PROPERTIES};
    VkPhysicalDeviceProperties2 p2{VK_STRUCTURE_TYPE_PHYSICAL_DEVICE_PROPERTIES_2, &ids};
    props2(g.phys, &p2);
    BbLsfgConfig config{};
    config.vk_get_instance_proc_addr = reinterpret_cast<void*>(real_gipa);
    config.dll_path = cfg.dll.c_str();
    memcpy(config.device_uuid, ids.deviceUUID, 16);
    memcpy(config.driver_uuid, ids.driverUUID, 16);
    config.flow_scale = cfg.flow < 0.25f ? 0.25f : cfg.flow > 1.0f ? 1.0f : cfg.flow;
    config.performance = cfg.performance;
    config.fp16 = cfg.fp16;
    config.generation_count = cfg.multiplier - 1;
    config.shared_format = g.shared_format;
    config.hdr = 0;
    const double start = now_ms();
    char error[512] = {};
    if (eng.init(&config, &eng.info, error, sizeof error) != 0) {
        disable("%s", error[0] ? error : "the frame generation engine did not start");
        return false;
    }
    eng.started = true;
    g.sync_host = !eng.info.sync_fd_ok;
    char diagnostics[768] = {};
    eng.diagnostics(diagnostics, sizeof diagnostics);
    LOGI("engine x%d, flow %.2f, %s model, %s images, %s sync, started in %.0f ms; %s", cfg.multiplier,
         config.flow_scale, cfg.performance ? "performance" : "quality",
         g.shared_format == VK_FORMAT_R8G8B8A8_UNORM ? "RGBA8" : "RGBA16F", g.sync_host ? "CPU" : "sync-file",
         now_ms() - start, diagnostics);
    note_shader_set();
    return true;
}

bool make_slots(uint32_t family) {
    if (g.slots_made) return true;
    VkCommandPoolCreateInfo pci{VK_STRUCTURE_TYPE_COMMAND_POOL_CREATE_INFO};
    pci.flags = VK_COMMAND_POOL_CREATE_RESET_COMMAND_BUFFER_BIT;
    pci.queueFamilyIndex = family;
    if (vk.CreateCommandPool(g.device, &pci, nullptr, &g.pool) != VK_SUCCESS) return false;
    g.pool_family = family;
    VkExportSemaphoreCreateInfo exported{VK_STRUCTURE_TYPE_EXPORT_SEMAPHORE_CREATE_INFO};
    exported.handleTypes = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
    const VkSemaphoreCreateInfo plain{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO};
    const VkSemaphoreCreateInfo exportable{VK_STRUCTURE_TYPE_SEMAPHORE_CREATE_INFO, &exported};
    VkFenceCreateInfo fci{VK_STRUCTURE_TYPE_FENCE_CREATE_INFO};
    bool ok = true;
    for (Slot& s : g.slots) {
        VkCommandBuffer cmds[1 + MaxGen];
        VkCommandBufferAllocateInfo cai{VK_STRUCTURE_TYPE_COMMAND_BUFFER_ALLOCATE_INFO};
        cai.commandPool = g.pool;
        cai.level = VK_COMMAND_BUFFER_LEVEL_PRIMARY;
        cai.commandBufferCount = 1 + MaxGen;
        if (vk.AllocateCommandBuffers(g.device, &cai, cmds) != VK_SUCCESS) return false;
        s.copy_cmd = cmds[0];
        ok = ok && vk.CreateSemaphore(g.device, &exportable, nullptr, &s.input_ready) == VK_SUCCESS;
        ok = ok && vk.CreateSemaphore(g.device, &plain, nullptr, &s.real_ready) == VK_SUCCESS;
        ok = ok && vk.CreateSemaphore(g.device, &plain, nullptr, &s.batch_wait) == VK_SUCCESS;
        ok = ok && vk.CreateFence(g.device, &fci, nullptr, &s.copy_fence) == VK_SUCCESS;
        for (int i = 0; i < MaxGen; ++i) {
            s.gen_cmd[i] = cmds[1 + i];
            ok = ok && vk.CreateSemaphore(g.device, &plain, nullptr, &s.acquired[i]) == VK_SUCCESS;
            ok = ok && vk.CreateSemaphore(g.device, &plain, nullptr, &s.out_wait[i]) == VK_SUCCESS;
            ok = ok && vk.CreateSemaphore(g.device, &plain, nullptr, &s.gen_ready[i]) == VK_SUCCESS;
            ok = ok && vk.CreateFence(g.device, &fci, nullptr, &s.gen_fence[i]) == VK_SUCCESS;
        }
    }
    g.slots_made = ok;
    return ok;
}

bool ensure_context() {
    if (g.ctx >= 0) return true;
    if (!start_engine()) return false;
    const double start = now_ms();
    std::string why;
    bool ok = true;
    for (Shared& s : g.input) ok = ok && create_shared(s, eng.info.input_ahb_usage, false, why);
    AHardwareBuffer* outs[MaxGen] = {};
    const int count = cfg.multiplier - 1;
    for (int i = 0; i < count; ++i) {
        ok = ok && create_shared(g.output[i], eng.info.output_ahb_usage, true, why);
        outs[i] = g.output[i].ahb;
    }
    if (ok) {
        char error[512] = {};
        g.ctx = eng.create_context(g.input[0].ahb, g.input[1].ahb, outs, count, g.extent.width, g.extent.height,
                                   g.shared_format, error, sizeof error);
        if (g.ctx < 0) {
            ok = false;
            why = error[0] ? error : "the frame generation context could not be created";
        }
    }
    if (!ok) {
        disable("%s", why.c_str());
        return false;
    }
    g.frame = 0;
    g.batch_pending = -1;
    note_shader_set();
    status("on: %dx, %s model, flow %.2f, %s shaders, %ux%u", cfg.multiplier, cfg.performance ? "performance" : "quality",
           cfg.flow, g.shader_set.c_str(), g.extent.width, g.extent.height);
    LOGI("context %ux%u created in %.0f ms", g.extent.width, g.extent.height, now_ms() - start);
    return true;
}

// ---- recording ----------------------------------------------------------------------------------
const VkImageSubresourceRange Color{VK_IMAGE_ASPECT_COLOR_BIT, 0, 1, 0, 1};

VkImageMemoryBarrier barrier(VkImage image, VkAccessFlags src, VkAccessFlags dst, VkImageLayout from, VkImageLayout to,
                             uint32_t from_family = VK_QUEUE_FAMILY_IGNORED,
                             uint32_t to_family = VK_QUEUE_FAMILY_IGNORED) {
    VkImageMemoryBarrier b{VK_STRUCTURE_TYPE_IMAGE_MEMORY_BARRIER};
    b.srcAccessMask = src;
    b.dstAccessMask = dst;
    b.oldLayout = from;
    b.newLayout = to;
    b.srcQueueFamilyIndex = from_family;
    b.dstQueueFamilyIndex = to_family;
    b.image = image;
    b.subresourceRange = Color;
    return b;
}

void copy_image(VkCommandBuffer cmd, VkImage from, VkImage to) {
    const VkImageSubresourceLayers layers{VK_IMAGE_ASPECT_COLOR_BIT, 0, 0, 1};
    if (g.raw_copy) {
        VkImageCopy region{};
        region.srcSubresource = layers;
        region.dstSubresource = layers;
        region.extent = {g.extent.width, g.extent.height, 1};
        vk.CmdCopyImage(cmd, from, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, to, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1,
                        &region);
    } else {
        VkImageBlit region{};
        region.srcSubresource = layers;
        region.dstSubresource = layers;
        region.srcOffsets[1] = {int32_t(g.extent.width), int32_t(g.extent.height), 1};
        region.dstOffsets[1] = region.srcOffsets[1];
        vk.CmdBlitImage(cmd, from, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, to, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL, 1,
                        &region, VK_FILTER_NEAREST);
    }
}

bool begin(VkCommandBuffer cmd) {
    vk.ResetCommandBuffer(cmd, 0);
    VkCommandBufferBeginInfo info{VK_STRUCTURE_TYPE_COMMAND_BUFFER_BEGIN_INFO};
    info.flags = VK_COMMAND_BUFFER_USAGE_ONE_TIME_SUBMIT_BIT;
    return vk.BeginCommandBuffer(cmd, &info) == VK_SUCCESS;
}

// The frame Unity presents -> the engine's input buffer. The swapchain image stays presentable.
bool record_input(VkCommandBuffer cmd, VkImage frame, Shared& input) {
    if (!begin(cmd)) return false;
    VkImageMemoryBarrier pre[2] = {
        barrier(input.image, 0, VK_ACCESS_TRANSFER_WRITE_BIT,
                input.used ? VK_IMAGE_LAYOUT_GENERAL : VK_IMAGE_LAYOUT_UNDEFINED, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK_QUEUE_FAMILY_EXTERNAL, g.pool_family),
        barrier(frame, VK_ACCESS_COLOR_ATTACHMENT_WRITE_BIT, VK_ACCESS_TRANSFER_READ_BIT,
                VK_IMAGE_LAYOUT_PRESENT_SRC_KHR, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL),
    };
    vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0,
                          nullptr, 2, pre);
    copy_image(cmd, frame, input.image);
    VkImageMemoryBarrier post[2] = {
        barrier(input.image, VK_ACCESS_TRANSFER_WRITE_BIT, 0, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK_IMAGE_LAYOUT_GENERAL, g.pool_family, VK_QUEUE_FAMILY_EXTERNAL),
        barrier(frame, VK_ACCESS_TRANSFER_READ_BIT, 0, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                VK_IMAGE_LAYOUT_PRESENT_SRC_KHR),
    };
    vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, nullptr, 0,
                          nullptr, 2, post);
    input.used = true;
    return vk.EndCommandBuffer(cmd) == VK_SUCCESS;
}

// A generated frame (the engine's output buffer) -> a swapchain image of its own.
bool record_output(VkCommandBuffer cmd, Shared& output, VkImage target) {
    if (!begin(cmd)) return false;
    VkImageMemoryBarrier pre[2] = {
        barrier(output.image, 0, VK_ACCESS_TRANSFER_READ_BIT, VK_IMAGE_LAYOUT_GENERAL,
                VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL, VK_QUEUE_FAMILY_EXTERNAL, g.pool_family),
        barrier(target, 0, VK_ACCESS_TRANSFER_WRITE_BIT, VK_IMAGE_LAYOUT_UNDEFINED,
                VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL),
    };
    vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT, 0, 0, nullptr, 0,
                          nullptr, 2, pre);
    copy_image(cmd, output.image, target);
    VkImageMemoryBarrier post[2] = {
        barrier(output.image, VK_ACCESS_TRANSFER_READ_BIT, 0, VK_IMAGE_LAYOUT_TRANSFER_SRC_OPTIMAL,
                VK_IMAGE_LAYOUT_GENERAL, g.pool_family, VK_QUEUE_FAMILY_EXTERNAL),
        barrier(target, VK_ACCESS_TRANSFER_WRITE_BIT, 0, VK_IMAGE_LAYOUT_TRANSFER_DST_OPTIMAL,
                VK_IMAGE_LAYOUT_PRESENT_SRC_KHR),
    };
    vk.CmdPipelineBarrier(cmd, VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_ALL_COMMANDS_BIT, 0, 0, nullptr, 0,
                          nullptr, 2, post);
    output.used = true;
    return vk.EndCommandBuffer(cmd) == VK_SUCCESS;
}

bool import_sync(VkSemaphore semaphore, int fd) {
    VkImportSemaphoreFdInfoKHR info{VK_STRUCTURE_TYPE_IMPORT_SEMAPHORE_FD_INFO_KHR};
    info.semaphore = semaphore;
    info.flags = VK_SEMAPHORE_IMPORT_TEMPORARY_BIT;
    info.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
    info.fd = fd;
    if (vk.ImportSemaphoreFdKHR(g.device, &info) != VK_SUCCESS) {
        close(fd); // not taken over by the driver
        return false;
    }
    return true;
}

// A slot is used again only when the pacer is done with it and the GPU with what it submitted.
bool take_slot(Slot& s, Slot& next) {
    {
        std::unique_lock lock{g.pacer_mutex};
        if (!g.pacer_cv.wait_for(lock, std::chrono::seconds(4), [&] { return !s.busy; })) return false;
    }
    VkFence fences[2 + MaxGen];
    uint32_t count = 0;
    if (s.copy_pending) fences[count++] = s.copy_fence;
    for (int i = 0; i < MaxGen; ++i)
        if (s.gen_pending[i]) fences[count++] = s.gen_fence[i];
    // The copy after this slot's last one waited for this slot's batch_wait.
    if (next.copy_pending) fences[count++] = next.copy_fence;
    if (count && vk.WaitForFences(g.device, count, fences, VK_TRUE, WaitNs) != VK_SUCCESS) return false;
    count = 0;
    if (s.copy_pending) fences[count++] = s.copy_fence;
    for (int i = 0; i < MaxGen; ++i)
        if (s.gen_pending[i]) fences[count++] = s.gen_fence[i];
    if (count) vk.ResetFences(g.device, count, fences);
    s.copy_pending = false;
    for (bool& pending : s.gen_pending) pending = false;
    s.batch_imported = false;
    s.gen_count = 0;
    s.real_waits = false;
    return true;
}

uint32_t family_of(VkQueue queue) {
    for (const auto& q : g.queues)
        if (q.queue == queue) return q.family;
    return 0;
}

// ---- the present --------------------------------------------------------------------------------
VkResult passthrough_present(VkQueue queue, const VkPresentInfoKHR* info) {
    flush_pacer(); // frames handed over before this one come first
    if (info->swapchainCount == 1 && info->pSwapchains[0] == g.swapchain) {
        std::scoped_lock lock{g.pacer_mutex};
        if (g.held > 0) --g.held;
    }
    std::scoped_lock lock{g.queue_mutex};
    return vk.QueuePresentKHR(queue, info);
}

VKAPI_ATTR VkResult VKAPI_CALL hk_QueuePresentKHR(VkQueue queue, const VkPresentInfoKHR* info) {
    if (pace.installed) return pace_present(queue, info);
    if (!active() || info->swapchainCount != 1 || info->pSwapchains[0] != g.swapchain || g.images.empty() ||
        info->pImageIndices[0] >= g.images.size()) {
        return passthrough_present(queue, info);
    }
    const double now = now_ms();
    if (g.last_call_ms > 0) {
        const double ms = now - g.last_call_ms;
        if (ms > 1.0 && ms < 200.0) g.interval_ms += (ms - g.interval_ms) * 0.2;
        // After a pause (a loading screen, the game in the background) the frame before this one
        // is old: nothing is made between the two, the history only moves on.
        if (ms >= 400.0) g.skip_generation = 2;
    }
    g.last_call_ms = now;

    if (!make_slots(family_of(queue))) {
        disable("the Vulkan objects for frame generation could not be created");
        return passthrough_present(queue, info);
    }
    if (!ensure_context()) return passthrough_present(queue, info);

    Slot& s = g.slots[g.cycle % Slots];
    if (!take_slot(s, g.slots[(g.cycle + 1) % Slots])) {
        disable("a shown frame did not finish in time");
        return passthrough_present(queue, info);
    }
    const uint32_t real_index = info->pImageIndices[0];
    int count = g.frame < WarmupFrames ? 0 : cfg.multiplier - 1;
    if (g.skip_generation > 0) {
        --g.skip_generation;
        count = 0;
    }

    // 1. The real frame into the input buffer of this parity, in a submission of its own. It takes
    //    over what Unity's present waits for and signals what the real frame's present waits for.
    Shared& input = g.input[g.frame & 1];
    if (!record_input(s.copy_cmd, g.images[real_index], input)) {
        disable("a command buffer could not be recorded");
        return passthrough_present(queue, info);
    }
    {
        std::vector<VkSemaphore> waits(info->pWaitSemaphores, info->pWaitSemaphores + info->waitSemaphoreCount);
        if (g.batch_pending >= 0) waits.push_back(g.slots[g.batch_pending].batch_wait);
        const std::vector<VkPipelineStageFlags> stages(waits.size(), VK_PIPELINE_STAGE_TRANSFER_BIT);
        VkSemaphore signals[2] = {s.real_ready, s.input_ready};
        VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
        submit.waitSemaphoreCount = uint32_t(waits.size());
        submit.pWaitSemaphores = waits.data();
        submit.pWaitDstStageMask = stages.data();
        submit.commandBufferCount = 1;
        submit.pCommandBuffers = &s.copy_cmd;
        submit.signalSemaphoreCount = g.sync_host ? 1 : 2;
        submit.pSignalSemaphores = signals;
        VkResult r;
        {
            std::scoped_lock lock{g.queue_mutex};
            r = vk.QueueSubmit(queue, 1, &submit, s.copy_fence);
        }
        if (r != VK_SUCCESS) {
            disable("the copy of a frame could not be submitted (%d)", r);
            return passthrough_present(queue, info);
        }
        s.copy_pending = true;
        s.real_waits = true;
        g.batch_pending = -1;
    }
    // From here on the real frame goes through the pacer whatever happens: its present waits for
    // real_ready, and it must come after the frames already there.
    s.queue = queue;
    s.swapchain = g.swapchain;
    s.real_index = real_index;
    s.interval_ms = g.interval_ms;
    VkResult result = VK_SUCCESS;

    // 2. The sync file of that copy goes to the engine with the request for the frames.
    int input_fd = -1;
    if (!g.sync_host) {
        VkSemaphoreGetFdInfoKHR get{VK_STRUCTURE_TYPE_SEMAPHORE_GET_FD_INFO_KHR};
        get.semaphore = s.input_ready;
        get.handleType = VK_EXTERNAL_SEMAPHORE_HANDLE_TYPE_SYNC_FD_BIT;
        if (vk.GetSemaphoreFdKHR(g.device, &get, &input_fd) != VK_SUCCESS) {
            // input_ready stays signalled and is never waited for: no more sync files at all.
            LOGW("exporting a sync file failed: waiting on the CPU from now on");
            g.sync_host = true;
            input_fd = -1;
        }
    }
    if (g.sync_host) vk.WaitForFences(g.device, 1, &s.copy_fence, VK_TRUE, WaitNs);
    BbLsfgPresent out{};
    char error[512] = {};
    bool generated = eng.present(g.ctx, input_fd, uint32_t(count), &out, error, sizeof error) == 0;
    if (!generated) {
        LOGW("the engine failed: %s", error);
    } else {
        ++g.frame;
        bool host_wait = !out.gpu_synced || g.sync_host;
        if (out.batch_complete_fd >= 0) {
            if (!host_wait && import_sync(s.batch_wait, out.batch_complete_fd)) {
                s.batch_imported = true;
                g.batch_pending = int(g.cycle % Slots);
            } else {
                if (host_wait) close(out.batch_complete_fd);
                host_wait = true;
            }
        }
        bool waits[MaxGen] = {};
        for (int i = 0; i < count; ++i) {
            if (out.out_ready_fd[i] < 0) continue;
            if (!host_wait && import_sync(s.out_wait[i], out.out_ready_fd[i])) {
                waits[i] = true;
            } else {
                if (host_wait) close(out.out_ready_fd[i]);
                host_wait = true;
            }
        }
        if (host_wait) {
            // Some dependency is not a GPU one: the frames are complete once this returns. (A sync
            // file imported above is waited for all the same; it is signalled by then.)
            if (eng.wait(g.ctx, WaitNs) != 0) {
                LOGW("the engine did not finish in 2 s");
                generated = false;
            }
        }
        // 3. Each generated frame into a swapchain image of its own.
        for (int i = 0; generated && i < count; ++i) {
            uint32_t index = 0;
            const VkResult acquired = acquire_gated(UINT64_MAX, s.acquired[i], VK_NULL_HANDLE, &index);
            if (acquired != VK_SUCCESS && acquired != VK_SUBOPTIMAL_KHR) {
                result = acquired; // the window changed: Unity makes the swapchain again
                break;
            }
            if (acquired == VK_SUBOPTIMAL_KHR) result = acquired;
            bool ok = index < g.images.size() && record_output(s.gen_cmd[i], g.output[i], g.images[index]);
            if (ok) {
                VkSemaphore wait_for[2] = {s.acquired[i], s.out_wait[i]};
                const VkPipelineStageFlags stages[2] = {VK_PIPELINE_STAGE_TRANSFER_BIT, VK_PIPELINE_STAGE_TRANSFER_BIT};
                VkSubmitInfo submit{VK_STRUCTURE_TYPE_SUBMIT_INFO};
                submit.waitSemaphoreCount = waits[i] ? 2 : 1;
                submit.pWaitSemaphores = wait_for;
                submit.pWaitDstStageMask = stages;
                submit.commandBufferCount = 1;
                submit.pCommandBuffers = &s.gen_cmd[i];
                submit.signalSemaphoreCount = 1;
                submit.pSignalSemaphores = &s.gen_ready[i];
                std::scoped_lock lock{g.queue_mutex};
                ok = vk.QueueSubmit(queue, 1, &submit, s.gen_fence[i]) == VK_SUCCESS;
            }
            if (!ok) {
                // An acquired image that cannot be filled: nothing sane is left to do with this swapchain.
                generated = false;
                result = VK_ERROR_OUT_OF_DATE_KHR;
                break;
            }
            s.gen_pending[i] = true;
            s.gen_index[i] = index;
            s.gen_count = i + 1;
        }
    }

    // 4. The pacer shows them: the generated ones, then the real one.
    const int shown = s.gen_count;
    {
        std::scoped_lock lock{g.pacer_mutex};
        s.busy = true;
        g.pacer_queue.push_back(&s);
    }
    g.pacer_cv.notify_all();
    ++g.cycle;
    if (!generated) disable("%s", error[0] ? error : "a generated frame could not be shown");

    ++g.stats_real;
    g.stats_gen += uint32_t(shown);
    if (g.stats_start_ms == 0) g.stats_start_ms = now;
    if (now - g.stats_start_ms >= 5000.0) {
        const double seconds = (now - g.stats_start_ms) / 1000.0;
        double gap_mean = 0, gap_min = 0, gap_max = 0;
        {
            std::scoped_lock lock{g.pacer_mutex};
            if (g.gap_count) gap_mean = g.gap_sum / g.gap_count;
            gap_min = g.gap_min;
            gap_max = g.gap_max;
            g.gap_sum = 0;
            g.gap_count = 0;
        }
        LOGI("%.1f real + %.1f generated frames/s (x%d, %s); a frame to the screen every %.1f ms (%.1f to %.1f)",
             g.stats_real / seconds, g.stats_gen / seconds, cfg.multiplier, g.shader_set.c_str(), gap_mean, gap_min,
             gap_max);
        g.stats_start_ms = now;
        g.stats_real = g.stats_gen = 0;
    }

    const int deferred = g.deferred.exchange(VK_SUCCESS);
    if (result == VK_SUCCESS || (result > 0 && deferred < 0)) result = static_cast<VkResult>(deferred);
    if (info->pResults) info->pResults[0] = result;
    return result;
}

// ---- the queue, shared with the pacer -----------------------------------------------------------
VKAPI_ATTR VkResult VKAPI_CALL hk_QueueSubmit(VkQueue queue, uint32_t count, const VkSubmitInfo* submits, VkFence fence) {
    std::scoped_lock lock{g.queue_mutex};
    return vk.QueueSubmit(queue, count, submits, fence);
}
VKAPI_ATTR VkResult VKAPI_CALL hk_QueueSubmit2(VkQueue queue, uint32_t count, const VkSubmitInfo2* submits, VkFence fence) {
    std::scoped_lock lock{g.queue_mutex};
    return vk.QueueSubmit2(queue, count, submits, fence);
}
VKAPI_ATTR VkResult VKAPI_CALL hk_QueueSubmit2KHR(VkQueue queue, uint32_t count, const VkSubmitInfo2* submits, VkFence fence) {
    std::scoped_lock lock{g.queue_mutex};
    return vk.QueueSubmit2KHR(queue, count, submits, fence);
}
VKAPI_ATTR VkResult VKAPI_CALL hk_QueueWaitIdle(VkQueue queue) {
    std::scoped_lock lock{g.queue_mutex};
    return vk.QueueWaitIdle(queue);
}
VKAPI_ATTR VkResult VKAPI_CALL hk_DeviceWaitIdle(VkDevice device) {
    std::scoped_lock lock{g.queue_mutex};
    return vk.DeviceWaitIdle(device);
}
VKAPI_ATTR void VKAPI_CALL hk_GetDeviceQueue(VkDevice device, uint32_t family, uint32_t index, VkQueue* queue) {
    vk.GetDeviceQueue(device, family, index, queue);
    if (queue && *queue) g.queues.push_back({*queue, family});
}
VKAPI_ATTR void VKAPI_CALL hk_GetDeviceQueue2(VkDevice device, const VkDeviceQueueInfo2* info, VkQueue* queue) {
    vk.GetDeviceQueue2(device, info, queue);
    if (queue && *queue) g.queues.push_back({*queue, info->queueFamilyIndex});
}

// ---- the swapchain ------------------------------------------------------------------------------
VKAPI_ATTR VkResult VKAPI_CALL hk_CreateSwapchainKHR(VkDevice device, const VkSwapchainCreateInfoKHR* create,
                                                      const VkAllocationCallbacks* alloc, VkSwapchainKHR* swapchain) {
    VkSwapchainCreateInfoKHR ci = *create;
    uint32_t min_images = 2;
    if (pace.installed && pace.timing && device == g.device) {
        // Room for the frame the lead keeps waiting (see Pace).
        PFN_vkGetPhysicalDeviceSurfaceCapabilitiesKHR get_caps =
            reinterpret_cast<PFN_vkGetPhysicalDeviceSurfaceCapabilitiesKHR>(
                real_gipa(g.instance, "vkGetPhysicalDeviceSurfaceCapabilitiesKHR"));
        VkSurfaceCapabilitiesKHR caps{};
        ci.minImageCount += 1;
        if (get_caps && get_caps(g.phys, ci.surface, &caps) == VK_SUCCESS && caps.maxImageCount &&
            ci.minImageCount > caps.maxImageCount)
            ci.minImageCount = caps.maxImageCount;
    }
    if (active()) {
        // The old swapchain's frames are shown (or dropped) first.
        flush_pacer();
        g.swapchain = VK_NULL_HANDLE;
        g.images.clear();
        PFN_vkGetPhysicalDeviceSurfaceCapabilitiesKHR get_caps =
            reinterpret_cast<PFN_vkGetPhysicalDeviceSurfaceCapabilitiesKHR>(
                real_gipa(g.instance, "vkGetPhysicalDeviceSurfaceCapabilitiesKHR"));
        VkSurfaceCapabilitiesKHR caps{};
        const VkImageUsageFlags transfer = VK_IMAGE_USAGE_TRANSFER_SRC_BIT | VK_IMAGE_USAGE_TRANSFER_DST_BIT;
        if (!get_caps || get_caps(g.phys, ci.surface, &caps) != VK_SUCCESS ||
            (caps.supportedUsageFlags & transfer) != transfer) {
            disable("the screen's images cannot be copied from and to");
        } else {
            // On top of Unity's own: two cycles of frames can be in flight (the GPU is often a
            // frame or two behind what Unity has handed over).
            ci.minImageCount += 2 * uint32_t(cfg.multiplier - 1) + 1;
            min_images = caps.minImageCount;
            if (caps.maxImageCount && ci.minImageCount > caps.maxImageCount) ci.minImageCount = caps.maxImageCount;
            ci.imageUsage |= transfer;
            // Every frame is shown for at least one refresh: none replaces the one before it.
            ci.presentMode = VK_PRESENT_MODE_FIFO_KHR;
        }
    }
    const VkResult r = vk.CreateSwapchainKHR(device, &ci, alloc, swapchain);
    if (pace.installed && r == VK_SUCCESS && device == g.device) {
        // A new screen (size change, back from the background): a new grid, new statistics.
        pace.swapchain = *swapchain;
        pace.last_slot = 0;
        pace.last_actual = 0;
        pace.next_id = 1;
        LOGI("pacing swapchain %ux%u, %u images asked", ci.imageExtent.width, ci.imageExtent.height, ci.minImageCount);
    }
    if (r != VK_SUCCESS || !active()) return r;
    uint32_t count = 0;
    vk.GetSwapchainImagesKHR(device, *swapchain, &count, nullptr);
    g.images.resize(count);
    vk.GetSwapchainImagesKHR(device, *swapchain, &count, g.images.data());
    g.images.resize(count);
    const bool rgba8 = ci.imageFormat == VK_FORMAT_R8G8B8A8_UNORM || ci.imageFormat == VK_FORMAT_R8G8B8A8_SRGB;
    const int32_t shared = rgba8 ? VK_FORMAT_R8G8B8A8_UNORM : VK_FORMAT_R16G16B16A16_SFLOAT;
    if (eng.started && shared != g.shared_format) {
        disable("the screen's format changed while the game ran");
        return r;
    }
    // The engine's buffers are of the screen's size: the same context goes on when that stays
    // (the game was in the background), else a new one is made with the next frame.
    if (g.ctx >= 0 && (g.extent.width != ci.imageExtent.width || g.extent.height != ci.imageExtent.height))
        destroy_context();
    {
        // The surface keeps (its minimum - 1) images to itself; the rest can be out at once.
        std::scoped_lock lock{g.pacer_mutex};
        g.held = 0;
        g.allowed = count > min_images ? int(count - min_images) : 1;
    }
    g.swapchain = *swapchain;
    g.format = ci.imageFormat;
    g.extent = ci.imageExtent;
    g.raw_copy = rgba8;
    g.shared_format = shared;
    LOGI("swapchain %ux%u, format %d, %u images (Unity asked for %u, the surface needs %u), %s", ci.imageExtent.width,
         ci.imageExtent.height, ci.imageFormat, count, create->minImageCount, min_images,
         rgba8 ? "copied as is" : "blitted through RGBA16F");
    return r;
}

VKAPI_ATTR void VKAPI_CALL hk_DestroySwapchainKHR(VkDevice device, VkSwapchainKHR swapchain,
                                                  const VkAllocationCallbacks* alloc) {
    if (pace.installed && swapchain == pace.swapchain) pace.swapchain = VK_NULL_HANDLE;
    if (g.device_ok) {
        flush_pacer();
        if (swapchain == g.swapchain && swapchain != VK_NULL_HANDLE) {
            g.swapchain = VK_NULL_HANDLE;
            g.images.clear();
        }
        // The copies out of and into its images may still run.
        std::scoped_lock lock{g.queue_mutex};
        vk.DeviceWaitIdle(device);
    }
    vk.DestroySwapchainKHR(device, swapchain, alloc);
}

// ---- the device ---------------------------------------------------------------------------------
bool has(const std::vector<VkExtensionProperties>& list, const char* name) {
    for (const auto& e : list)
        if (!strcmp(e.extensionName, name)) return true;
    return false;
}

VKAPI_ATTR VkResult VKAPI_CALL hk_CreateDevice(VkPhysicalDevice phys, const VkDeviceCreateInfo* create,
                                                const VkAllocationCallbacks* alloc, VkDevice* device) {
    PFN_vkCreateDevice real = reinterpret_cast<PFN_vkCreateDevice>(real_gipa(g.instance, "vkCreateDevice"));
    if (!real) return VK_ERROR_INITIALIZATION_FAILED;
    if (g.device) return real(phys, create, alloc, device); // a second device: not ours to follow
    PFN_vkEnumerateDeviceExtensionProperties enumerate = reinterpret_cast<PFN_vkEnumerateDeviceExtensionProperties>(
        real_gipa(g.instance, "vkEnumerateDeviceExtensionProperties"));
    uint32_t count = 0;
    enumerate(phys, nullptr, &count, nullptr);
    std::vector<VkExtensionProperties> available(count);
    enumerate(phys, nullptr, &count, available.data());
    available.resize(count);

    if (pace.installed) {
        // Pacing only: Unity's device, plus presentation timing when the platform has it.
        std::vector<const char*> names(create->ppEnabledExtensionNames,
                                       create->ppEnabledExtensionNames + create->enabledExtensionCount);
        bool want = has(available, VK_GOOGLE_DISPLAY_TIMING_EXTENSION_NAME);
        for (const char* have : names)
            if (!strcmp(have, VK_GOOGLE_DISPLAY_TIMING_EXTENSION_NAME)) want = false; // already there
        bool timing = !want ? has(available, VK_GOOGLE_DISPLAY_TIMING_EXTENSION_NAME) : true;
        if (want) names.push_back(VK_GOOGLE_DISPLAY_TIMING_EXTENSION_NAME);
        VkDeviceCreateInfo ci = *create;
        ci.enabledExtensionCount = uint32_t(names.size());
        ci.ppEnabledExtensionNames = names.data();
        VkResult r = real(phys, &ci, alloc, device);
        if (r != VK_SUCCESS && want) {
            timing = false;
            r = real(phys, create, alloc, device);
        }
        if (r != VK_SUCCESS) return r;
        g.phys = phys;
        g.device = *device;
        if (!real_gdpa) real_gdpa = reinterpret_cast<PFN_vkGetDeviceProcAddr>(real_gipa(g.instance, "vkGetDeviceProcAddr"));
#define X(n) vk.n = reinterpret_cast<PFN_vk##n>(real_gdpa(*device, "vk" #n));
        DEV_FUNCS(X) DEV_FUNCS_OPTIONAL(X)
#undef X
        pace.past = reinterpret_cast<PFN_vkGetPastPresentationTimingGOOGLE>(
            real_gdpa(*device, "vkGetPastPresentationTimingGOOGLE"));
        pace.timing = timing && vk.QueuePresentKHR && vk.CreateSwapchainKHR;
        LOGI(pace.timing ? "frame pacing: on (presentation timing)" : "frame pacing: off (no presentation timing)");
        return r;
    }

    // Sharing images and sync files with the engine's device. The first two decide; the rest are
    // what they are built on (part of Vulkan 1.1, named for drivers that still want them named).
    static const char* const Needed[] = {VK_ANDROID_EXTERNAL_MEMORY_ANDROID_HARDWARE_BUFFER_EXTENSION_NAME,
                                         VK_KHR_EXTERNAL_SEMAPHORE_FD_EXTENSION_NAME};
    static const char* const Wanted[] = {VK_EXT_QUEUE_FAMILY_FOREIGN_EXTENSION_NAME,
                                         VK_KHR_SAMPLER_YCBCR_CONVERSION_EXTENSION_NAME,
                                         VK_KHR_EXTERNAL_MEMORY_EXTENSION_NAME,
                                         VK_KHR_EXTERNAL_SEMAPHORE_EXTENSION_NAME,
                                         VK_KHR_DEDICATED_ALLOCATION_EXTENSION_NAME,
                                         VK_KHR_GET_MEMORY_REQUIREMENTS_2_EXTENSION_NAME,
                                         VK_KHR_BIND_MEMORY_2_EXTENSION_NAME,
                                         VK_KHR_MAINTENANCE1_EXTENSION_NAME};
    std::vector<const char*> names(create->ppEnabledExtensionNames,
                                   create->ppEnabledExtensionNames + create->enabledExtensionCount);
    const auto add = [&](const char* name) {
        for (const char* have : names)
            if (!strcmp(have, name)) return;
        names.push_back(name);
    };
    bool ok = true;
    for (const char* name : Needed) ok = ok && has(available, name);
    VkDeviceCreateInfo ci = *create;
    if (ok) {
        for (const char* name : Needed) add(name);
        for (const char* name : Wanted)
            if (has(available, name)) add(name);
        ci.enabledExtensionCount = uint32_t(names.size());
        ci.ppEnabledExtensionNames = names.data();
    }
    VkResult r = real(phys, &ci, alloc, device);
    if (r != VK_SUCCESS && ok) {
        // Not with our extensions: the game's own device, and no frame generation.
        ok = false;
        r = real(phys, create, alloc, device);
        if (r == VK_SUCCESS) LOGW("the device refused the sharing extensions");
    }
    if (r != VK_SUCCESS) return r;
    g.phys = phys;
    g.device = *device;
    PFN_vkGetDeviceProcAddr gdpa = real_gdpa
        ? real_gdpa
        : reinterpret_cast<PFN_vkGetDeviceProcAddr>(real_gipa(g.instance, "vkGetDeviceProcAddr"));
    real_gdpa = gdpa;
    bool complete = true;
#define X(n) \
    vk.n = reinterpret_cast<PFN_vk##n>(gdpa(*device, "vk" #n)); \
    if (!vk.n) { if (ok) LOGW("no vk" #n); complete = false; }
    DEV_FUNCS(X)
#undef X
#define X(n) vk.n = reinterpret_cast<PFN_vk##n>(gdpa(*device, "vk" #n));
    DEV_FUNCS_OPTIONAL(X)
#undef X
    g.device_ok = ok && complete;
    if (!g.device_ok) {
        g.failed = true;
        status("off: this phone's graphics driver cannot share images with the frame generation engine");
    } else {
        g.pacer_quit = false;
        g.pacer = std::thread(pacer_main);
        pthread_setname_np(g.pacer.native_handle(), "MouseFG-pacer");
    }
    return r;
}

VKAPI_ATTR void VKAPI_CALL hk_DestroyDevice(VkDevice device, const VkAllocationCallbacks* alloc) {
    PFN_vkDestroyDevice real = vk.DestroyDevice;
    if (device == g.device && device != VK_NULL_HANDLE) {
        pace.timing = false;
        pace.swapchain = VK_NULL_HANDLE;
        if (g.pacer.joinable()) {
            flush_pacer();
            {
                std::scoped_lock lock{g.pacer_mutex};
                g.pacer_quit = true;
            }
            g.pacer_cv.notify_all();
            g.pacer.join();
        }
        if (g.device_ok) {
            destroy_context();
            if (eng.started) {
                eng.shutdown();
                eng.started = false;
            }
            vk.DeviceWaitIdle(device);
            for (Slot& s : g.slots) {
                for (VkSemaphore sem : {s.input_ready, s.real_ready, s.batch_wait})
                    if (sem) vk.DestroySemaphore(device, sem, nullptr);
                if (s.copy_fence) vk.DestroyFence(device, s.copy_fence, nullptr);
                for (int i = 0; i < MaxGen; ++i) {
                    for (VkSemaphore sem : {s.acquired[i], s.out_wait[i], s.gen_ready[i]})
                        if (sem) vk.DestroySemaphore(device, sem, nullptr);
                    if (s.gen_fence[i]) vk.DestroyFence(device, s.gen_fence[i], nullptr);
                }
                s = {};
            }
            if (g.pool) vk.DestroyCommandPool(device, g.pool, nullptr);
        }
        g.pool = VK_NULL_HANDLE;
        g.slots_made = false;
        g.device = VK_NULL_HANDLE;
        g.device_ok = false;
        g.queues.clear();
    }
    if (real) real(device, alloc);
}

VKAPI_ATTR VkResult VKAPI_CALL hk_CreateInstance(const VkInstanceCreateInfo* create, const VkAllocationCallbacks* alloc,
                                                  VkInstance* instance) {
    PFN_vkCreateInstance real = reinterpret_cast<PFN_vkCreateInstance>(real_gipa(nullptr, "vkCreateInstance"));
    const VkResult r = real(create, alloc, instance);
    // Unity makes an instance to look at the GPU, destroys it and makes the one it keeps: the
    // newest is the one its device belongs to.
    if (r == VK_SUCCESS) g.instance = *instance;
    return r;
}

VKAPI_ATTR void VKAPI_CALL hk_DestroyInstance(VkInstance instance, const VkAllocationCallbacks* alloc) {
    PFN_vkDestroyInstance real = reinterpret_cast<PFN_vkDestroyInstance>(real_gipa(instance, "vkDestroyInstance"));
    if (instance == g.instance) g.instance = VK_NULL_HANDLE;
    if (real) real(instance, alloc);
}

// ---- what Unity gets instead ---------------------------------------------------------------------
VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL hk_GetInstanceProcAddr(VkInstance instance, const char* name);
VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL hk_GetDeviceProcAddr(VkDevice device, const char* name);

struct Hook {
    const char* name;
    PFN_vkVoidFunction fn;
};
#define HOOK(n) {"vk" #n, reinterpret_cast<PFN_vkVoidFunction>(hk_##n)}
const Hook Hooks[] = {
    HOOK(GetInstanceProcAddr), HOOK(GetDeviceProcAddr), HOOK(CreateInstance),  HOOK(CreateDevice),
    HOOK(DestroyInstance),     HOOK(AcquireNextImageKHR),
    HOOK(DestroyDevice),       HOOK(GetDeviceQueue),    HOOK(GetDeviceQueue2), HOOK(CreateSwapchainKHR),
    HOOK(DestroySwapchainKHR), HOOK(QueuePresentKHR),   HOOK(QueueSubmit),     HOOK(QueueSubmit2),
    HOOK(QueueSubmit2KHR),     HOOK(QueueWaitIdle),     HOOK(DeviceWaitIdle),
};

// Unity may ask for a device function before there is a device (through the instance), so the
// wrappers are handed out always; each one is a plain call through while frame generation is off.
PFN_vkVoidFunction hooked(const char* name, PFN_vkVoidFunction real) {
    if (!real || !name) return real;
    for (const Hook& h : Hooks)
        if (!strcmp(h.name, name)) return h.fn;
    return real;
}

VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL hk_GetInstanceProcAddr(VkInstance instance, const char* name) {
    return hooked(name, real_gipa(instance, name));
}

VKAPI_ATTR PFN_vkVoidFunction VKAPI_CALL hk_GetDeviceProcAddr(VkDevice device, const char* name) {
    if (!real_gdpa) real_gdpa = reinterpret_cast<PFN_vkGetDeviceProcAddr>(real_gipa(g.instance, "vkGetDeviceProcAddr"));
    PFN_vkVoidFunction real = real_gdpa(device, name);
    return !g.device || device == g.device ? hooked(name, real) : real;
}

// ---- getting between Unity and libvulkan ---------------------------------------------------------
// Unity takes most of Vulkan straight from libvulkan.so's exports with dlsym, the rest through
// vkGetInstanceProcAddr / vkGetDeviceProcAddr: all three ways give the wrappers.
void* hk_dlsym(void* handle, const char* name) {
    void* real = dlsym(handle, name);
    if (!real || !name || name[0] != 'v' || name[1] != 'k') return real;
    if (!real_gipa) {
        real_gipa = reinterpret_cast<PFN_vkGetInstanceProcAddr>(dlsym(handle, "vkGetInstanceProcAddr"));
        real_gdpa = reinterpret_cast<PFN_vkGetDeviceProcAddr>(dlsym(handle, "vkGetDeviceProcAddr"));
        if (!real_gipa) return real;
        LOGI("Unity's Vulkan goes through frame generation");
    }
    return reinterpret_cast<void*>(hooked(name, reinterpret_cast<PFN_vkVoidFunction>(real)));
}

struct Patch {
    const char* library;
    const char* symbol;
    void* replacement;
    int patched;
};

int patch_library(dl_phdr_info* info, size_t, void* data) {
    Patch& p = *static_cast<Patch*>(data);
    if (!info->dlpi_name || !strstr(info->dlpi_name, p.library)) return 0;
    const ElfW(Dyn)* dyn = nullptr;
    for (int i = 0; i < info->dlpi_phnum; ++i)
        if (info->dlpi_phdr[i].p_type == PT_DYNAMIC)
            dyn = reinterpret_cast<const ElfW(Dyn)*>(info->dlpi_addr + info->dlpi_phdr[i].p_vaddr);
    if (!dyn) return 1;
    const ElfW(Sym)* symtab = nullptr;
    const char* strtab = nullptr;
    const ElfW(Rela)* tables[2] = {};
    size_t sizes[2] = {};
    for (; dyn->d_tag != DT_NULL; ++dyn) {
        const ElfW(Addr) at = info->dlpi_addr + dyn->d_un.d_ptr;
        switch (dyn->d_tag) {
        case DT_SYMTAB: symtab = reinterpret_cast<const ElfW(Sym)*>(at); break;
        case DT_STRTAB: strtab = reinterpret_cast<const char*>(at); break;
        case DT_JMPREL: tables[0] = reinterpret_cast<const ElfW(Rela)*>(at); break;
        case DT_PLTRELSZ: sizes[0] = dyn->d_un.d_val; break;
        case DT_RELA: tables[1] = reinterpret_cast<const ElfW(Rela)*>(at); break;
        case DT_RELASZ: sizes[1] = dyn->d_un.d_val; break;
        }
    }
    if (!symtab || !strtab) return 1;
    const long page = sysconf(_SC_PAGESIZE);
    for (int t = 0; t < 2; ++t) {
        if (!tables[t]) continue;
        for (size_t i = 0; i < sizes[t] / sizeof(ElfW(Rela)); ++i) {
            const ElfW(Rela)& rela = tables[t][i];
            const auto type = ELF64_R_TYPE(rela.r_info);
            if (type != R_AARCH64_JUMP_SLOT && type != R_AARCH64_GLOB_DAT) continue;
            if (strcmp(strtab + symtab[ELF64_R_SYM(rela.r_info)].st_name, p.symbol)) continue;
            void** slot = reinterpret_cast<void**>(info->dlpi_addr + rela.r_offset);
            void* start = reinterpret_cast<void*>(reinterpret_cast<uintptr_t>(slot) & ~uintptr_t(page - 1));
            if (mprotect(start, size_t(page), PROT_READ | PROT_WRITE) != 0) continue;
            *slot = p.replacement;
            // (left writable: whether the page was read-only before is not known here, and a
            // writable GOT is how a library without full RELRO has it anyway.)
            ++p.patched;
        }
    }
    return 1;
}

} // namespace

extern "C" JNIEXPORT jboolean JNICALL Java_dev_mousedroid_shell_FrameGen_install(JNIEnv* env, jclass, jstring dll,
                                                                                   jstring status_file, jint multiplier,
                                                                                   jfloat flow, jboolean performance,
                                                                                   jboolean fp16) {
    const auto text = [&](jstring s) {
        const char* chars = s ? env->GetStringUTFChars(s, nullptr) : nullptr;
        std::string out = chars ? chars : "";
        if (chars) env->ReleaseStringUTFChars(s, chars);
        return out;
    };
    cfg.dll = text(dll);
    cfg.status = text(status_file);
    cfg.multiplier = multiplier < 2 ? 2 : multiplier > 4 ? 4 : multiplier;
    cfg.flow = flow;
    cfg.performance = performance ? 1 : 0;
    cfg.fp16 = fp16 ? 1 : 0;
    // The engine is loaded here, before Unity's own loader does it (which then gets this same
    // library): its Vulkan lookup must be redirected before it runs for the first time.
    if (!dlopen("libunity.so", RTLD_NOW)) {
        status("off: libunity.so did not load early (%s)", dlerror());
        return JNI_FALSE;
    }
    Patch patch{"libunity.so", "dlsym", reinterpret_cast<void*>(hk_dlsym), 0};
    dl_iterate_phdr(patch_library, &patch);
    if (patch.patched == 0) {
        status("off: the game engine's Vulkan loader was not found");
        return JNI_FALSE;
    }
    status("starting: %dx", cfg.multiplier);
    return JNI_TRUE;
}

// The APK without an engine (NO_GAME=1) has libunity.so in app storage, reachable only by its
// path (MouseActivity.stageCode); once it is loaded that way, the bare name used below finds it.
extern "C" JNIEXPORT jboolean JNICALL Java_dev_mousedroid_shell_FrameGen_preloadEngine(JNIEnv* env, jclass, jstring path) {
    if (dlopen("libunity.so", RTLD_NOW | RTLD_NOLOAD)) return JNI_TRUE;
    if (dlopen("libunity.so", RTLD_NOW)) return JNI_TRUE;
    const char* chars = path ? env->GetStringUTFChars(path, nullptr) : nullptr;
    void* h = chars ? dlopen(chars, RTLD_NOW) : nullptr;
    if (!h) LOGW("libunity.so not loaded from %s: %s", chars ? chars : "?", dlerror());
    if (chars) env->ReleaseStringUTFChars(path, chars);
    return h ? JNI_TRUE : JNI_FALSE;
}

// Frame generation off: the same way in, for frame pacing only (see Pace).
extern "C" JNIEXPORT jboolean JNICALL Java_dev_mousedroid_shell_FrameGen_installPacing(JNIEnv*, jclass) {
    if (pace.installed) return JNI_TRUE;
    if (!dlopen("libunity.so", RTLD_NOW)) {
        LOGW("frame pacing: libunity.so did not load early (%s)", dlerror());
        return JNI_FALSE;
    }
    Patch patch{"libunity.so", "dlsym", reinterpret_cast<void*>(hk_dlsym), 0};
    pace.installed = true; // before the patch: the first Vulkan lookup may come at once
    dl_iterate_phdr(patch_library, &patch);
    if (patch.patched == 0) {
        pace.installed = false;
        LOGW("frame pacing: the game engine's Vulkan loader was not found");
        return JNI_FALSE;
    }
    LOGI("frame pacing: hooked");
    return JNI_TRUE;
}

// For comparing (tools/urp.sh lead=<ms>): a fixed lead, or < 0 to learn it again.
extern "C" __attribute__((visibility("default"))) void mousefg_set_pacing_lead(int64_t ns) {
    pace.lead_fixed = ns;
    if (ns < 0) pace.lead = 0;
    LOGI("frame pacing: lead %s", ns < 0 ? "learnt" : "fixed");
}

// Called by the game (tools/compat/FrameRate.cs, P/Invoke) whenever its frame-rate limit changes:
// the time between two frames on screen, 0 for none. Answers whether frames will be paced, i.e.
// whether the game should lift its own CPU cap.
extern "C" __attribute__((visibility("default"))) int mousefg_set_frame_interval(int64_t ns) {
    pace.interval_ns.store(ns > 0 ? ns : 0, std::memory_order_relaxed);
    const bool on = pace.installed && pace.timing && ns > 0;
    LOGI("frame pacing: interval %.2f ms -> %s", double(ns) / 1e6, on ? "paced" : "not paced");
    return on ? 1 : 0;
}
