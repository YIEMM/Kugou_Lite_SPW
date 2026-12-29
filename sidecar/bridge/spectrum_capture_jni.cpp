/*
 * spectrum_capture_jni.cpp — WASAPI 默认输出设备环回采集（P2，2026-12-17）
 *
 * 为什么需要：上游 Rust 频谱 API（spectrum_feed_pcm）只接受 PCM，不会自己采音频；
 * 本插件运行在 SPW 宿主进程里，拿不到宿主解码器的 PCM。这里用 Windows 默认渲染
 * 端点的环回采集拿系统正在播放的声音（与上游 Windows runner 的 WASAPI 思路一致），
 * 把原始交错 PCM 暂存在内存，由 Kotlin 上层定时 TakePcm → SpectrumEngine.feedPcm。
 *
 * 这是设备环回（eRender/eConsole），会混入其它应用的声音；仅作可视化，不用于识曲。
 * 许可证：MIT（本项目自有实现）。
 */
#define WIN32_LEAN_AND_MEAN
#include <windows.h>
#include <mmdeviceapi.h>
#include <audioclient.h>
#include <audioclientactivationparams.h>
#include <mmreg.h>
#include <jni.h>
#include <objbase.h>
#include <propidl.h>

#include <atomic>
#include <cstring>
#include <mutex>
#include <thread>
#include <vector>

namespace {

const size_t kMaxBufferBytes = 4 * 1024 * 1024;
std::mutex g_mu;
std::vector<unsigned char> g_pcm;
std::atomic<bool> g_running{false};
std::atomic<bool> g_started{false};
std::atomic<bool> g_failed{false};
std::thread g_thread;
std::atomic<int> g_sampleRate{0};
std::atomic<int> g_channels{0};
std::atomic<int> g_encoding{0};

void appendBytes(const unsigned char* data, size_t len) {
    if (data == nullptr || len == 0) return;
    std::lock_guard<std::mutex> lk(g_mu);
    if (g_pcm.size() + len > kMaxBufferBytes) {
        // 消费端跟不上时丢最旧的一半，保持内存有界并保留最新声音
        size_t drop = g_pcm.size() > kMaxBufferBytes / 2 ? g_pcm.size() - kMaxBufferBytes / 2 : 0;
        if (drop > 0) g_pcm.erase(g_pcm.begin(), g_pcm.begin() + (long long)drop);
        if (g_pcm.size() + len > kMaxBufferBytes) { g_pcm.clear(); }
    }
    g_pcm.insert(g_pcm.end(), data, data + len);
}

/** 混合格式 → 上游 SpectrumEngine 编码常量（3=int8/2=int16/4=float32）；不支持返回 0。 */
int encodingOf(const WAVEFORMATEX* wf) {
    if (wf == nullptr) return 0;
    if (wf->wFormatTag == WAVE_FORMAT_IEEE_FLOAT) return 4;
    if (wf->wFormatTag == WAVE_FORMAT_PCM) return wf->wBitsPerSample == 8 ? 3 : 2;
    if (wf->wFormatTag == WAVE_FORMAT_EXTENSIBLE) {
        const WAVEFORMATEXTENSIBLE* ext = reinterpret_cast<const WAVEFORMATEXTENSIBLE*>(wf);
        // KSDATAFORMAT_SUBTYPE_IEEE_FLOAT / _PCM 的 Data1 分别是 3 / 1
        if (ext->SubFormat.Data1 == 3) return 4;
        if (ext->SubFormat.Data1 == 1) return wf->wBitsPerSample == 8 ? 3 : 2;
    }
    return 0;
}

void captureThread() {
    const HRESULT coHr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    IMMDeviceEnumerator* enumerator = nullptr;
    IMMDevice* device = nullptr;
    IAudioClient* client = nullptr;
    IAudioCaptureClient* capture = nullptr;
    WAVEFORMATEX* wf = nullptr;
    bool clientStarted = false;
    do {
        HRESULT hr = CoCreateInstance(__uuidof(MMDeviceEnumerator), nullptr, CLSCTX_ALL, IID_PPV_ARGS(&enumerator));
        if (FAILED(hr) || enumerator == nullptr) break;
        hr = enumerator->GetDefaultAudioEndpoint(eRender, eConsole, &device);
        if (FAILED(hr) || device == nullptr) break;
        hr = device->Activate(__uuidof(IAudioClient), CLSCTX_ALL, nullptr, reinterpret_cast<void**>(&client));
        if (FAILED(hr) || client == nullptr) break;
        hr = client->GetMixFormat(&wf);
        if (FAILED(hr) || wf == nullptr) break;
        const int enc = encodingOf(wf);
        if (enc == 0) break;
        g_sampleRate.store((int)wf->nSamplesPerSec);
        g_channels.store((int)wf->nChannels);
        g_encoding.store(enc);
        // 环回采集要求共享模式 + LOOPBACK；1 秒缓冲足够抵抗调度抖动
        hr = client->Initialize(AUDCLNT_SHAREMODE_SHARED, AUDCLNT_STREAMFLAGS_LOOPBACK, 10000000, 0, wf, nullptr);
        if (FAILED(hr)) break;
        hr = client->GetService(__uuidof(IAudioCaptureClient), reinterpret_cast<void**>(&capture));
        if (FAILED(hr) || capture == nullptr) break;
        hr = client->Start();
        if (FAILED(hr)) break;
        clientStarted = true;
        g_started.store(true);
        while (g_running.load(std::memory_order_relaxed)) {
            UINT32 packet = 0;
            if (FAILED(capture->GetNextPacketSize(&packet))) break;
            while (packet > 0 && g_running.load(std::memory_order_relaxed)) {
                BYTE* data = nullptr;
                UINT32 frames = 0;
                DWORD flags = 0;
                hr = capture->GetBuffer(&data, &frames, &flags, nullptr, nullptr);
                if (FAILED(hr)) break;
                if (frames > 0) {
                    const size_t bytes = (size_t)frames * (size_t)wf->nBlockAlign;
                    if ((flags & AUDCLNT_BUFFERFLAGS_SILENT) != 0) {
                        static const unsigned char kZero[4096] = {0};
                        size_t left = bytes;
                        while (left > 0) { size_t n = left > sizeof(kZero) ? sizeof(kZero) : left; appendBytes(kZero, n); left -= n; }
                    } else {
                        appendBytes(data, bytes);
                    }
                }
                capture->ReleaseBuffer(frames);
                if (FAILED(capture->GetNextPacketSize(&packet))) break;
            }
            Sleep(15);
        }
    } while (false);

    if (clientStarted && client != nullptr) client->Stop();
    if (capture != nullptr) capture->Release();
    if (wf != nullptr) CoTaskMemFree(wf);
    if (client != nullptr) client->Release();
    if (device != nullptr) device->Release();
    if (enumerator != nullptr) enumerator->Release();
    if (SUCCEEDED(coHr)) CoUninitialize();
    if (!g_started.load()) g_failed.store(true);
    g_started.store(true); // 让 Start 等待方退出循环，由 g_failed 区分成败
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nSpectrumCaptureActive(JNIEnv*, jclass) {
    return g_running.load() ? JNI_TRUE : JNI_FALSE;
}

/** 返回采集到的 PCM 采样率；失败返回 0（线程内初始化失败或设备不可用）。 */
JNIEXPORT jint JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nSpectrumCaptureStart(JNIEnv*, jclass) {
    if (g_running.load()) return g_sampleRate.load();
    {
        std::lock_guard<std::mutex> lk(g_mu);
        g_pcm.clear();
    }
    g_started.store(false);
    g_failed.store(false);
    g_sampleRate.store(0); g_channels.store(0); g_encoding.store(0);
    g_running.store(true);
    try {
        if (g_thread.joinable()) g_thread.join();
        g_thread = std::thread(captureThread);
    } catch (...) {
        g_running.store(false);
        return 0;
    }
    // 最多等 3 秒初始化的结果（与上游 Windows capture 一致）
    for (int i = 0; i < 300 && !g_started.load(); ++i) Sleep(10);
    if (!g_started.load()) {
        g_running.store(false);
        if (g_thread.joinable()) g_thread.join();
        return 0;
    }
    if (g_failed.load() || g_sampleRate.load() <= 0) {
        g_running.store(false);
        if (g_thread.joinable()) g_thread.join();
        return 0;
    }
    return g_sampleRate.load();
}

JNIEXPORT void JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nSpectrumCaptureStop(JNIEnv*, jclass) {
    g_running.store(false);
    if (g_thread.joinable()) g_thread.join();
    std::lock_guard<std::mutex> lk(g_mu);
    g_pcm.clear();
}

JNIEXPORT jint JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nSpectrumCaptureSampleRate(JNIEnv*, jclass) { return g_sampleRate.load(); }
JNIEXPORT jint JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nSpectrumCaptureChannels(JNIEnv*, jclass) { return g_channels.load(); }
JNIEXPORT jint JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nSpectrumCaptureEncoding(JNIEnv*, jclass) { return g_encoding.load(); }

/** 取走并清空当前缓冲的原始交错 PCM（无数据时返回空数组）。 */
JNIEXPORT jbyteArray JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nSpectrumCaptureTake(JNIEnv* env, jclass) {
    std::vector<unsigned char> out;
    {
        std::lock_guard<std::mutex> lk(g_mu);
        out.swap(g_pcm);
    }
    jbyteArray arr = env->NewByteArray((jsize)out.size());
    if (arr != nullptr && !out.empty()) {
        env->SetByteArrayRegion(arr, 0, (jsize)out.size(), reinterpret_cast<const jbyte*>(out.data()));
    }
    return arr;
}

} // extern "C"

// =========================================================================
// 进程级 WASAPI Loopback（仅采集 Salt Player 自身进程树音频，不混入其它软件）
// 仅用于主页 FM 卡片实时频谱可视化；全局听歌识曲仍使用上面的设备级环回。
// 需要 Windows 10 20348+ / Windows 11。
// =========================================================================
namespace {

std::mutex g_procMu;
std::vector<unsigned char> g_procPcm;
std::atomic<bool> g_procRunning{false};
std::atomic<bool> g_procStarted{false};
std::atomic<bool> g_procFailed{false};
std::thread g_procThread;
std::atomic<int> g_procSampleRate{0};
std::atomic<int> g_procChannels{0};
std::atomic<int> g_procEncoding{0};

void procAppendBytes(const unsigned char* data, size_t len) {
    if (data == nullptr || len == 0) return;
    std::lock_guard<std::mutex> lk(g_procMu);
    if (g_procPcm.size() + len > kMaxBufferBytes) {
        size_t drop = g_procPcm.size() > kMaxBufferBytes / 2 ? g_procPcm.size() - kMaxBufferBytes / 2 : 0;
        if (drop > 0) g_procPcm.erase(g_procPcm.begin(), g_procPcm.begin() + (long long)drop);
        if (g_procPcm.size() + len > kMaxBufferBytes) { g_procPcm.clear(); }
    }
    g_procPcm.insert(g_procPcm.end(), data, data + len);
}

class ProcActivationHandler final : public IActivateAudioInterfaceCompletionHandler, public IAgileObject {
public:
    explicit ProcActivationHandler(HANDLE ev) : m_event(ev) {}
    HRESULT WaitAndGet(IAudioClient** out, DWORD timeoutMs) {
        if (WaitForSingleObject(m_event, timeoutMs) != WAIT_OBJECT_0) return E_FAIL;
        std::lock_guard<std::mutex> lk(m_mu);
        if (FAILED(m_hr) || m_client == nullptr) return FAILED(m_hr) ? m_hr : E_FAIL;
        m_client->AddRef();
        *out = m_client;
        return S_OK;
    }

    STDMETHODIMP QueryInterface(REFIID riid, void** ppv) override {
        if (ppv == nullptr) return E_POINTER;
        if (riid == __uuidof(IUnknown) || riid == __uuidof(IActivateAudioInterfaceCompletionHandler)) {
            *ppv = static_cast<IActivateAudioInterfaceCompletionHandler*>(this);
        } else if (riid == __uuidof(IAgileObject)) {
            *ppv = static_cast<IAgileObject*>(this);
        } else {
            *ppv = nullptr;
            return E_NOINTERFACE;
        }
        AddRef();
        return S_OK;
    }
    STDMETHODIMP_(ULONG) AddRef() override { return (ULONG)InterlockedIncrement(&m_ref); }
    STDMETHODIMP_(ULONG) Release() override {
        ULONG c = (ULONG)InterlockedDecrement(&m_ref);
        if (c == 0) delete this;
        return c;
    }

    STDMETHODIMP ActivateCompleted(IActivateAudioInterfaceAsyncOperation* op) override {
        HRESULT hrActivate = E_FAIL;
        IUnknown* unk = nullptr;
        if (op != nullptr && SUCCEEDED(op->GetActivateResult(&hrActivate, &unk)) && SUCCEEDED(hrActivate) && unk != nullptr) {
            IAudioClient* client = nullptr;
            HRESULT hrQi = unk->QueryInterface(__uuidof(IAudioClient), reinterpret_cast<void**>(&client));
            std::lock_guard<std::mutex> lk(m_mu);
            m_hr = hrQi;
            m_client = SUCCEEDED(hrQi) ? client : nullptr;
            unk->Release();
        } else {
            if (unk != nullptr) unk->Release();
            std::lock_guard<std::mutex> lk(m_mu);
            m_hr = FAILED(hrActivate) ? hrActivate : E_FAIL;
        }
        SetEvent(m_event);
        return S_OK;
    }

    ~ProcActivationHandler() {
        std::lock_guard<std::mutex> lk(m_mu);
        if (m_client != nullptr) { m_client->Release(); m_client = nullptr; }
    }

private:
    LONG m_ref = 1;
    HANDLE m_event = nullptr;
    std::mutex m_mu;
    HRESULT m_hr = E_FAIL;
    IAudioClient* m_client = nullptr;
};

void processCaptureThread(DWORD targetPid) {
    const HRESULT coHr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    HANDLE ev = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    ProcActivationHandler* handler = (ev != nullptr) ? new ProcActivationHandler(ev) : nullptr;
    IActivateAudioInterfaceAsyncOperation* asyncOp = nullptr;
    IAudioClient* client = nullptr;
    IAudioCaptureClient* capture = nullptr;
    bool clientStarted = false;

    do {
        if (ev == nullptr || handler == nullptr) break;
        AUDIOCLIENT_ACTIVATION_PARAMS params = {};
        params.ActivationType = AUDIOCLIENT_ACTIVATION_TYPE_PROCESS_LOOPBACK;
        params.ProcessLoopbackParams.ProcessLoopbackMode = PROCESS_LOOPBACK_MODE_INCLUDE_TARGET_PROCESS_TREE;
        params.ProcessLoopbackParams.TargetProcessId = targetPid;

        PROPVARIANT activateParams = {};
        activateParams.vt = VT_BLOB;
        activateParams.blob.cbSize = sizeof(params);
        activateParams.blob.pBlobData = reinterpret_cast<BYTE*>(&params);

        HRESULT hr = ActivateAudioInterfaceAsync(
            VIRTUAL_AUDIO_DEVICE_PROCESS_LOOPBACK,
            __uuidof(IAudioClient),
            &activateParams,
            handler,
            &asyncOp);
        if (FAILED(hr)) break;
        hr = handler->WaitAndGet(&client, 3000);
        if (FAILED(hr) || client == nullptr) break;

        // 进程环回要求调用方明确指定捕获格式（48kHz / 立体声 / 32-bit float）
        WAVEFORMATEX wf = {};
        wf.wFormatTag = WAVE_FORMAT_IEEE_FLOAT;
        wf.nChannels = 2;
        wf.nSamplesPerSec = 48000;
        wf.wBitsPerSample = 32;
        wf.nBlockAlign = (wf.nChannels * wf.wBitsPerSample) / 8;
        wf.nAvgBytesPerSec = wf.nSamplesPerSec * wf.nBlockAlign;

        hr = client->Initialize(
            AUDCLNT_SHAREMODE_SHARED,
            AUDCLNT_STREAMFLAGS_LOOPBACK | AUDCLNT_STREAMFLAGS_AUTOCONVERTPCM | AUDCLNT_STREAMFLAGS_SRC_DEFAULT_QUALITY,
            10000000,
            0,
            &wf,
            nullptr);
        if (FAILED(hr)) break;

        hr = client->GetService(__uuidof(IAudioCaptureClient), reinterpret_cast<void**>(&capture));
        if (FAILED(hr) || capture == nullptr) break;

        g_procSampleRate.store((int)wf.nSamplesPerSec);
        g_procChannels.store((int)wf.nChannels);
        g_procEncoding.store(4);

        hr = client->Start();
        if (FAILED(hr)) break;
        clientStarted = true;
        g_procStarted.store(true);

        while (g_procRunning.load(std::memory_order_relaxed)) {
            UINT32 packet = 0;
            if (FAILED(capture->GetNextPacketSize(&packet))) break;
            while (packet > 0 && g_procRunning.load(std::memory_order_relaxed)) {
                BYTE* data = nullptr;
                UINT32 frames = 0;
                DWORD flags = 0;
                hr = capture->GetBuffer(&data, &frames, &flags, nullptr, nullptr);
                if (FAILED(hr)) break;
                if (frames > 0) {
                    const size_t bytes = (size_t)frames * (size_t)wf.nBlockAlign;
                    if ((flags & AUDCLNT_BUFFERFLAGS_SILENT) != 0) {
                        static const unsigned char kZero[4096] = {0};
                        size_t left = bytes;
                        while (left > 0) { size_t n = left > sizeof(kZero) ? sizeof(kZero) : left; procAppendBytes(kZero, n); left -= n; }
                    } else {
                        procAppendBytes(data, bytes);
                    }
                }
                capture->ReleaseBuffer(frames);
                if (FAILED(capture->GetNextPacketSize(&packet))) break;
            }
            Sleep(15);
        }
    } while (false);

    if (clientStarted && client != nullptr) client->Stop();
    if (capture != nullptr) capture->Release();
    if (client != nullptr) client->Release();
    if (asyncOp != nullptr) asyncOp->Release();
    if (handler != nullptr) handler->Release();
    if (ev != nullptr) CloseHandle(ev);
    if (SUCCEEDED(coHr)) CoUninitialize();
    if (!g_procStarted.load()) g_procFailed.store(true);
    g_procStarted.store(true);
}

} // namespace

extern "C" {

JNIEXPORT jboolean JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nProcessSpectrumCaptureActive(JNIEnv*, jclass) {
    return g_procRunning.load() ? JNI_TRUE : JNI_FALSE;
}

/** 启动仅针对指定 PID（<=0 时自动取当前进程 GetCurrentProcessId()）的进程级音频环回采集。 */
JNIEXPORT jint JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nProcessSpectrumCaptureStart(JNIEnv*, jclass, jint pid) {
    if (g_procRunning.load()) return g_procSampleRate.load();
    {
        std::lock_guard<std::mutex> lk(g_procMu);
        g_procPcm.clear();
    }
    const DWORD targetPid = (pid > 0) ? (DWORD)pid : GetCurrentProcessId();
    g_procStarted.store(false);
    g_procFailed.store(false);
    g_procSampleRate.store(0); g_procChannels.store(0); g_procEncoding.store(0);
    g_procRunning.store(true);
    try {
        if (g_procThread.joinable()) g_procThread.join();
        g_procThread = std::thread(processCaptureThread, targetPid);
    } catch (...) {
        g_procRunning.store(false);
        return 0;
    }
    for (int i = 0; i < 300 && !g_procStarted.load(); ++i) Sleep(10);
    if (!g_procStarted.load() || g_procFailed.load() || g_procSampleRate.load() <= 0) {
        g_procRunning.store(false);
        if (g_procThread.joinable()) g_procThread.join();
        return 0;
    }
    return g_procSampleRate.load();
}

JNIEXPORT void JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nProcessSpectrumCaptureStop(JNIEnv*, jclass) {
    g_procRunning.store(false);
    if (g_procThread.joinable()) g_procThread.join();
    std::lock_guard<std::mutex> lk(g_procMu);
    g_procPcm.clear();
}

JNIEXPORT jint JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nProcessSpectrumCaptureSampleRate(JNIEnv*, jclass) { return g_procSampleRate.load(); }
JNIEXPORT jint JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nProcessSpectrumCaptureChannels(JNIEnv*, jclass) { return g_procChannels.load(); }
JNIEXPORT jint JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nProcessSpectrumCaptureEncoding(JNIEnv*, jclass) { return g_procEncoding.load(); }

JNIEXPORT jbyteArray JNICALL
Java_cn_spw_kugou_lite_sidecar_NativeBridge_nProcessSpectrumCaptureTake(JNIEnv* env, jclass) {
    std::vector<unsigned char> out;
    {
        std::lock_guard<std::mutex> lk(g_procMu);
        out.swap(g_procPcm);
    }
    jbyteArray arr = env->NewByteArray((jsize)out.size());
    if (arr != nullptr && !out.empty()) {
        env->SetByteArrayRegion(arr, 0, (jsize)out.size(), reinterpret_cast<const jbyte*>(out.data()));
    }
    return arr;
}

} // extern "C"
